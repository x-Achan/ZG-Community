# Redis 限流与配额策略

从验证码模块的实测缺陷抽象而来。每种算法给出「语义 → Redis 实现 → 优缺点 → 坑」，可直接套用。

---

## 一、限流的三个要素

任何限流规则都可以拆成：

| 要素 | 说明 | 验证码示例 |
|---|---|---|
| **主体** | 谁被限 | 手机号 + 场景 |
| **动作** | 限什么 | 发送验证码 |
| **窗口** | 多长时间内 | 60 秒 1 次 / 1 天 10 次 |

设计限流时先明确这三者，再选算法。**顺序反了就会选错算法**——比如「一次成功后冷却」和「60 秒内最多 3 次」看起来相似，实际需要完全不同的实现。

---

## 二、四层粒度（缺一层就多一条绕过路径）

| 层 | 主体 | 典型阈值 | 防御目标 |
|---|---|---|---|
| **L1 单主体冷却** | 手机号 + 场景 | 60s 1 次 | 用户手抖重复点 |
| **L2 单主体配额** | 手机号 + 场景 | 1 天 10 次 | 单账号刷接口 |
| **L3 跨维度聚合** | 手机号（所有场景） | 1 天 20 次 | **轮换维度绕过** |
| **L4 资源/全局** | IP / 短信通道 | 每小时 N 次 / QPS | 打爆下游资源 |

### 关键：每加一个隔离维度，就是一条绕过路径

本项目只有 L1 + L2，且 L2 的 key 是 `auth:code:count:{scene}:{identifier}:{date}`——**按 scene 隔离**。

攻击者轮换 REGISTER / LOGIN / RESET_PASSWORD 三个场景，配额直接变成 3 倍（30 条/天/手机号）。再换手机号，L2 完全失效，只剩短信通道的计费账单在涨。

**设计方法**：列出所有隔离维度，算最坏组合，看总配额是否可接受。

```
单手机号 × 3 场景 × 10 条 = 30 条/天
单 IP × N 手机号 × 30 条 = 无限
```

---

## 三、五种算法

### 1. 冷却型（Cooldown / Debounce）

**语义**：一次成功后，必须等 N 秒才能再做。

```
SET key 1 EX n NX
```

| 项 | 说明 |
|---|---|
| 优点 | 单命令原子；TTL 自动清理；**无窗口边界突刺** |
| 缺点 | 只能表达「1 次」，无法表达「N 次」 |
| 适用 | 验证码发送、防重复提交、登录失败锁定 |

**坑：GET + SET 两步非原子**

```java
// ❌ 并发下 N 个线程都读到 null，全部放行
String existing = redisTemplate.opsForValue().get(key);
if (existing != null) throw new RuntimeException("发送太频繁");
redisTemplate.opsForValue().set(key, "1", interval);

// ✅ 一条命令完成「检查 + 占位 + 过期」
Boolean acquired = redisTemplate.opsForValue().setIfAbsent(key, "1", interval);
if (!Boolean.TRUE.equals(acquired)) {
    throw new RuntimeException("发送太频繁，请稍后重试");
}
```

本项目实测：GET + SET 版本在 50 并发下放行了 **3 个**；改成 `setIfAbsent` 后降为 **1 个**。

---

### 2. 固定窗口（Fixed Window）

**语义**：每个自然周期（分钟 / 小时 / 天）内最多 N 次。

```lua
-- KEYS[1]=key  ARGV[1]=limit  ARGV[2]=ttlSeconds
local n = redis.call('INCR', KEYS[1])
if n == 1 then redis.call('EXPIRE', KEYS[1], ARGV[2]) end
if n > tonumber(ARGV[1]) then
    redis.call('DECR', KEYS[1])   -- 回滚，保持计数语义准确
    return -1
end
return n
```

| 项 | 说明 |
|---|---|
| 优点 | 实现简单；内存极省（一个 key 一个整数） |
| 缺点 | **窗口边界突刺** |
| 适用 | 日配额、小时配额等「业务周期」语义 |

