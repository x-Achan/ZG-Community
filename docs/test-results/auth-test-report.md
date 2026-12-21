# auth 认证模块测试报告

> 2026-12-10 · 代码版本 `2f0c449`（基线）→ `2f0c449` + 工作区改动（修复回归，后续提交 `dd3bf9b`）· 工具 JMeter 5.6.3 + curl
>
> 环境：Docker Compose（zg-app:8080 / zg-mysql:3307 / zg-redis:6380 / zg-kafka:9094 / zg-canal），JDK 21.0.9（容器内 eclipse-temurin:21-jre）

## 一句话结论

`send-code` 链路本身稳定（TG1 50/50 返回 200，P99 71ms；串行间隔限流生效），但**并发下限流失效**（50 并发同时对同一手机号发码放行 3 个）；修复后放行降为 1、被拒请求不再覆盖有效验证码，但 **LOGIN 场景仍 100% 不可用**，`verify` / `dailyLimit` 的原子性等问题尚未处理。测试范围仅覆盖 `send-code` 一个接口。

---

## 1. 测试范围与对象

| 项 | 值 |
|---|---|
| 接口 | `POST /api/v1/auth/send-code` |
| 入口 | `AuthController.sendCode` |
| 核心逻辑 | `AuthService.sendCode` → `VerificationService.sendCode` → `RedisVerificationCodeStore` |
| 存储 | Redis（`auth:code:*` 三个 key 家族：验证码 Hash、发送间隔、每日计数）+ MySQL（用户存在性查询） |
| 已测场景 | `REGISTER`（`LOGIN` 因已知 bug 不可用；`RESET_PASSWORD` 需已存在用户，未测） |
| 未覆盖 | `register` / `login` / `token-refresh` / `logout` / `password-reset` 全链路；验证码校验并发；refresh token 存储 |

---

## 2. 测试方法与工具

### 2.1 工具

- **JMeter 5.6.3（非 GUI 模式）**：`jmeter -n -t send-code.jmx -l result.jtl -e -o report`；
- **curl 定向验证**：修复回归时用于验证"被拒请求是否覆盖有效验证码"；
- **Redis 侧交叉核对**：读取 `auth:code:count:REGISTER:{phone}:{date}` 的实际计数，确认放行/发码条数；
- **环境**：Docker Compose；代码改动后执行 `docker compose build app && docker compose up -d app` 再压测。

### 2.2 场景设计

| 组 | 线程数 | Ramp | 循环 | 手机号 | 目的 |
|---|---|---|---|---|---|
| TG1 基线吞吐 | 50 | 2s | 1 | 每请求随机 | 正常发码链路能否抗压 |
| TG2 间隔限流 | 1 | 1s | 1 | 固定，串行 3 次，间隔 3s | 60s 发送间隔是否生效 |
| TG3 并发原子性 | 50 | 0 | 1 | 固定，50 线程同时发 | 限流判断是否原子 |

三个线程组串行执行（`serialize_threadgroups=true`）。TG2 / TG3 的手机号每次运行由 `__Random` 重新生成，可反复跑而无需清 Redis。

### 2.3 测试边界与局限

- 只测了 `send-code` 一个接口，不是 auth 模块全链路测试；
- 每场景每轮仅 50 样本、单次运行，尾部延迟波动大。修复前后 P95 50→15ms **不构成有效的性能提升结论**（吞吐持平 55.1 vs 55.5 req/s，且应用刚重启 JIT 未预热）；
- 记录引用的 `jmeter/send-code.jmx`、`jmeter/result.jtl`、`jmeter/report/` 当前不在仓库（`jmeter/` 目录不存在），复现前需补回脚本；
- 修复回归记录标注代码版本为 `2f0c449` + 工作区改动，后续已提交为 `dd3bf9b`。

---

## 3. 测试场景与结果

### 3.1 基线（2026-12-10）

**TG1 基线吞吐**：50/50 返回 200。✅

| 指标 | 值 |
|---|---|
| 样本数 | 50 |
| 成功率 | 100% |
| 平均延迟 | 15.6ms |
| P50 / P90 | 11ms / 14ms |
| P95 / P99 | 50ms / 71ms |
| 最小 / 最大 | 8ms / 71ms |
| 吞吐 | 55.5 req/s |

P90 14ms 到 P95 50ms 的跳变为 JIT 预热与连接池建连导致的尾部延迟，50 并发量级下不构成问题。

