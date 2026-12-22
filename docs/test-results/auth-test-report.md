# auth 认证模块测试报告

> 2026-12-22 · 关键设计对照测试（改前 vs 改后）· 3 场景 / 5 用例 · **5/5 通过**
>
> 方式：JUnit 5 + Spring Boot Test 直调 Service（`src/test/java/com/zhiguang/auth/bench/`），不经过 HTTP 层
> 环境：JDK 21 · Spring Boot 3.4 · 本地 MySQL 3306 · 本地 Redis 6379 · 不启动 Kafka
> 口径：**改前**为测试内 ≤15 行等价复刻旧逻辑（读写真实 Redis / MySQL），**改后**走真实 Service；每个用例同时断言**行为**（报错文案 / 放行数 / 异常类型）与**状态**（Redis key、计数、TTL、DB 行数、调用次数）

## 一句话结论

三处关键设计对照全部通过：**登录限流**把 50 并发撞库的 BCrypt 次数从 50 降到 5（第 6 次起 2.5ms 直接拒，不再消耗 CPU）；**注册并发兜底**把 49 个裸抛的 `DuplicateKeyException` 变成 49 个"用户已经注册过了"，DB 仍只有 1 行；**发码顺序**让第 11 次被拒请求零副作用（计数保持 10、不占 60s 冷却、不写验证码），日限已满时 50 并发全部看到真实原因。

| 用例 | 场景 | 断言要点 | 结果 |
|---|---|---|---|
| A1 | 串行 20 次错密 + 成功清零 | BCrypt 20→5 次；后 15 次 2.5ms；计数=5、TTL≈15min；成功清零后重新计数 | ✅ |
| A2 | 50 并发错密 | 进入 BCrypt 50/50 → 5/50；反例 GET→INCR 放行 50/50 | ✅ |
| B1 | 50 并发注册同一账号 | 异常 49 → 业务提示 49；users=1、refresh token=1 | ✅ |
| C1 | 第 11 次发码 | 计数 11→10；冷却"占"→"不占"；立刻再点报错从"太频繁"修正为"超过每日上限" | ✅ |
| C2 | 50 并发发码（count=9 / 10） | 未满不超发；已满 50/50 看到真实原因且零副作用 | ✅ |

---

## 1. 测试目的与范围

目的不是验证"功能能不能用"，而是回答三个设计决策各自**改前改后差在哪**：

| 场景 | 设计 | 被测代码 | 业务问题 |
|---|---|---|---|
| A 密码登录限流 | `LoginAttemptStore` Lua 先占坑再 BCrypt，成功清零（15 分钟 / 最多 5 次） | `AuthService.login` | 撞库可无限尝试；每次 BCrypt(cost=12) ≈220ms CPU，可被打满 |
| B 注册并发兜底 | 保留 `identifierExists` 预检查，唯一键冲突捕获 `DuplicateKeyException` | `AuthService.register` | 预检查与写库非原子，并发注册同一账号只能靠唯一键兜底 |
| C 发码顺序 | 只读预检 → SETNX 闸门 → 扣额度 | `VerificationService.sendCode` / `RedisVerificationCodeStore` | 旧顺序被日限拒绝时已占冷却、已扣额度，真实原因被"发送太频繁"盖住 |

**不纳入本轮**：

- 正常发码 / 校验、单次登录成功、参数校验等功能回归——没有改前改后差异；
- `verify` 并发、refresh 轮换、`revokeAll`、业务异常状态码等未修问题——修完再测，不写"记录缺陷"型用例；
- 吞吐 / P95 / 平均延迟对比——auth QPS 低、样本小，分位没有结论价值；耗时只作成本量级证据。

---

## 2. 测试方法

### 2.1 改前怎么来

旧代码已不存在，测试内用 ≤15 行复刻旧逻辑，读写真实 Redis / MySQL；改后一律走真实 Service。改前列只作对照基线，不作为正确性断言对象。

### 2.2 观测手段

- `@MockitoSpyBean PasswordEncoder`：统计 `matches` 调用次数（即真实执行的 BCrypt 次数）；
- `@MockitoSpyBean CodeSender`：统计 `sendCode` 调用次数；
- `@MockitoSpyBean VerificationService`：场景 B 中让 `verify` 恒成功（原因见 3.2）；
- `StringRedisTemplate` 读计数、TTL、key 是否存在；`JdbcTemplate` 数 users 行；`redis.keys` 数 refresh token；
- 并发统一用 `BenchUtil.runThreads(50, ...)` 的 barrier 同时起跑。

### 2.3 数据与清理

合成账号统一 `bench-auth-` 前缀（`bench-auth-login@test.local`、`bench-auth-reg@test.local`、`bench-auth-code@test.local`）；每个用例 `@AfterEach` 删 users 行与 `auth:login:pwd:*`、`auth:rt:{id}:*`、`auth:code:*`。运行后已核对：users 表 `bench-auth-%` 为 0 行，Redis 无 `auth:*` 残留。

### 2.4 运行方式