**坑 1：INCR + EXPIRE 非原子**

```java
Long count = redisTemplate.opsForValue().increment(key);   // ①
if (count != null && count == 1L) {
    redisTemplate.expire(key, Duration.ofDays(1));          // ②
}
```

进程在 ① 之后、② 之前崩溃 → key 永久存在，内存泄漏。必须放进同一个 Lua。

**坑 2：超限不回滚**

抛异常时计数已经 +1。后果不是「放行错误」（反正都超限了），而是**计数语义不准**——count 变成「总请求数」而非「成功次数」，监控告警会失真。

**坑 3：窗口边界突刺**

按自然日切分时，23:59:59 发 10 条 + 00:00:01 再发 10 条 = **2 秒内 20 条**。这是固定窗口的固有缺陷，不是实现 bug。

**缓解手段**：key 里带日期维度（跨天自动新建 key）+ 配合 L3 跨维度聚合限额。

---

### 3. 滑动窗口（Sliding Window）

**语义**：任意连续 N 秒内最多 M 次。

#### 3a. 精确版（ZSet）

```lua
-- KEYS[1]=key  ARGV[1]=nowMs  ARGV[2]=windowMs  ARGV[3]=limit  ARGV[4]=member
local min = tonumber(ARGV[1]) - tonumber(ARGV[2])
redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, min)      -- 清理窗口外
if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[3]) then return 0 end
redis.call('ZADD', KEYS[1], ARGV[1], ARGV[4])        -- member 必须唯一
redis.call('EXPIRE', KEYS[1], ARGV[2])               -- TTL = 窗口长度
return 1
```

| 项 | 说明 |
|---|---|
| 优点 | 精确，无边界突刺 |
| 缺点 | **内存 O(请求数)**；每次操作 O(log n) + 清理成本 |
| 适用 | 需要精确统计、且 QPS 不高的场景 |

**坑：member 必须唯一**。用时间戳做 member 时，毫秒内并发会重复，导致 ZADD 覆盖而非累加。应拼上随机后缀或 `threadId + counter`。

#### 3b. 分段版（省内存，推荐）

把窗口切成 K 段，每段一个计数器：

```
key = rate:{subject}:{segmentIndex}
segmentIndex = floor(now / segmentDuration)
```

判定时把当前段 + 前 K-1 段求和。

| 项 | 说明 |
|---|---|
| 优点 | 内存 O(K) 而非 O(请求数)；实现简单 |
| 缺点 | 有分段误差（最大 1 段） |
| 适用 | **绝大多数生产场景**（Guava RateLimiter、Nginx limit_req 都是这个思路） |

K 取 10~20 段，误差可控在 5%~10%。

---

### 4. 令牌桶（Token Bucket）

**语义**：桶容量 C，以速率 R 匀速补充令牌，每次操作消耗 1 个。

```lua
local key = KEYS[1]
local capacity = tonumber(ARGV[1])
local rate = tonumber(ARGV[2])

local now = redis.call('TIME')[1]          -- 用 Redis 时间，统一基准
local last = redis.call('HGET', key, 'last')
local tokens = redis.call('HGET', key, 'tokens')

if not last then
    last = now
    tokens = capacity                       -- 首次访问，桶是满的
end

local elapsed = tonumber(now) - tonumber(last)
tokens = math.min(capacity, tonumber(tokens) + elapsed * rate)

if tokens < 1 then
    redis.call('HSET', key, 'last', now, 'tokens', tokens)
    redis.call('EXPIRE', key, ARGV[3])
    return 0
end

tokens = tokens - 1
redis.call('HSET', key, 'last', now, 'tokens', tokens)
redis.call('EXPIRE', key, ARGV[3])
return 1
```

| 项 | 说明 |
|---|---|
| 优点 | 允许突发（桶满时可瞬间消耗 C 个）；长期平均速率可控 |
| 缺点 | 需要 Lua；状态是两个字段 |
| 适用 | API 网关、允许突发的场景 |