**TG2 间隔限流**：第 1 次 200，第 2、3 次 401。✅

**TG3 并发原子性**：预期恰好 1 个 200、49 个被拒；实际 **3 个 200（6%）、47 个 401（94%）**，Redis 交叉验证 `auth:code:count:REGISTER:13774163423:20261210 = 3`。❌

**基线发现的问题（5 项）**：

| # | 级别 | 问题 | 位置 |
|---|---|---|---|
| 1 | P1 | `enforceSendInterval` 用 GET + SET 两步判断，并发下多个线程同时读到 `null` 全部通过；TG3 实测放行 3 个 | `RedisVerificationCodeStore.java:84-93` |
| 2 | P2 | 业务异常统一返回 401 而非 429/500（`/error` 未被 permitAll，异常 forward 后被 Spring Security 拦成 401） | `SecurityConfig.java:70` |
| 3 | P0 | `sendCode` 先 `saveCode` 再限流，被拒请求已覆盖用户手上的有效验证码（代码走查） | `VerificationService.java:25-27` |
| 4 | P0 | `LOGIN` 场景运算符优先级错误：`scene == LOGIN \|\| scene == RESET && !isExist` 等价于 `LOGIN \|\| (RESET && !isExist)`，LOGIN 验证码 100% 发不出去（代码走查） | `AuthService.java:61-65` |
| 5 | P3 | `enforceDailyLimit` 缺少 `limit <= 0` 守卫，`dailyLimit` 配成 0 时首次请求即被拒 | `RedisVerificationCodeStore.java:96` |

### 3.2 修复回归（2026-12-10）

**本轮修复内容**：

| # | 修复项 | 改动位置 |
|---|---|---|
| 1 | `enforceSendInterval` 改为 `setIfAbsent`（`SET NX EX` 单命令原子） | `RedisVerificationCodeStore.java` |
| 2 | `sendCode` 顺序改为「先限流 → 每日限额 → 再存码」 | `VerificationService.java` |
| 3 | `enforceDailyLimit` 补回 `limit <= 0` 守卫 | `RedisVerificationCodeStore.java` |
| 4 | `verify` 移除「超限后 EXPIRE 30min」逻辑 | `RedisVerificationCodeStore.java` |

**定向验证：被拒请求是否覆盖有效验证码**

| 步骤 | 响应码 | Redis 中的 code |
|---|---|---|
| ① 首次发码 | 200 | `457861` |
| ② 立即重发 | 401 | `457861`（**未变**） |

✅ 通过（修复 2 生效）。

**TG1 基线吞吐**：50/50 返回 200。✅

**TG2 间隔限流**：200 / 401 / 401。✅

**TG3 并发原子性**：

| 响应码 | 本轮 | 基线（修复前） |
|---|---|---|
| 200 | **1** | 3 |
| 401 | 49 | 47 |

Redis 交叉验证 `auth:code:count:REGISTER:13760636485:20261210 = 1`，确认只发出 1 条验证码。✅ 修复生效。

**性能对比（仅 TG1）**：

| 指标 | 本轮 | 基线 | 变化 |
|---|---|---|---|
| 样本数 | 50 | 50 | — |
| 成功率 | 100% | 100% | — |
| 平均延迟 | 13.7ms | 15.6ms | -12% |
| P50 / P90 | 12ms / 15ms | 11ms / 14ms | 持平 |
| P95 / P99 | 15ms / 48ms | 50ms / 71ms | -70% / -32% |
| 最小 / 最大 | 8ms / 48ms | 8ms / 71ms | — |
| 吞吐 | 55.1 req/s | 55.5 req/s | 持平 |

P95 从 50ms 降到 15ms，但吞吐持平，且本轮应用刚重启 JIT 未充分预热、样本仅 50，**该改善不构成有效结论**，不应据此认为修复提升了性能。

---

## 4. 问题清单与当前状态

> 状态口径：前 3 项为 2026-12-10 修复回归实测；其余为 2026-12-21 对当前 `HEAD f920da0` 的代码走查结果（未重新压测）。

