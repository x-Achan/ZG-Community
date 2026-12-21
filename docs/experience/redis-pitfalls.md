# Redis 使用经验：可复用的原则与判据

本文档从验证码模块的实测缺陷中抽象而来，每条原则都附「判据 → 反例 → 正例」，可直接套用到新场景。

所有反例均来自本项目真实代码，标注了位置，便于对照。

---

## 原则一：多命令组合必须收敛成原子操作

这是 Redis 使用中最高频、危害最大的一类问题。

### 判据（两条，任一不通过就必须改）

**① 崩溃测试**——进程在任意两条命令之间崩溃，Redis 会留下什么？

如果会留下「没有 TTL 的 key」「计数已加但业务没做」「锁没释放」等坏状态，就必须收敛。

**② 并发测试**——两个请求同时执行，会不会都通过检查？

如果会，就是典型的 TOCTOU（检查时与使用时不一致），限流、配额、幂等全部形同虚设。

### 原子性分级

| 方式 | 原子？ | 说明 |
|---|---|---|
| 单条命令（`SET NX EX` / `INCR` / `HINCRBY` / `GETDEL`） | ✅ | Redis 单线程执行，天然原子 |
| Lua 脚本 | ✅ | 整个脚本作为一个整体执行，可在脚本内分支 |
| `MULTI` / `EXEC` | ⚠️ | 执行是原子的，但**不能根据中间结果分支** |
| Pipeline | ❌ | **只是批量发送，不原子**——常见误解 |
| 多条独立命令 | ❌ | 崩溃和并发都会出问题 |

### 反例

| 位置 | 问题 | 崩溃测试 | 并发测试 |
|---|---|---|---|
| `RedisVerificationCodeStore.java:84`（已修） | GET + SET 实现间隔限流 | 无影响 | ❌ 50 并发放行 3 个（实测） |
| `RedisVerificationCodeStore.java:99` | INCR + EXPIRE 实现日限额 | ❌ 留下无 TTL 的 key | — |
| `RedisVerificationCodeStore.java:40` | 3 次 HSET + 1 次 EXPIRE | ❌ 留下永不过期的验证码 | — |
| `RedisVerificationCodeStore.java:54` | HGETALL → 内存判断 → HSET/DEL | — | ❌ 可绕过 `maxAttempts`、验证码可重放 |
| `RedisRefreshTokenStore.java:29-36` | `isTokenValid` + `revokeToken` 两步 | — | ❌ 同一 refresh token 可并发换出多对令牌 |

### 正例

**单命令能表达就用单命令**

```java
// ❌ GET + SET，两步非原子
String existing = redisTemplate.opsForValue().get(key);
if (existing != null) throw new RuntimeException("发送太频繁");
redisTemplate.opsForValue().set(key, "1", interval);

// ✅ SET NX EX，一条命令完成「检查 + 占位 + 过期」
Boolean acquired = redisTemplate.opsForValue().setIfAbsent(key, "1", interval);
if (!Boolean.TRUE.equals(acquired)) {
    throw new RuntimeException("发送太频繁，请稍后重试");
}
```

**需要分支就上 Lua**

```lua
-- INCR + EXPIRE + 超限回滚，一次完成
local n = redis.call('INCR', KEYS[1])
if n == 1 then redis.call('EXPIRE', KEYS[1], ARGV[2]) end
if n > tonumber(ARGV[1]) then
    redis.call('DECR', KEYS[1])   -- 回滚，保持计数语义准确
    return -1
end
return n
```