**必须用 Redis `TIME` 而不是应用时钟**：多实例部署时应用时钟会漂移，导致补充速率计算错误。

**坑：TTL 必须 >= capacity / rate**

本项目 [TokenBucketRateLimiter.java:53](../../src/main/java/com/zhiguang/relation/ratelimit/TokenBucketRateLimiter.java#L53) 固定 `EXPIRE key 60`，而 `capacity=100` / `rate=1`——桶从空补满需要 **100 秒**，但 60 秒后 key 就过期了。

后果：用户打空桶后，第 60 秒 key 消失，下次访问重新初始化为**满桶**。实际放行速率变成 100 次/分钟，而设计意图是 1 次/秒。

**修正**：`TTL = ceil(capacity / rate) + 余量`，即 100s + buffer。

---

### 5. 漏桶（Leaky Bucket）

**语义**：请求匀速流出，超出部分排队或丢弃。

与令牌桶的核心区别：**令牌桶允许突发，漏桶强制匀速**。

Redis 场景下实现复杂度高于令牌桶且收益不明显，生产中用得少。选型时除非明确要求「严格匀速」，否则优先令牌桶。

---

## 四、选型决策树

```
需要「一次成功后冷却 N 秒」？          → 冷却型 SET NX EX
需要「固定周期内最多 N 次」？           → 固定窗口 INCR（接受边界突刺）
需要「任意连续 N 秒内最多 M 次」？      → 分段滑动窗口（推荐）/ ZSet 精确版
需要「允许突发，长期匀速」？            → 令牌桶
需要「严格匀速」？                      → 漏桶
```

---

## 五、工程实践

### 1. 限流必须在业务动作之前

```java
// ❌ 先干活再限流 —— 被拒时破坏已造成
codeStore.saveCode(scene, identifier, code);   // 验证码已写入
codeStore.enforceSendInterval(scene, identifier);  // 才检查
codeStore.enforceDailyLimit(scene, identifier);

// ✅ 先限流，通过了再干活
codeStore.enforceSendInterval(scene, identifier);
codeStore.enforceDailyLimit(scene, identifier);
codeStore.saveCode(scene, identifier, code);
```

本项目这个 bug 的实际后果：用户点「重新发送」被限流拒绝，**但他手上那个还有效的验证码已经被覆盖了**——既不能用旧码，也没拿到新码。

### 2. 多个限流器串联要整体回滚

```java
enforceSendInterval(...);   // 通过，已占用 60s 冷却槽位
enforceDailyLimit(...);     // 拒绝 → 冷却槽位白占，用户白等 60 秒
```

同样，业务动作失败时（短信网关报错）配额已被扣。

**解法**：合并进一个 Lua，任一环节失败整体回滚。

```lua
if redis.call('EXISTS', KEYS[4]) == 1 then return 3 end                    -- 锁定中
if redis.call('SET', KEYS[1], '1', 'EX', ARGV[2], 'NX') == false then return 1 end  -- 冷却中
local n = redis.call('INCR', KEYS[2])
if n == 1 then redis.call('EXPIRE', KEYS[2], ARGV[5]) end
if n > tonumber(ARGV[3]) then
    redis.call('DECR', KEYS[2])   -- 回滚配额
    redis.call('DEL', KEYS[1])    -- 回滚冷却占位
    return 2
end
redis.call('HSET', KEYS[3], 'code', ARGV[1], 'attempts', '0')
redis.call('EXPIRE', KEYS[3], ARGV[4])
return 0
```

### 3. 返回剩余时间

不返回剩余秒数，前端只能硬编码倒计时，后端改配置后前后端脱节。

- **HTTP 429** + `Retry-After` 头（RFC 6585）
- 或在响应体带 `retryAfter` 字段
- 前端点击后**立即**开始本地倒计时，收到 429 时用 `Retry-After` 校准

### 4. key 命名与过期时间

```
{业务}:{限流类型}:{主体}:{维度}
auth:code:last:REGISTER:13800138000
auth:code:count:REGISTER:13800138000:20261210
rate:bucket:user:123
```

**TTL 必须 >= 状态自然消亡所需时间**：

| 算法 | TTL |
|---|---|
| 冷却型 | 冷却时间本身 |
| 固定窗口 | 到周期结束（**不是固定 1 天**） |
| 滑动窗口 | 窗口长度 |
| 令牌桶 | `ceil(capacity / rate)` + 余量 |

TTL 短于状态消亡时间 → 状态被提前清空并重置，限流实际比设计宽松。

### 5. 敏感主体不要明文进 key

手机号、邮箱是 PII。key 会出现在 RDB/AOF 快照、慢日志、监控采样中。

```java
// ❌ auth:code:count:REGISTER:13800138000:20261210
// ✅ auth:code:count:REGISTER:{sha256(identifier + salt)}:20261210
```

### 6. 监控

- 限流命中率（被拒 / 总请求），突增告警
- 分维度统计，定位是哪个主体在刷
- 配额消耗速率，评估阈值是否合理

---

## 六、本项目限流现状

| 限流器 | 位置 | 算法 | 粒度 | 状态 |
|---|---|---|---|---|
| `enforceSendInterval` | `RedisVerificationCodeStore.java:81` | 冷却型 | 手机号 + 场景 | ✅ `SET NX EX`（本轮修复） |
| `enforceDailyLimit` | `RedisVerificationCodeStore.java:94` | 固定窗口 | 手机号 + 场景 | ❌ INCR + EXPIRE 非原子、超限不回滚、依赖 JVM 时区 |
| `TokenBucketRateLimiter` | `relation/ratelimit` | 令牌桶 | 用户 | ⚠️ Lua 正确，但 TTL 60s < 补满时间 100s；`capacity`/`rate` 硬编码 |
| 跨场景聚合 | — | — | 手机号（全部场景） | ❌ 缺失，轮换 scene 可 3 倍绕过 |
| IP 维度 | — | — | IP | ❌ 缺失，换手机号可无限刷 |
| 短信通道 QPS | — | — | 全局 | ❌ 缺失，下游资源无保护 |

**L3 / L4 层完全缺失**是当前最大的暴露面——L1/L2 做得再精确，攻击者换维度就绕过去了。

---

## 七、面试怎么答

「Redis 怎么实现限流」是后端高频题。回答结构建议：**先分类，再给选型依据，最后说坑**。

> 限流要先分清语义。「一次成功后冷却」用 `SET NX EX` 最合适——单命令原子、TTL 自动清理、没有窗口边界突刺；「固定周期内最多 N 次」用 `INCR` + `EXPIRE`，但要放进 Lua，否则进程崩在中间会留下没有 TTL 的 key；「任意连续 N 秒内最多 M 次」用分段滑动窗口，比 ZSet 精确版省内存；「允许突发、长期匀速」用令牌桶。
>
> 几个容易踩的坑：一是 `GET` + `SET` 两步实现冷却，并发下会全部放行，必须用 `SET NX EX`；二是固定窗口有边界突刺，跨窗口瞬间能发两倍量；三是令牌桶的 TTL 必须大于等于 `capacity / rate`，否则桶会在补满前被清空重置，等于限流失效。
>
> 另外限流粒度要覆盖绕过路径——按 scene 隔离的日配额，攻击者轮换 scene 就能翻倍。

这样答既有分类又有取舍依据，还体现了踩坑经验。

---

## 八、新增限流器自检清单

- [ ] 主体 / 动作 / 窗口三要素明确
- [ ] 算法按语义选（不是按熟悉度）
- [ ] 判据通过：崩溃测试（中间崩溃留什么）+ 并发测试（会不会都通过）
- [ ] 限流在业务动作**之前**执行
- [ ] 多限流器串联能整体回滚
- [ ] TTL >= 状态自然消亡时间
- [ ] 遍历了所有隔离维度，最坏组合的总配额可接受
- [ ] key 无明文 PII
- [ ] 被拒时返回 429 + 剩余时间
- [ ] 有并发测试用例，断言精确到**放行数量**