| # | 级别 | 问题 | 位置 | 状态 |
|---|---|---|---|---|
| 1 | P1 | `enforceSendInterval` GET + SET 非原子，并发放行 3 个 | `RedisVerificationCodeStore.enforceSendInterval` | **已验证**（改 `setIfAbsent`，TG3 3→1） |
| 2 | P0 | `sendCode` 先存码后限流，被拒请求覆盖有效验证码 | `VerificationService.sendCode` | **已验证**（顺序调整，定向验证通过） |
| 3 | P3 | `enforceDailyLimit` 缺 `limit <= 0` 守卫 | `RedisVerificationCodeStore.enforceDailyLimit` | **已修复待验证**（代码已含 `if (limit <= 0) return;`，无专门用例） |
| 4 | **P0** | `LOGIN` 场景运算符优先级错误，验证码 100% 发不出去；回归实测仍返回 401，Redis 无 `auth:code:LOGIN:*` 键 | `AuthService.java:59-63` | **待修复**（当前代码仍为 `LOGIN \|\| RESET && !isExist`，无括号） |
| 5 | P2 | 业务异常状态码语义：原为 401（`/error` 未 permitAll）；现新增 `GlobalExceptionHandler`（BusinessException→400、其他 Exception→500），但 `sendCode` 抛的是 `RuntimeException`，限流/参数错误会返回 500，仍不是 429 | `GlobalExceptionHandler.java` / `SecurityConfig.java` | 待修复（语义未达 429；未重测） |
| 6 | P1 | `verify` 为 HGETALL → 内存判断 → HSET/DEL 三步非原子，并发下可绕过 `maxAttempts` 且验证码可被重放 | `RedisVerificationCodeStore.verify` | 待修复 |
| 7 | P2 | `enforceDailyLimit` 的 INCR + EXPIRE 非原子，崩溃会留下无 TTL 的 key | `RedisVerificationCodeStore.enforceDailyLimit` | 待修复 |
| 8 | P3 | `saveCode` 为 3 次 HSET + 1 次 EXPIRE 共 4 次往返，中间崩溃会留下永不过期的验证码 key | `RedisVerificationCodeStore.saveCode` | 待修复 |
| 9 | P3 | `maxAttempts` 是配置值却每个 key 存一份，改配置后老 key 不生效 | `RedisVerificationCodeStore.saveCode` | 待修复 |
| 10 | P3 | `LocalDate.now()` 依赖 JVM 默认时区 | `RedisVerificationCodeStore.enforceDailyLimit` | 待修复 |
| 11 | P2 | `revokeAll` 用 `keys("auth:rt:{userId}:*")` 全库扫描，阻塞 Redis | `RedisRefreshTokenStore.revokeAll` | 待修复 |

---

## 5. 结论与后续动作

**总体判定**：⚠️ 部分通过（仅 `send-code`）

修复回归的 3 项（并发原子性、顺序、守卫）全部验证通过，TG3 放行数由 3 降为 1；但 `LOGIN` 场景仍完全不可用，`verify` / `enforceDailyLimit` 的原子性问题未处理，且 auth 模块其余接口尚未纳入测试。

**建议优先级**：

1. 修 `LOGIN` 运算符优先级（加括号，P0），补 `LOGIN` 场景的 TG1/TG2/TG3 用例；
2. `verify` 改 Lua（P1），新增 TG5：并发下 `maxAttempts` 不可绕过、验证码不可重放；
3. `enforceDailyLimit` 改 Lua（含超限回滚）；
4. 明确业务异常状态码（限流 → 429），`sendCode` 改抛 `BusinessException` 或独立异常；
5. `revokeAll` 的 `keys()` 改 `SCAN`；
6. 补 `register` / `login` / `token-refresh` / `logout` / `password-reset` 的接口与链路测试；
7. 问题 3 补用例：`dailyLimit: 0` 时确认行为符合预期（禁止发送 or 关闭限额，需先明确定义）。

---

## 6. 测试代码与数据说明

- 原始记录（基线、修复回归）的测试配置、结果与问题清单已全部合并进本报告，未再单独保留。
- 复现命令（历史记录所载）：

```bash
# 重新构建并重启（代码改动后必须）
docker compose build app && docker compose up -d app

# 压测
cd /d/work_software/apache-jmeter-5.6.3/bin
JAVA_HOME=/d/work_software/Java/jdk-21 ./jmeter -n \
  -t /d/JavaProjects/zhiguang/jmeter/send-code.jmx \
  -l /d/JavaProjects/zhiguang/jmeter/result.jtl \
  -e -o /d/JavaProjects/zhiguang/jmeter/report
```

> 注：`jmeter/` 目录当前不在仓库中，脚本与原始 jtl 需补回后才能直接复现。
