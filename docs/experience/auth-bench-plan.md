# auth 关键设计对照测试方案

> 2026-12-22 · 3 个设计 / 3 个场景 / 5 个用例 · 每个用例只回答一个问题：**这个设计改前改后差在哪**

## 一、原则

1. **一个用例对应一个设计决策**：改前改后必须能测出可观测差异。正常发码、单次登录成功、参数校验这类"功能有没有坏"的普通测试不写进 bench（历史 TG1/TG2 已有，且没有对照价值）。
2. **改前代码已不存在**：在测试内用 ≤15 行复刻旧逻辑（读写真实 Redis/MySQL），改后一律走真实 Service。复刻代码只做对照，不作为正确性断言对象；报告里注明"改前为测试内等价复刻，非历史构建"。
3. **每个对比同时看两类证据**：行为（报错 / 放行数 / 异常类型）+ 状态（Redis key、计数、DB 行数、调用次数）。只比文案不算数。
4. **不测已知未修问题**：`verify` 并发、refresh 轮换、`revokeAll` 的 `keys()`、业务异常状态码——修了再测，不写"记录缺陷"型用例。
5. **不测吞吐 / P95**：auth 接口 QPS 低、样本小，延迟分位没有结论价值；只记耗时量级（BCrypt ≈250ms vs 被拒 <5ms）作为成本证据。

## 二、场景总览

| 场景 | 对应设计 | 改前（测试内复刻） | 改后（真实链路） | 一句话叙事 |
|---|---|---|---|---|
| A 密码登录限流 | `LoginAttemptStore`：Lua 先占坑再 BCrypt | 无限制，每次错密都跑 BCrypt | 前 5 次验密，第 6 次起直接拒；成功清零 | 50 并发撞库：改前 50 次 BCrypt，改后最多 5 次 |
| B 注册并发兜底 | 唯一键 + 捕获 `DuplicateKeyException` | 1 成功 + 49 个 DB 异常裸抛 | 1 成功 + 49 个"用户已经注册过了" | 预检查不是原子的，唯一键是最后防线 |
| C 发码顺序 | 只读预检 → SETNX 闸门 → 扣额度 | 第 11 次占冷却、计数 11 | 第 11 次零副作用、计数 10 | 先看看行不行，不行就不占坑、不扣钱 |

## 三、场景 A：密码登录限流

设计：固定窗口 15 分钟、最多 5 次失败；`tryAcquire` 用 Lua 把"读计数 → 判断 → INCR → 首次设 TTL"做成原子；**先占坑再 BCrypt**；登录成功 `clear` 清零。

### A1 串行 20 次错密（改前 vs 改后）

预置：合成邮箱用户（JDBC 插一行，`password_hash` 用 BCrypt(12) 生成一次），清 `auth:login:pwd:EMAIL:{id}`。

| 观测项 | 改前（复刻旧分支：直接 `matches`） | 改后（`authService.login` 真实链路） |
|---|---|---|
| 20 次错密报错分布 | 20 × 账号或密码错误 | 5 × 账号或密码错误 + 15 × 登录失败次数过多… |
| BCrypt `matches` 调用次数 | 20 | 5 |
| 单次耗时 | 每次 ≈250ms | 前 5 次 ≈250ms；第 6 次起 <5ms |
| 第 20 次后计数 key | 不存在（改前没有限流） | =5，PTTL≈15min（被拒不再 +1） |

改后追加"成功清零"：清 key → 错 4 次（count=4）→ 正确密码登录成功 → key 不存在 → 再错 5 次都是"账号或密码错误"，第 6 次才"登录失败次数过多"。

断言：`@MockitoSpyBean PasswordEncoder` 统计 `matches` 次数；`StringRedisTemplate` 读计数与 PTTL；异常消息分布。

### A2 50 并发错密（三列对照）

| 实现 | 放行进入 BCrypt 的请求数 | 说明 |
|---|---|---|
| 改前：无限制 | 50 / 50 | 50 次 BCrypt，CPU 被打满 |
| 反例：GET 判断 → INCR（非原子） | 50 / 50 | 50 个线程都读到 0，全部放行 |
| 改后：Lua 占坑 | 5 / 50 | 5 次 BCrypt + 45 个"登录失败次数过多"；count=5，TTL>0 |

反例只用于回答"为什么不能 GET 判断后再 INCR"，测试内故意放大竞态窗口（50ms），**不代表真实耗时**：

```java
// 仅测试内复刻"先查后加"的朴素限流，key 用独立的 :naive 后缀
String v = redis.opsForValue().get(key);
if (v != null && Integer.parseInt(v) >= 5) return false;
Thread.sleep(50);                       // 放大检查与占坑之间的窗口
Long n = redis.opsForValue().increment(key);
if (n != null && n == 1) redis.expire(key, Duration.ofMinutes(15));
return true;
```

## 四、场景 B：注册并发兜底

设计：`identifierExists` 预检查保留，但**不依赖它**；真正兜底是 DB 唯一键，`createUser` 捕获 `DuplicateKeyException` → `RuntimeException("用户已经注册过了")`。

预置：合成邮箱 `bench-auth-reg@test.local`，50 线程 barrier 同时 `authService.register`（同一验证码、`password=Bench1234`）。

**为什么 stub `verify`**：`verify` 目前是 HGETALL → 判断 → DEL 三步非原子，并发下只有一个线程能过校验，其余会得到"验证码过期"，根本走不到写库。用 `@MockitoSpyBean VerificationService` 让 `verify` 恒成功，把变量隔离到唯一键冲突这一个点上。`verify` 并发属于已知未修问题，不混进本场景。