```bash
# 本地 MySQL 3306 / Redis 6379 起好即可，不需要 Kafka
mvn -Dtest='com.zhiguang.auth.bench.ScenarioAPasswordLoginLimitBench,com.zhiguang.auth.bench.ScenarioBRegisterRaceBench,com.zhiguang.auth.bench.ScenarioCSendCodeOrderBench' test
```

`*Bench` 命名保证不随 `mvn test` 默认执行。

---

## 3. 测试场景与结果

### 3.1 场景 A：密码登录限流

**设计**：固定窗口 15 分钟、最多 5 次失败；`tryAcquire` 用 Lua 把"读计数 → 判断 → INCR → 首次设 TTL"做成原子；**先占坑再 BCrypt**；登录成功 `clear` 清零。key = `auth:login:pwd:EMAIL:{identifier}`。

#### A1 串行 20 次错密

| 观测项 | 改前（无限制，直接 `matches`） | 改后（`authService.login` 真实链路） |
|---|---|---|
| 20 次报错分布 | 20 × 账号或密码错误 | 5 × 账号或密码错误 + 15 × 登录失败次数过多，请稍后重试或使用验证码登录 |
| BCrypt `matches` 次数 | **20** | **5** |
| 平均耗时 | 221.6ms / 次 | 前 5 次 218.4ms；第 6 次起 **2.5ms** |
| 第 20 次后计数 key | 不存在（改前没有限流） | =5，PTTL 898872ms（≈15min，被拒不再 +1） |

**成功清零**（改后追加）：错 4 次（计数=4）→ 正确密码登录成功 → 计数 key 不存在 → 再错 5 次均为"账号或密码错误"，第 6 次才"登录失败次数过多"。✅

#### A2 50 并发错密（三列对照）

| 实现 | 进入 BCrypt | 结果 |
|---|---|---|
| 改前：无限制 | 50 / 50 | 50 次 BCrypt，50 个"账号或密码错误" |
| 反例：GET 判断 → INCR（非原子，测试内 sleep 200ms 放大窗口） | 50 / 50 | 计数被加到 50，限流完全失效 |
| 改后：Lua 占坑 | **5 / 50** | 5 个"账号或密码错误" + 45 个"次数过多"；`matches`=5，计数=5，PTTL 899706ms |

> 反例的 200ms 是为稳定复现竞态人为放大，不代表真实耗时；只用于回答"为什么不能先 GET 再 INCR"。

✅ 通过。业务含义：限流生效后，撞库请求的边际成本从一次 BCrypt（≈220ms CPU）降到一次 Lua（≈2.5ms）。

### 3.2 场景 B：注册并发兜底

**设计**：`identifierExists` 预检查保留但不依赖；真正兜底是 DB 唯一键，`createUser` 捕获 `DuplicateKeyException` → `RuntimeException("用户已经注册过了")`。

**预置**：合成邮箱 `bench-auth-reg@test.local`，50 线程 barrier 同时 `authService.register`（同验证码、密码 `Bench1234`）。

**为什么 stub `verify`**：`verify` 目前是 HGETALL → 判断 → DEL 三步非原子（已知未修），并发下只有一个线程能过校验，其余会得到"验证码过期"，走不到写库。让 `verify` 恒成功，把变量隔离到唯一键冲突这一个点。

| 观测项 | 改前（预检查 → `createUser` 无 try/catch） | 改后（真实 `register`） |
|---|---|---|
| 成功数 | 1 | 1 |
| 其余 49 个 | 49 × `DuplicateKeyException` 裸抛 | 49 × `RuntimeException("用户已经注册过了")` |
| `DuplicateKeyException` 泄漏 | **49** | **0** |
| 其他异常 | 0 | 0 |
| users 行数 | 1 | 1 |
| refresh token key 数 | —（复刻不含签发） | 1 |
| 并发总耗时 | 641ms | 546ms |

改前复刻用 `CountDownLatch` 卡在预检查之后、insert 之前，稳定复现"50 个线程都通过预检查（预检查命中 0）"的最坏时序。✅

> **诚实口径**：auth 尚未接入 `BusinessException`，HTTP 层改前改后都返回 500"服务异常"。本场景收益只记"服务层语义正确、不再把唯一键冲突当未处理异常"，不写成"改后返回 400"。

### 3.3 场景 C：发码顺序

**设计**：`checkDailyLimit`（只读 GET）→ `enforceSendInterval`（SETNX 闸门）→ `incrementDailyCount`（INCR）→ `saveCode` → `sendCode`。并发安全由 SETNX 原子闸门保证，只读预检只负责"早拒绝、零副作用"。

#### C1 第 11 次发码（预置日计数=10、无冷却 key、无验证码）

