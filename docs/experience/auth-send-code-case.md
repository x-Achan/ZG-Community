# 发码链路：限流顺序与副作用复盘

> 2026-12-22 · auth 模块 · `VerificationService#sendCode`、`RedisVerificationCodeStore`

## 一、问题现象

发验证码接口有两条规则：同一账号同一场景 **60s 只能发 1 次**、**每天最多 10 次**。
当天额度用完后，第 11 次请求返回的不是“超过每日上限”，而是“发送太频繁”；60s 内重试仍是“发送太频繁”。

## 二、根因（两个顺序问题）

改前顺序：

```java
codeStore.enforceSendInterval(scene, identifier); // ① SETNX 占 60s 冷却
codeStore.enforceDailyLimit(scene, identifier);   // ② INCR 日计数 → 判断 count > limit → 抛异常
codeStore.saveCode(...);
codeSender.sendCode(...);
```

1. **先占冷却、后查日限**：日限拒绝时 60s 冷却 key 已经被占住，接下来 60s 内所有重试先撞冷却，报错被“发送太频繁”盖住，前端拿不到真实原因。
2. **先 INCR、后判断**：被日限拒绝的请求也会把计数 +1。实际只成功发了 10 条，Redis 里计数变成 11、12、13……日计数不再等于真实发送次数；若之后调高日限，用户可发次数会少于预期。

## 三、改法

把“检查”和“扣额度”拆开，检查只读放最前：

```java
codeStore.checkDailyLimit(scene, identifier);    // ① GET 只读判断，超限直接抛，不碰任何 key
codeStore.enforceSendInterval(scene, identifier);// ② SETNX 抢 60s 冷却（原子闸门）
codeStore.incrementDailyCount(scene, identifier);// ③ 真正发送前才 INCR 扣额度
codeStore.saveCode(scene.name(), identifier, code);
codeSender.sendCode(scene, identifier, code, (int) cfg.getTtl().toMinutes());
```

- 正常前 10 次发码行为与改前完全一致。
- 被日限拒绝：不占冷却、不扣额度、报错准确为“超过每日上限”。
- 并发不超发：`enforceSendInterval` 的 `SETNX` 是原子闸门，同一账号同一场景同时只有一个请求能过闸，过闸后才扣额度；预检只读，多个请求同时看到 `count=9` 也无妨，抢不到闸门的直接抛“发送太频繁”，不会碰计数。

## 四、取舍（明确不做的事）

- **不把整段合成 Lua**：预检只读无副作用，真正改状态的步骤都在闸门之后，天然串行，当前配置下 Lua 只会增加脚本参数与复杂度。
- **不做发送失败回滚补偿**：`CodeSender` 本地仅打日志，回滚需要 Lua + token 比对防误删；暂不做。已知代价：发送失败时间隔仍占着（等 60s 重发）、日额度扣 1 次、验证码留在 Redis 等下次覆盖。后续接真实短信网关时再补“删间隔 + 删码 + DECR 日计数”。
- 已知未修（不在本次范围）：日限 key 按 scene 隔离，三个场景可发 3×10 条；日限依赖 JVM 时区；发码前置 `identifierExists` 在限流之前，可被用于枚举账号。

## 五、面试口述（约 1.5 分钟）

> 我在项目里做登录认证模块时，踩过一个限流顺序的坑。发验证码接口有两条规则：同一手机号 60 秒只能发一次，每天最多 10 次。测试时发现，当天额度用完之后，第 11 次请求返回的不是“超过每日上限”，而是“发送太频繁”，而且接下来 60 秒再点还是这个提示。
>
> 我查下来是两个顺序问题：第一，代码先占 60 秒冷却 key，再去检查日限，日限拒绝时冷却 key 已经被占住了，把真正的错误盖掉了；第二，日限是先 INCR 再判断超没超，被拒绝的请求也会把计数加一，结果只成功发了 10 条，Redis 里已经是 11、12、13 了，计数和实际发送量对不上，如果以后调高日限，用户能发的次数就会少。
>
> 改法是把检查改成只读、放最前面：先 GET 看日限，超限直接拒绝，不碰任何 key；再 SETNX 占 60 秒冷却；真正发送前才 INCR 扣额度。这样被拒绝的路径没有任何副作用，报错也是准确的。并发也不会超发，因为 SETNX 本身就是原子闸门，同一手机号同一场景同时只有一个请求能过闸，过闸之后才扣额度。
>
> 当时也评估过给发送失败加回滚补偿，但本地发送器只是打日志，加 Lua 和 token 比对复杂度太高，我就明确不做，只在文档里记下取舍：发送失败时用户等 60 秒重试、额度扣一次，以后接真实短信网关再补。这件事让我养成了一个习惯：多个限流器串联时，先想清楚顺序和副作用——检查放前面且只读，占用资源放后面，被拒绝的路径不能留下任何状态。