| 观测项 | 改前（复刻：预检查通过 → `createUser` 无 try/catch） | 改后（`register`） |
|---|---|---|
| 成功数 | 1 | 1 |
| 其余 49 个 | `DuplicateKeyException`（DB 约束异常裸抛） | `RuntimeException("用户已经注册过了")` |
| users 行数 | 1 | 1 |
| refresh token key 数 | 1 | 1 |

改前复刻用 barrier 卡在预检查之后、insert 之前，稳定复现"50 个线程都通过预检查"的最坏时序（旧代码里 BCrypt 的 250ms 让这个窗口更大）。

**诚实口径**：HTTP 层改前改后都还是 500"服务异常"（auth 还没接 `BusinessException`，已知问题）；本场景的收益只写"服务层语义正确、不再把唯一键冲突当未处理异常"，**不要写成"改后返回 400"**。

**备注**：不要给 `register` 加 `@Transactional`——内层 `createUser` 事务已回滚，外层再包会让捕获后抛出的异常在提交时变成 `UnexpectedRollbackException`。

## 五、场景 C：发码顺序

设计：`checkDailyLimit`（只读 GET）→ `enforceSendInterval`（SETNX 闸门）→ `incrementDailyCount`（INCR）→ `saveCode` → `sendCode`。

### C1 第 11 次发码（核心对照）

预置：日计数 key=10、无冷却 key、无验证码 Hash；`CodeSender` 用 `@MockitoSpyBean` 计数。

| 观测项 | 改前（复刻旧顺序：SETNX → INCR → 判断） | 改后（真实链路） |
|---|---|---|
| 第 11 次报错 | 超过每日上限 | 超过每日上限 |
| 第 11 次后冷却 key | 存在，PTTL≈60s | **不存在** |
| 第 11 次后日计数 | **11** | **10** |
| 立刻再点一次 | **发送太频繁**（真实原因被冷却盖住） | **超过每日上限** |
| 再点 4 次（每次删冷却 key 模拟 60s 过去，连同第 11 次共 5 次走到 INCR）后计数 | **15**（每点一次 +1） | **10** |
| `codeSender` 调用次数 | 0 | 0 |

> 旧方案里写"连续被拒 5 次计数=15"不严谨：60s 内连点时旧代码卡在 SETNX，计数停在 11；要每次冷却过期（测试内 DEL 冷却 key 模拟）才会 11→15。两种情况都测，分开写。

### C2 并发不变量（回答"预检放前面会不会超发"）

| 子场景 | 改前（复刻旧顺序） | 改后 |
|---|---|---|
| count=9，50 并发 | 1 成功 + 49 发送太频繁；count=10；冷却 key 存在 | 1 成功（sender 1 次）+ 49 发送太频繁；count=10；冷却 key 存在；验证码 Hash TTL≈300s |
| count=10，50 并发 | **1 个"超过每日上限" + 49 个"发送太频繁"；count=11；冷却 key 存在** | **50 个"超过每日上限"；count=10；冷却 key 不存在；sender 0 次** |

第二行是最能讲的一幕：日限已满时 50 人同时点，旧代码只有 1 个人看到真实原因，另外 49 人被"发送太频繁"误导，还白占 60s 冷却、多扣 1 次额度；改后 50 个人都看到真实原因，且什么都没动。

## 六、落地约定

- 位置：`src/test/java/com/zhiguang/auth/bench/`
  - `AuthBenchSupport`（基类：`@SpringBootTest(properties = "spring.kafka.listener.auto-startup=false")`、合成账号、建/删测试用户、清 key、`runCapture` 捕获异常类+消息+耗时、`printRow` 打印 `[BENCH]` 行）
  - `ScenarioAPasswordLoginLimitBench`（A1、A2）
  - `ScenarioBRegisterRaceBench`（B1）
  - `ScenarioCSendCodeOrderBench`（C1、C2）
- 并发与统计复用 `com.zhiguang.counter.bench.BenchUtil`（`runThreads` 的 barrier 起跑、`stats`），不另写工具类。
- 断言一律 `assertEquals/assertTrue`，**不以"打印后人工看"作为通过条件**；打印只用于把数字抄进报告。
- 合成账号统一 `bench-auth-` 前缀；`@AfterEach` 清 DB 行 + `auth:login:pwd:*`、`auth:rt:{id}:*`、`auth:code:*`，不依赖开发库已有用户。
- 运行：`mvn -Dtest='ScenarioA*Bench,ScenarioB*Bench,ScenarioC*Bench' test`（本地 MySQL/Redis 起好即可，不需要 Kafka）。
- `*Bench` 命名保证 `mvn test` 默认不跑。

## 七、不做的清单

- 正常发码 1 次成功、验证码 6 位、TTL=300s、verify 正确/错误/超限：功能回归，无改前改后差异；
- `verify` 并发、refresh 轮换、`revokeAll`、业务异常状态码：未修，修完再测；
- 注册 → 登录 → 刷新 → 登出全链路：功能测试，不属于对照 bench；
- 吞吐 / P95 / 平均延迟对比：样本和 QPS 不支撑结论。

## 八、结果怎么写进报告

- 每个场景一张表 + 一句结论，格式对齐 `docs/test-results/counter-test-report.md`；
- 改前数字标注"测试内等价复刻"；改后数字来自真实 Service；
- 已知问题（HTTP 仍 500、`verify` 非原子等）单列，不混进收益；
- 预期总篇幅：新增 3 张对照表 + 1 段结论，不单独再写一份报告。