| 观测项 | 改前（旧顺序 SETNX → INCR → 判断） | 改后（新链路） |
|---|---|---|
| 第 11 次报错 | 超过每日上限 | 超过每日上限 |
| 第 11 次后冷却 key | 存在，PTTL 59813ms | **不存在** |
| 第 11 次后日计数 | **11** | **10** |
| 立刻再点一次 | **发送太频繁，请稍后重试**（真实原因被冷却盖住） | **超过每日上限** |
| 再点 4 次（每次删冷却 key 模拟 60s 过去，连同第 11 次共 5 次走到 INCR）后计数 | **15** | **10** |
| 再连续点 5 次 | — | 5/5 报"超过每日上限"，计数仍 10 |
| `codeSender` 调用 / 验证码 Hash | 0 / 不存在 | 0 / 不存在 |

> 旧代码 60s 内连点会卡在 SETNX，计数停在 11；只有冷却过期（测试内 DEL 冷却 key 模拟）后才会 11→15。两种情况分开写。

#### C2 50 并发不变量

| 子场景 | 改前（旧顺序） | 改后（新链路） |
|---|---|---|
| count=9，50 并发 | 1 成功 + 49 太频繁；计数 10；冷却 key 存在 | 1 成功（sender 1 次）+ 49 太频繁；计数 10；冷却 key 存在；验证码 key 存在，TTL 299813ms |
| count=10，50 并发 | **1 个"超过每日上限" + 49 个"发送太频繁"；计数 11；冷却 key 存在** | **50 个"超过每日上限"；计数 10；冷却 key 不存在；验证码不存在；sender 0 次** |

✅ 通过。C2 第二行是最能讲的一幕：日限已满时 50 人同时点，旧代码只有 1 个人看到真实原因，另外 49 人被"发送太频繁"误导，还白占 60s 冷却、多扣 1 次额度；改后 50 人都看到真实原因，且没动任何状态。

---

## 4. 结论

**总体判定**：✅ 通过（5/5）。三处设计在"行为 + 状态"两个维度都与预期一致：

1. **密码登录限流**：串行 20 次错密只跑 5 次 BCrypt；50 并发最多 5 个进入验密，其余直接拒；成功登录清零，不会误伤正常用户。Lua 占坑相比"先查后加"是必要设计——反例在并发下 50/50 全放行。
2. **注册并发兜底**：预检查通过不等于能注册成功；唯一键是最后防线，改后把 DB 约束异常转成可理解的业务提示，且只落 1 行用户、1 个 refresh token。
3. **发码顺序**：把只读检查提到最前，被拒路径不占冷却、不扣额度、不写验证码；同时证明"预检放前面"不会导致超发（count=9 并发仍只成功 1 个、计数=10）。

---

## 5. 遗留问题（本轮未测，供后续）

| 级别 | 问题 | 位置 |
|---|---|---|
| P1 | `verify` 为 HGETALL → 内存判断 → HSET/DEL 非原子，并发下可绕过 `maxAttempts`、验证码可被重放 | `RedisVerificationCodeStore.verify` |
| P2 | 业务异常未走 `BusinessException`：`sendCode` 抛 `RuntimeException` → HTTP 仍 500，限流语义未达 429；"已注册"同理 | `GlobalExceptionHandler` / `AuthService` |
| P2 | `incrementDailyCount` 的 INCR + EXPIRE 非原子，崩溃会留下无 TTL 的计数 key | `RedisVerificationCodeStore.incrementDailyCount` |
| P2 | `revokeAll` 用 `keys("auth:rt:{userId}:*")` 全库扫描，阻塞 Redis | `RedisRefreshTokenStore.revokeAll` |
| P3 | `saveCode` 3 次 HSET + 1 次 EXPIRE 共 4 次往返，中间崩溃留下永不过期的验证码 key；`maxAttempts` 每 key 存一份，改配置对老 key 不生效；`LocalDate.now()` 依赖 JVM 默认时区 | `RedisVerificationCodeStore` |

**后续优先级**：`verify` 改 Lua（P1）→ 业务异常统一走 `BusinessException`（P2）→ `incrementDailyCount` 原子化（P2）→ `revokeAll` 改 `SCAN`（P2）。发码失败补偿当前明确不做，接真实短信网关时再补（删冷却 + 删码 + DECR 日计数）。

---

## 6. 测试代码与复现说明

- 代码位置：`src/test/java/com/zhiguang/auth/bench/`
  - `AuthBenchSupport`：合成账号、建/删测试用户、清 key、异常捕获（`Outcome`：异常类 / 消息 / 耗时）；
  - `ScenarioAPasswordLoginLimitBench`（A1、A2）；
  - `ScenarioBRegisterRaceBench`（B1）；
  - `ScenarioCSendCodeOrderBench`（C1、C2）。
- 本轮执行结果：`Tests run: 5, Failures: 0, Errors: 0, Skipped: 0`（A 60.6s / B 42.6s / C 44.6s，主要为 Spring 上下文启动）。
- 改前数字来自测试内等价复刻，**非历史构建**；A1 单次耗时取平均、A2/C 为单轮 50 并发，耗时不作为性能结论，只作量级证据。
- 本地 Redis 若以默认配置启动，需确保 `dir` 可写（否则 RDB 写失败会进入 MISCONF 拒写）；bench 本身不依赖持久化。