本项目已有正确示范：[CounterService.java:25-34](../../src/main/java/com/zhiguang/counter/service/CounterService.java#L25) 的 `INCR_IF_EXISTS` 和 `TOGGLE_BIT` 两个 Lua 脚本。

---

## 原则二：写入必须携带 TTL，且与写入原子

### 判据

**是否存在任何一条不带 TTL 的写路径？**

Redis 的 key 如果没有 TTL 就永远不会消失。即使业务上认为「这个 key 会被后续逻辑删掉」，也不能依赖——崩溃、异常分支、代码重构都可能让删除路径失效。

### 铁律

```java
// ❌ 裸写，后续单独设过期
ops.put(key, FIELD_CODE, code);
redisTemplate.expire(key, ttl);

// ✅ 写入即带 TTL
redisTemplate.opsForValue().set(key, value, ttl);
```

Hash 结构无法在 `HSET` 时带 TTL，必须用 Lua 包住 `HSET` + `EXPIRE`：

```lua
redis.call('HSET', KEYS[1], 'code', ARGV[1], 'attempts', '0')
redis.call('EXPIRE', KEYS[1], ARGV[2])
```

### TTL 到期点的选择

| 语义 | TTL 写法 |
|---|---|
| 固定有效期（验证码 5 分钟） | `Duration.ofMinutes(5)` |
| 到自然周期结束（当日配额） | 算到当天 24 点的剩余时间，而非固定 1 天 |
| 冷却窗口（限流） | 窗口长度本身 |

`Duration.ofDays(1)` 不等于「到今天结束」——23:59 首次写入会活到次日 23:59。key 里带日期维度时不影响正确性，但会多占一天内存。

---

## 原则三：按语义选数据结构

| 语义 | 结构 | 命令 |
|---|---|---|
| 单值 + 存在性判断 + 冷却 | String | `SET NX EX` |
| 多字段 + 需要原子自增某字段 | Hash | `HINCRBY` / Lua |
| 需要排序、范围、游标分页 | ZSet | `ZADD` / `ZRANGEBYSCORE` |
| 去重、集合运算 | Set | `SADD` / `SINTER` |
| 位级布尔（是否点赞/收藏） | String 位图 | `SETBIT` / `GETBIT` |
| 先进先出队列 | List | `LPUSH` / `RPOP` |

**判断依据不是「数据长什么样」，而是「要支持什么操作」。**

验证码选 Hash 是因为需要 `code` 和 `attempts` 两个字段，且 `attempts` 需要原子自增。如果用 String 存 JSON，解析开销大且无法原子改字段。

---

## 原则四：限流算法按语义选，不是按熟悉度选

限流与配额是独立专题，完整内容见 **[redis-rate-limit.md](redis-rate-limit.md)**：四层粒度与绕过路径、五种算法（冷却型 / 固定窗口 / 滑动窗口 / 令牌桶 / 漏桶）的实现与坑、选型决策树、工程实践。

核心结论：先明确「主体 / 动作 / 窗口」三要素，再选算法；每加一个隔离维度就是一条绕过路径。

---

## 原则五：key 设计

### 命名规范

```
{业务}:{实体}:{维度}:{id}
```

示例：`auth:code:REGISTER:13800138000`、`counter:post:like:123`

冒号分层便于用 `SCAN` 按前缀排查，也便于 Redis 客户端做可视化分组。

### 敏感信息不要明文进 key

手机号、邮箱属于 PII。明文进 key 意味着 RDB/AOF 快照、慢日志、`MONITOR` 抓包、监控采样全链路都可能泄露。

```java
// ❌ auth:code:REGISTER:13800138000
// ✅ auth:code:REGISTER:{sha256(identifier + salt)}
```

哈希后 key 长度固定（64 字符），既隐藏 PII 又让长度可预测。

### 存的值也要考虑泄露影响

验证码明文存 Redis，一旦被拖库就能直接登录。应存 `HMAC-SHA256(code, 服务端密钥)`，校验时对输入做同样 HMAC 再比对。

6 位数字只有 100 万种可能，单纯 SHA-256 会被彩虹表秒破，**必须用带服务端密钥的 HMAC**。

---

## 原则六：危险命令

| 命令 | 问题 | 替代 |
|---|---|---|
| `KEYS pattern` | 全库扫描，阻塞单线程，O(N) | `SCAN` 游标迭代 |
| `MONITOR` | 性能雪崩，仅调试用 | 慢日志 |
| `FLUSHALL` / `FLUSHDB` | 不可逆 | 删除指定 key |

本项目 [RedisRefreshTokenStore.java:42](../../src/main/java/com/zhiguang/auth/token/RedisRefreshTokenStore.java#L42) 的 `revokeAll` 用了 `keys()`，需改为 `SCAN`。

---

## 原则七：返回值防御

Spring Data Redis 的包装类型返回值可能为 `null`：

```java
// ❌ 自动拆箱，null 时 NPE
if (!acquired) { ... }

// ✅ 显式判空
if (!Boolean.TRUE.equals(acquired)) { ... }
```

`increment()` 同理。**但过度防御会掩盖失败**：如果 `count == null` 时静默跳过限流，限流失效且不报任何错——这是最坏的失败模式。遇到 `null` 应该 fail-fast 抛异常，而不是放过。

---

## 原则八：配置值不要存进 Redis

```java
// ❌ maxAttempts 是配置项，却每个 key 存一份
ops.put(key, FIELD_MAX_ATTEMPTS, String.valueOf(properties.getVerification().getMaxAttempts()));
```

代价：每个 key 多占内存、改配置后老 key 不生效、读取时多解析一个字段。配置值在读取时从 `properties` 拿即可。

**判断依据：这个值是「业务状态」还是「配置」？** 配置不进 Redis。

---

## 验证方法论：并发问题只能靠并发测试发现

这是本次实践最重要的一条。

验证码间隔限流的 GET + SET 缺陷，在串行测试中表现完全正常——3 次串行请求的结果是 200 / 401 / 401，看起来完全正确。只有 50 并发同时打同一个手机号，才暴露放行 3 个。

**任何涉及「检查后写入」「先读后改」的模式，都必须有一个并发用例。**

配套的测试设计：

| 用例 | 线程数 | 数据 | 验证什么 |
|---|---|---|---|
| 基线吞吐 | N | 每请求不同 key | 链路能否抗压、延迟分布 |
| 串行限流 | 1 | 同一 key 多次 | 限流基本语义 |
| **并发原子性** | N | 同一 key 同时 | 限流是否原子（放行数必须为 1） |
| 数据完整性 | 1 | 同一 key 多次 | 被拒请求是否破坏了已有状态 |

并发用例的断言要精确到**放行数量**，而不是「大部分被拒」。

---

## 本项目 Redis 使用清单

| 模块 | 结构 | 用途 | 原子性 |
|---|---|---|---|
| `auth/verification` | Hash | 验证码 + 尝试计数 | ❌ 待修（`saveCode` 4 次往返、`verify` 三步） |
| `auth/verification` | String | 发送间隔 | ✅ `SET NX EX` |
| `auth/verification` | String | 每日限额 | ❌ INCR + EXPIRE 非原子 |
| `auth/token` | String | refresh token 白名单 | ⚠️ 校验与撤销非原子、`keys()` 扫描 |
| `counter` | String 位图 | 点赞/收藏状态 | ✅ Lua |
| `counter` | String | 计数值 | ✅ Lua `INCR_IF_EXISTS` |
| `counter` | Set | 对账采样索引 | ✅ |
| `feed` | ZSet | 收件箱、作者发帖箱、游标分页 | ⚠️ 逐粉丝 ZADD，N+1 往返 |
| `feed` | Set | 大 V 集合 | ✅ |
| `knowpost` | ZSet | 热门榜（版本化） | ⚠️ 先 delete 再 add 有空窗 |
| `relation` | Hash | 关系列表缓存 | — |
| `relation/ratelimit` | Hash | 令牌桶 | ✅ |

---

## 新增 Redis 逻辑时的自检清单

- [ ] 崩溃测试：任意两条命令之间崩溃，Redis 留下什么？
- [ ] 并发测试：两个请求同时执行，会不会都通过检查？
- [ ] 所有写路径都带 TTL，且 TTL 与写入原子
- [ ] 数据结构是按「要支持的操作」选的，不是按「数据长什么样」
- [ ] key 命名符合 `{业务}:{实体}:{维度}:{id}`，无明文 PII
- [ ] 存的值泄露后影响可控（敏感值用 HMAC）
- [ ] 没有用 `KEYS`
- [ ] 包装类型返回值用 `Boolean.TRUE.equals()`，且 `null` 时 fail-fast
- [ ] 没有把配置值存进 Redis
- [ ] 有对应的并发测试用例，断言精确到放行数量