## 六、追问准备

| 追问 | 回答要点 |
|---|---|
| 检查放 SETNX 前面，并发会不会突破日限？ | 不会。预检只读；`SETNX` 闸门保证同账号同场景 60s 内只有一个请求能进入扣额度步骤。 |
| 为什么不用 Lua 合并？ | 只读检查无副作用，闸门后天然串行；Lua 需要额外维护参数与回滚 token，当前收益不足。 |
| 发送失败怎么办？ | 当前不补偿：等 60s 重发、日额度扣 1 次；已知代价，接真实短信后补 3 步回滚。 |
| 为什么被拒也扣额度是问题？ | 计数不再等于真实发送量；调高日限时少算额度，且监控/排查数据失真。 |
| 怎么验证修好了？ | 见下节：第 11 次请求后的报错、冷却 key、日计数三项断言。 |

## 七、后续测试设计（auth bench · 场景 C）

完整方案见 `docs/experience/auth-bench-plan.md`（A 登录限流 / B 注册并发兜底 / C 发码顺序），本节只留与本案例直接相关的 C 场景。
测试类：`src/test/java/com/zhiguang/auth/bench/ScenarioCSendCodeOrderBench.java`（`*Bench` 命名，避免 `mvn test` 默认执行）。
直接调用 `VerificationService.sendCode(REGISTER, identifier)`，用合成 identifier，不写数据库；`CodeSender` 用 `@MockitoSpyBean` 统计调用次数。

### C1 第 11 次发码：改前模拟 vs 改后（核心对比）

预置：日计数 key = 10，无冷却 key，无验证码 Hash。

| 断言/观测项 | 改前（Redis 命令等价模拟） | 改后（新链路） |
|---|---|---|
| 第 11 次报错 | 超过每日上限 | 超过每日上限 |
| 第 11 次后冷却 key | 存在，PTTL ≈ 60s | **不存在** |
| 第 11 次后日计数 | **11** | **10** |
| 立刻再请求的报错 | **发送太频繁** | **超过每日上限** |
| 再点 4 次（每次删冷却 key 模拟 60s 过去，连同第 11 次共 5 次走到 INCR）后日计数 | **15**（每点一次 +1） | **10** |
| `codeSender` 调用次数 | 0 | 0 |

> 修正：60s 内连点时旧代码卡在 SETNX，计数停在 11；要每次冷却过期（测试内 DEL 冷却 key 模拟）才会 11→15，两种情况分开断言。

改前模拟（测试内用 `StringRedisTemplate` 复刻旧顺序，不改生产代码）：

```java
Boolean ok = redis.opsForValue().setIfAbsent(lastKey, "1", Duration.ofSeconds(60));
if (!Boolean.TRUE.equals(ok)) throw new RuntimeException("发送太频繁，请稍后重试");
Long c = redis.opsForValue().increment(countKey);
if (c != null && c == 1) redis.expire(countKey, Duration.ofDays(1));
if (c != null && c > 10) throw new RuntimeException("超过每日上限");
```

### C2 并发不变量：预检放前面不会超发

| 子场景 | 改前（复刻旧顺序） | 改后 |
|---|---|---|
| count=9，50 并发 | 1 成功 + 49 发送太频繁；count=10；冷却 key 存在 | 1 成功（sender 1 次）+ 49 发送太频繁；count=10；冷却 key 存在；验证码 Hash TTL ≈ 300s |
| count=10，50 并发 | **1 个"超过每日上限" + 49 个"发送太频繁"；count=11；冷却 key 存在** | **50 个"超过每日上限"；count=10；冷却 key 不存在；sender 0 次** |

第二行是最能讲的一幕：日限已满时 50 人同时点，旧代码只有 1 个人看到真实原因，另外 49 人被"发送太频繁"误导，还白占 60s 冷却、多扣 1 次额度；改后 50 个人都看到真实原因，且什么都没动。

### 清理

每个用例结束删除：`auth:code:REGISTER:{id}`、`auth:code:last:REGISTER:{id}`、`auth:code:count:REGISTER:{id}:{yyyyMMdd}`；identifier 用固定合成值（如 `bench-auth-...@test.local`），避免影响真实数据。

## 八、一句话总结

**改前是“先占坑、扣钱，再告诉你不行”；改后是“先看看行不行，不行就不占坑、不扣钱”。**
