# counter 计数模块测试报告

> 2026-12-21 · 代码版本 `f920da0` · 测试脚本 `src/test/java/com/zhiguang/counter/bench/` · 原始 CSV 可由 `*Bench` 测试类重跑生成
>
> 环境：Windows 单机，MySQL 8.0.46 (3306) / Redis 8.10.2 (6379) / Kafka 3.9.2 KRaft 单 broker (9092)，JDK 21.0.9。旧方案基线在测试内用 JDBC 等价模拟，跑完清理。

## 一句话结论

计数模块的 6 个设计点全部有可量化对照数据：**判重从"并发多计 52 次"降到 0 偏差；热点行锁等待 499→0；明细 INSERT 500→3 条；缓存回源 200→1 次 SQL；TTL 100 个 key 分散在 7204~8385s；对账 1 轮修回大幅漂移、单轮 200 帖仅 1 条 SQL / 372ms**。同时测出 3 个需要如实说明的取舍/短板，以及 1 个已稳定复现、尚未修复的冷缓存竞态缺陷。

---

## 1. 测试概述

### 1.1 被测对象

| 项 | 值 |
|---|---|
| 模块 | `com.zhiguang.counter` |
| 接口 | `POST /api/v1/counter/{postId}/like`、`DELETE /api/v1/counter/{postId}/unlike`、`POST /api/v1/counter/{postId}/fav`、`DELETE /api/v1/counter/{postId}/unfav`（当前实现，见 §6.2 问题 6） |
| 入口 | `CounterService.toggle` / `getCount` / `getCounts` / `isLiked` / `getActionPostIds`；`CounterEventConsumer.onMessages`；`CounterReconcileTask.doReconcile` |
| 核心逻辑 | Redis 位图 + Lua 原子判重；Redis 计数键（TTL 抖动）；Kafka 异步事件（分区键 `eid:uid`，消费端末态合并 + 幂等批量落库）；MySQL `like_record` 为真相源；位图按需重建 + SQL 兜底；定时对账 |
| 存储 | Redis（计数键 / 位图 / ready 标记 / 对账索引 ZSet）、Kafka（`counter-events`，6 分区）、MySQL（`like_record`） |

### 1.2 测试目标

按业务场景验证设计是否成立，并给出前后方案的量化对比：

| 场景 | 业务问题（不做会怎样） | 对应设计点 |
|---|---|---|
| A 单用户连点/重试 | 手抖、网络重试、多端并发点两次，计数翻倍、明细重复 | 位图 Lua 原子判重；消费端末态合并 / 幂等 |
| B 爆款帖热点 + 突发流量 | 热点帖每秒大量点赞，主表同行 `UPDATE` 串行 + 行锁等待；每次点赞同步写明细造成写放大 | 计数抽离主表走 Redis；Kafka 异步 + 批量落库 |
| C 高频读 + 缓存失效 | Feed/详情页读计数；缓存过期瞬间大量请求同时回源打满 DB；大量 key 同一秒集体过期 | 256 分段锁 single-flight；MGET + 批量 GROUP BY；TTL 抖动 + ready 标记 |
| D 异常自愈 | Redis 重启/位图丢失后重复计数；Kafka 丢消息/发送失败导致计数漂移 | 位图按需重建 + SQL 兜底；发送失败回滚位图；对账差值修正 + 容忍窗口 |

### 1.3 结论摘要

| 场景 | 旧方案 / 无设计 | 新方案 | 结论 |
|---|---|---|---|
| A 单用户连点 | 100 并发计数 37~57（中位多计 **52** 次） | 只放行 **1** 次，Redis=1、DB=1 | ✅ 判重有效 |
| B1 爆款帖热点 | p99 **215.5ms**、吞吐 **905/s**、行锁等待 **199** | p99 **148.4ms**、吞吐 **1351/s**、行锁等待 **0** | ✅ 吞吐 +49%，p99 -31% |
| B2 突发 500 次 | INSERT **500** 条、行锁等待 **499** | INSERT **3** 条、行锁等待 **0**、明细 500 条一致 | ⚠️ DB 侧达成，接口 p99 未降 |
| C1 缓存失效 | 回源 **200** 次 SQL | 回源 **1** 次 SQL | ✅ 回源 200→1（延迟换 DB 稳定） |
| C2 Feed 20 帖取计数 | 热 7.03ms；冷 20 条 SQL / 59.3ms | 热 **0.40ms**（约 17×）；冷 **1** 条 SQL / 21.4ms | ✅ 批量读有效 |
| C3 TTL 抖动 | 固定 TTL 100 key 同一秒过期 | 100 key 分散在 **7204~8385s**，97 种取值 | ✅ 打散过期 |
| D 异常自愈 | 无对账时漂移只能等 TTL（2h~2h20m） | 位图 1000 行重建 **60ms**；对账 1 轮修大幅漂移；单轮 200 帖 **372ms / 1 SQL**；发送失败可回滚 | ✅ 自愈有效 |

---

## 2. 测试方法

### 2.1 工具选型：为什么不用 JMeter

auth 模块的 HTTP 层压测用 JMeter；counter 模块改用 **JUnit 5 + Spring Boot Test + Java 并发**，原因：

1. 需要直接注入 `CounterService`，精确控制"同一用户 / 不同用户"的并发集合与切换时序，JMeter 只能通过 HTTP 间接构造；
2. 需要在测试内用 JDBC 等价模拟旧方案（临时表热点行 `UPDATE`、同步单条 `INSERT`）做 A/B，JMeter 无法做；
3. 需要采集 MySQL 状态变量、Redis `PTTL`、位图 `GETBIT`，以及做故障注入（删位图、让 Kafka 发送失败、注入计数漂移），这些是 service/存储层行为，HTTP 压测覆盖不到。

测试类以 `*Bench` 命名，Surefire 默认只匹配 `*Test`，因此 `mvn test` 不会误跑这些会写本地库的压测用例。

### 2.2 并发模型与指标口径

- **并发起跑**：`BenchUtil.runThreads(n, task)` 用固定线程池 + `CountDownLatch` barrier，所有线程就绪后同时开始；
- **延迟**：每次调用前后用 `System.nanoTime()` 记录单次耗时，`BenchUtil.stats` 计算 p50 / p99、墙钟耗时、吞吐（ops / wall）；
- **多轮取中位**：B1 跑 3 轮取中位数；C2 热路径先各预热 100 轮，再按 5 轮交替先后顺序计时取中位数，避免 JIT 编译先后带来的偏差；
- **一致性核对**：每个场景结束都断言 `Redis 计数 == like_record 行数 == 预期值`，并检查异常数为 0。

### 2.3 对照实验与故障注入

| 场景 | 旧方案 / 无设计基线 | 新方案 | 说明 |
|---|---|---|---|
| A3 | `SELECT like_record` → 不存在则 `INSERT IGNORE` + 计数 +1 | `toggle`（位图 Lua + Redis 计数 + Kafka） | 旧逻辑用 JDBC 等价模拟 |
| B1 | 临时表 `bench_post_counter` 热点行 `UPDATE ... +1` | `toggle`（Redis 计数 + Kafka） | `know_posts.like_count` 已删，临时表还原旧写法，跑完 drop |
| B2 | `SELECT know_posts` + 同步 `INSERT like_record` + 主表计数 +1 | `toggle`（接口只写 Redis + 发 Kafka，消费端批量落库） | 500 次操作 |
| C1 | 无锁 200 并发各自 `COUNT(*)` 回源 | 分段锁 single-flight `getCount` | 计数 key 预先删除 |
| C2 | 循环 20 次 `getCount` | 1 次 `getCounts`（MGET + 批量 GROUP BY） | 热 / 冷两条路径 |
| C3 | 固定 TTL `EX 7200` | TTL = 7200 + rand(0..1200)s；ready 短于位图 | 各 100 个 key |
| D2 | 无对账：只能等计数 key TTL（7200~8400s）过期重建 | 手动触发一轮 `doReconcile()` | 注入 6 种漂移 |
| D4 | 无补偿：位图已改、事件发不出去 | spy 让 `publish` 抛异常，观察位图回滚与重试 | `@MockitoSpyBean` |

### 2.4 指标采集

- **SQL 条数**：读 `performance_schema.global_status` 的 `Com_select` / `Com_insert` 差值，并扣除探测语句自身；
- **避免连接初始化噪声**：压测前把 Hikari 50 条物理连接全部建好（MySQL 驱动每建一条物理连接会执行若干 `SELECT @@session...` 初始化查询，会污染 `Com_select`）；
- **行锁等待**：`INNODB_ROW_LOCK_WAITS` 增量；B1 在 `awaitTrue("200 条明细落库")` 之后再读，确保覆盖消费端异步写明细阶段；
- **TTL / 位图 / DB**：Redis `PTTL`、`GETBIT`，MySQL `COUNT(*)`；
- **原始数据**：每个场景由 `BenchUtil.writeCsv` 写一份 CSV 到 `docs/test-results/counter/raw/`（当前文档目录只保留本报告，需要原始 CSV 时重跑对应测试即可重新生成）。

### 2.5 环境隔离与可复现

- **数据隔离**：专用测试帖子 ID `990000000000000000+`、合成用户 ID `990000000000010000+`，与真实用户/帖子不重叠；
- **屏蔽定时任务**：`NoSchedulingConfig` 用 no-op `TaskScheduler` 替换默认调度器（热门榜重建等 `@Scheduled` 会往 `Com_select` 灌查询噪声），需要时在测试里手动调 `doReconcile()`；
- **停掉无关消费者**：只保留 `counter-events` 的监听容器，停掉关系/Feed 投影消费者，避免 canal-outbox 带来的 DB/Redis 噪声；
- **预热**：Hikari 50 连接、Redis 连接、Kafka producer 元数据（`partitionsFor`）全部预热后再计时；
- **清理**：每个用例 `@AfterEach` 删除测试帖、`like_record`、Redis 计数/位图/索引 key、`bench_post_counter` 临时表；测试结束后额外核对测试数据为 0、Kafka 消费组无积压。

### 2.6 测试边界与局限

- **单机同机**：压测线程、应用、中间件在同一台 Windows 机器上，绝对延迟/吞吐不代表生产，结论只看前后相对差异；
- **基线为等价模拟**：未回退 git 历史代码；B1 旧基线只测热点行 `UPDATE`，不包含明细写入与 Kafka，因此 p99 差异不能全部归因于行锁；
- **B2 p99 样本不足**：500 次操作、200 线程（每线程 2~3 次），尾部样本少，660→728ms 只作参考，不作为"变差 10%"的稳定结论；主结论用行锁等待 499→0、INSERT 500→3 条、最终一致；
- **C1 的 p99 98.9ms 是设计取舍**（用瞬时延迟换 DB 回源 200→1），不是缺陷；
- **D2 / D3 的 SQL 计数依赖环境干净**：测试前快照并清空 `cnt:index`，D3 断言放宽为 `SELECT <= 2`（允许 1 条环境噪声），核心是证明不是 200 条。

---

## 3. 测试工具与环境

| 项 | 值 |
|---|---|
| 测试框架 | JUnit 5（Jupiter）+ Spring Boot Test（`@SpringBootTest`、`@MockitoSpyBean`） |
| 并发工具 | Java 21 线程池 + `CountDownLatch`（`BenchUtil.runThreads`） |
| 数据库 | MySQL 8.0.46，端口 3306，库 `zhiguang`；`JdbcTemplate` + `SHOW GLOBAL STATUS` / `performance_schema.global_status` |
| 缓存 | Redis 8.10.2，端口 6379（密码 123321）；`StringRedisTemplate` + `redis-cli` 交叉核对 |
| 消息队列 | Kafka 3.9.2（KRaft 单 broker，端口 9092）；`KafkaTemplate`、`RecordMetadata`、`Utils.murmur2` |
| JDK / 构建 | JDK 21.0.9；Maven 3.9.16（离线 `mvn -o`） |
| 连接池 | HikariCP，最大连接 50（压测前预热） |
| 原始数据 | `docs/test-results/counter/raw/*.csv` |
| 未使用 | JMeter（auth 模块使用；本模块需要 service 级注入与故障注入） |

**测试数据**：专用帖子 ID `990000000000000000+`；合成用户 ID `990000000000010000+`；B1/B2 临时表 `bench_post_counter`（测试结束 drop）。全部测试数据跑完即清理。

---

## 4. 测试场景

| 场景 | 用例 | 设计点 | 做法 / 对照 | 关键指标 | 脚本 |
|---|---|---|---|---|---|
| A 单用户连点 | A1 100 并发同用户点赞 | Lua 原子判重 | 100 线程同时 `toggle(on=true)` | 放行次数、Redis 计数、DB 行数、p99 | `ScenarioAToggleDedupBench` |
| A | A2 100 并发同用户取消 | 取消方向原子性 | 先预置已赞，100 线程同时 `toggle(on=false)` | 放行次数、计数、行数 | 同上 |
| A | A3 旧逻辑基线 | 查→插→加 两步竞态 | 100 并发模拟旧逻辑，5 轮取中位 | 多计次数 | 同上 |
| A | A4 快速切换 | 最终态 = 最后意图 | 串行 like→unlike→like→unlike→like | 最终计数、明细行数 | 同上 |
| B 热点 + 突发 | B1 200 并发赞同一帖 | 计数抽离主表 | 临时表热点行 `UPDATE` vs `toggle`，3 轮中位 | p99、吞吐、`INNODB_ROW_LOCK_WAITS` | `ScenarioBHotPostBench` |
| B | B2 突发 500 次点赞 | Kafka 异步批量落库 | 旧完整同步链路 vs `toggle` + 消费端批量 | INSERT 语句数、行锁等待、端到端耗时、p99 | 同上 |
| B | B3 重复投递 | 消费端幂等 | 同一事件投递 2 次 | `like_record` 行数 | 同上 |
| B | B4 分区键 | `eid:uid` 局部有序 | 同一 key 发送 2 次，校验分区与 murmur2 期望 | 是否同分区 | 同上 |
| C 高频读 | C1 缓存击穿 | 256 分段锁 single-flight | 删计数 key 后 200 并发 `getCount`，对比无锁 `COUNT(*)` | 回源 SQL 数、p99 | `ScenarioCQueryCacheBench` |
| C | C2 Feed 20 帖取计数 | MGET + 批量 GROUP BY | 循环 `getCount` vs `getCounts`，热/冷路径 | 耗时、回源 SQL 数 | 同上 |
| C | C3 TTL 抖动 | 防雪崩 + ready 标记 | 100 key 抖动 TTL vs 固定 TTL；比较 ready 与位图 TTL | TTL 分布、极差、不同取值数 | 同上 |
| D 异常自愈 | D1 位图丢失恢复 | 按需重建 + SQL 兜底 | 删位图/ready 后 `isLiked`、`getActionPostIds`、重复点赞、取消点赞 | 重建耗时、SQL 数、状态正确性 | `ScenarioDResilienceBench` |
| D | D2 对账漂移修复 | 差值修正 + 容忍窗口 | 注入 +5000 / -10 / +500 / +1000 / +1001 / 0 漂移 | 修复前后值、修复率、耗时、SQL 数 | 同上 |
| D | D3 对账单轮成本 | ZSet 轮询 + 批量 GROUP BY | 200 个计数 key，一轮 `doReconcile()` | 耗时、SQL 数 | 同上 |
| D | D4 发送失败补偿 | 失败回滚位图 | spy 让 `publish` 抛异常，再恢复重试 | 位图、计数键、DB 行数、重试结果 | `ScenarioDCompensationBench` |
| 已知缺陷 | E1 冷缓存竞态 | （缺陷复现，非验收） | spy 在 `publish` 返回前插入明细 | 计数是否 +1 多计 | `KnownIssueColdCacheRaceBench`（`@Disabled`） |

---

## 5. 测试结果

### 5.1 场景 A：单用户连点 / 重试（判重）

**A1 新方案 100 并发同用户点赞**：`changed=true` 恰好 1 次，Redis 计数 = 1，`like_record` = 1，0 异常；p50 51.33ms，p99 81.53ms，吞吐 1220/s。✅

**A2 新方案 100 并发同用户取消**：`changed=true` 恰好 1 次，Redis 计数 = 0，`like_record` = 0；p50 23.52ms，p99 27.58ms，吞吐 3448/s。✅

**A3 旧逻辑基线（5 轮）**：

| 轮次 | 计数（应为 1） | 多计 |
|---|---|---|
| round-1 | 53 | 52 |
| round-2 | 37 | 36 |
| round-3 | 46 | 45 |
| round-4 | 57 | 56 |
| round-5 | 56 | 55 |

中位多计 **52 次**；旧逻辑 p50 12.29ms / p99 63.13ms（最后一轮区间），吞吐 ~1500/s。✅ 基线有效。

**A4 快速切换**：串行 like→unlike→like→unlike→like 后 Redis 计数 = 1、`like_record` = 1，最终态与最后意图一致。✅

原始数据文件（测试运行生成）：`scenario-a-dedup-burst.csv`、`scenario-a-old-baseline.csv`

### 5.2 场景 B：爆款帖热点 + 突发流量

**B1 200 并发赞同一帖（3 轮中位）**：

| 方案 | 计数 | p50 | p99 | 吞吐 | 行锁等待增量 |
|---|---|---|---|---|---|
| 旧方案：热点行 `UPDATE like_count = like_count + 1` | 200 | 110.0ms | 215.5ms | 905/s | 199 |
| 新方案：Redis 计数 + Kafka | 200 | 82.4ms | 148.4ms | 1351/s | **0** |

Redis 计数与 `like_record` 行数均为 200，0 异常。吞吐 +49%，p99 -31%，行锁等待 199→0。✅

**B2 突发 500 次点赞**：

| 方案 | 明细行数 | p50 | p99 | 操作总耗时 | 吞吐 | INSERT 语句数 | 行锁等待 | 端到端（含落库） |
|---|---|---|---|---|---|---|---|---|
| 旧方案：查帖子 + 同步 INSERT + 主表计数 | 500 | 104.2ms | 660.3ms | 751ms | 666/s | 500 | 499 | - |
| 新方案：`toggle`（Redis + Kafka 批量落库） | 500 | 42.4ms | 728.5ms | 803ms | 623/s | **3** | **0** | 949ms |

Redis 计数 = 500，`like_record` = 500，0 异常。⚠️ DB 侧目标达成（INSERT 500→3 条、行锁等待 499→0、最终一致），但**接口 p99 没有下降（660→728ms）**，原因见 §6.1。

**B3 重复投递**：同一事件投递 2 次后 `like_record` 仍为 1 行（消费端日志出现一次 `净新增 0/1 行`，即 `INSERT IGNORE` 命中唯一键）。✅

**B4 分区键**：`counter-events` 共 6 分区，同一 `eid:uid` 两次发送均落分区 3，与默认分区器 `murmur2(key) % 6` 的期望值一致。✅

原始数据文件（测试运行生成）：`scenario-b-hot-post.csv`、`scenario-b-burst.csv`

### 5.3 场景 C：高频读 + 缓存失效 + TTL 防雪崩

**C1 缓存击穿（200 并发，计数 key 已删，真值 50）**：

| 方案 | 回源 SELECT | p50 | p99 | 总耗时 | 吞吐 |
|---|---|---|---|---|---|
| 无锁 200 并发各自 `COUNT(*)` | 200 | 0.91ms | 3.53ms | 9ms | 22222/s |
| 新方案 single-flight `getCount` | **1** | 51.66ms | 98.86ms | 99ms | 2020/s |

200 个返回值全部为 50，0 异常。回源 200→1 达成；尾延迟 3.5→98.9ms 是"用延迟换 DB 稳定"的取舍（§6.1）。✅

**C2 Feed 20 帖取计数**（热路径预热 100 轮后、5 轮交替顺序取中位）：

| 路径 | 方案 | 耗时 | 回源 SELECT |
|---|---|---|---|
| 热路径（已缓存） | 循环 20 次 `getCount` | 7.03ms/次 | - |
| 热路径 | 1 次 `getCounts`（MGET） | **0.40ms/次**（约 17 倍） | - |
| 冷路径（计数 key 全删） | 循环 20 次 `getCount` | 59.31ms | 20 |
| 冷路径 | 1 次 `getCounts` | 21.42ms | **1** |

✅

**C3 TTL 抖动 + 位图 ready**：

| 方案 | key 数 | TTL 最小 | TTL 最大 | 极差 | 不同 TTL 取值数 |
|---|---|---|---|---|---|
| 抖动 TTL（`7200 + rand(0..1200)` 秒） | 100 | 7204s | 8385s | 1181s | 97 |
| 固定 TTL（`EX 7200`） | 100 | 7200s | 7200s | 0（实测 4ms 误差） | 1 |

位图 chunk PTTL = 2593110s，ready PTTL = 2591939s，**ready 比 chunk 短 1171s**（固定短 60s + chunk 自身抖动，保证 ready 存在时 chunk 一定未过期）。✅

原始数据文件（测试运行生成）：`scenario-c-singleflight.csv`、`scenario-c-mget.csv`、`scenario-c-ttl.csv`

### 5.4 场景 D：异常自愈与对账兜底

**D1 位图丢失 / 重建 / SQL 兜底**（测试帖预置 1000 条 `like_record`）：

| 步骤 | 结果 |
|---|---|
| 位图未就绪时 `isLiked` 触发重建（1000 行） | 返回 true，**重建耗时 60ms**；ready TTL 2591939s < chunk TTL 2592289s |
| ready 存在时 `getActionPostIds` | 命中正确，**DB SELECT = 0** |
| 删除位图 + ready 模拟重启后 `getActionPostIds` | 命中正确（SQL 兜底），**DB SELECT = 1** |
| 位图丢失后已赞用户再点一次赞 | `changed=false`，计数保持 1000，DB 仍 1000（无重复计数） |
| 正常取消点赞 | `changed=true`，计数 999，DB 999 |

✅

**D2 对账漂移修复与容忍窗口**（真值均为 10，一轮耗时 14ms、1 条 SELECT）：

| 注入漂移 | 对账前 | 对账后 | 是否修正 |
|---|---|---|---|
| +5000 | 5010 | 10 | ✅ |
| -10 | 0 | 10 | ✅ |
| +500 | 510 | 510 | ❌ 保持（容忍窗口内） |
| +1000 | 1010 | 1010 | ❌ 保持（`diff <= tolerance`） |
| +1001 | 1011 | 10 | ✅ |
| 0 | 10 | 10 | 保持（无漂移） |

6 个漂移帖中 3 个被修正（正向 >1000 两个 + 负向一个），符合设计语义。✅

**D3 对账单轮 200 帖成本**：**372ms，DB SELECT = 1**（ZSet 取队头 + `hasKey` + 1 条批量 GROUP BY + 200 次 Lua 差值修正）。✅

**D4 Kafka 发送失败补偿**：异常 `"点赞失败，请重试"`；位图 bit = false；计数键 = null；DB 0 行；恢复后重试 `changed=true, count=1, dbRows=1`。✅

原始数据文件（测试运行生成）：`scenario-d-bitmap.csv`、`scenario-d-reconcile-drift.csv`、`scenario-d-reconcile-cost.csv`

### 5.5 已知缺陷复现（E1，不计入验收）

`KnownIssueColdCacheRaceBench`（默认 `@Disabled`）用 spy 在 `publish` 返回前插入明细，稳定复现冷缓存下的重复计数：

```
changed=true toggle返回count=2 redisCount=2 dbRows=1   （正确应为 1）
```

说明：计数键缺失时，`toggle` 先 publish（等 ack），再查 `like_record` 真值并 `INIT_AND_INCR(truth, +1)`；若消费端在 `publish` 返回后、查真值前已把这条明细落库，真值已含本次点赞，再加 1 就多计。`getCount` 冷路径同理。该 +1 漂移落在对账 `tolerance=1000` 内，不会被自动修正，只能等 TTL 过期重建。详见 §6.2 问题 1。

---

## 6. 结论、取舍与已知问题

### 6.1 三个必须如实说明的取舍

1. **B2 接口 p99 没有变好（660→728ms）**：`CounterEventProducer.publish` 里 `kafkaTemplate.send(...).get(5s)` 同步等 broker ack，加上 `lettuce.pool` 配置了但 `pom.xml` 没引 `commons-pool2`、连接池未生效（Redis 单连接），突发 200 线程时被放大。异步化的真实收益应表述为 **DB 行锁等待 499→0、写放大 500→3 条 INSERT**，不是接口延迟。等 ack 是为了发送失败能回滚位图；若追求低延迟，可改异步回调 + 补偿/对账兜底。
2. **single-flight 用延迟换 DB 稳定**：200 并发回源 200→1 条 SQL，但 `synchronized` 锁内包含一次 Redis 二次检查，199 个等待线程逐个进锁查 Redis，p99 从 3.5ms 升到 98.9ms。只在缓存失效瞬间发生，可接受；若要优化，可把二次 GET 移到锁外。
3. **对账容忍窗口**：`diff <= 1000` 的正向漂移故意不修（防在途异步落库被误改），实测 +500 / +1000 保持原值，只能等计数键 TTL（7200~8400s，约 2h~2h20m）过期重建。这是"保护在途 vs 小漂移慢修"的取舍；若业务不能接受，需先确认在途最大量级再调小 `counter.reconcile.tolerance`。

### 6.2 被测代码已知问题（截至 `f920da0`）

| # | 级别 | 问题 | 位置 | 状态 | 测试覆盖 |
|---|---|---|---|---|---|
| 1 | P1 | 冷缓存 + 在途事件会 +1 多计：计数键缺失时先发事件、再查真值并 +1，消费端抢先落库则重复计入 | `CounterService.toggle` / `getCount` | 待修复 | `KnownIssueColdCacheRaceBench`（@Disabled，已复现 2 vs 1） |
| 2 | P1 | 消费者无错误处理器：DB 短时不可用会 0 延迟重试后跳过整批并提交位点，明细丢失；对账拿变小的真值反而会把计数下调 | `CounterKafkaConfig` / `CounterEventConsumer` | 待修复 | 未覆盖（未模拟 DB 故障） |
| 3 | P2 | 消费者缺字段校验：`etype`、`metric`、`uid` 未校验，未知 `metric` 可写入脏 `type` 行，`uid` 缺失会写成 0 | `CounterEventConsumer.onMessages` | 待修复 | 未覆盖 |
| 4 | P2 | 生产者 `.get(5s)` 同步等 ack；`TimeoutException` 被当"已发送"，future 后续失败无回调，可能静默丢事件（留下位图已赞、计数未加的漂移）；同时是 B2 p99 未降主因 | `CounterEventProducer.publish` | 待决策 | B2 间接体现 |
| 5 | P3 | `pom.xml` 未引入 `commons-pool2`，`spring.data.redis.lettuce.pool.max-active: 10` 实际不生效，Redis 走单连接多路复用 | `pom.xml` / `application.yaml` | 待确认 | B2 间接体现 |
| 6 | P2 | 取消收藏路径为 `DELETE /{postId}/unfav`，应为 `/fav` | `CounterController.java:39` | 待修复 | 未覆盖 HTTP 层 |
| 7 | P2 | 对账容忍窗口：`+≤1000` 正向漂移不修，等 TTL 过期（2h~2h20m） | `CounterReconcileTask.CORRECT_COUNTER` | 设计取舍 | D2 已验证 |
| 8 | P3 | 对账索引超过 200 条时单轮只处理最久未对账的 200 个；全量覆盖周期 = `ceil(N/200) × 5min`，当前规模（<200 帖）可一轮覆盖 | `CounterReconcileTask.doReconcile` | 暂不处理 | 未覆盖大规模 |

### 6.3 测试侧已做加固

- 压测类统一改名 `*Bench`，避免 `mvn test` 默认执行写本地数据；
- B1 行锁等待改为在 200 条明细落库后再读数，覆盖消费端异步阶段；
- C2 热路径改为预热 + 交替顺序计时，消除 JIT 偏差；
- D2/D3 增加 `cnt:index` 快照/清空/还原，D3 断言放宽为 `SELECT <= 2`，降低环境敏感度；
- 新增 B4 分区键断言（同一 `eid:uid` 同分区且符合 murmur2 期望）；
- 新增 `KnownIssueColdCacheRaceBench` 固化冷缓存竞态的复现，修复后可去掉 `@Disabled` 直接做回归用例；
- 旧 `CounterReconcileDeltaTest` 因 `LikeRecordMapper.insert` 已删而编译失败，已改用 `batchInsertIgnore` + ZSet 并修正清理逻辑。

---

## 7. 复现方式

前置：本地启动 MySQL（3306，库 `zhiguang`，表结构与 `db/schema.sql` 一致）、Redis（6379，密码 123321）、Kafka（9092，`config/kraft/server-test.properties` 测试实例，topic `counter-events` 6 分区）。

```bash
# 在项目根目录，JDK 21 + Maven（离线可用）
mvn -o -Dtest=ScenarioAToggleDedupBench test
mvn -o -Dtest=ScenarioBHotPostBench test
mvn -o -Dtest=ScenarioCQueryCacheBench test
mvn -o -Dtest=ScenarioDResilienceBench test
mvn -o -Dtest=ScenarioDCompensationBench test

# 已知缺陷复现（默认 @Disabled，需临时解除后单独跑）
mvn -o -Dtest=KnownIssueColdCacheRaceBench#coldCache_inFlightEvent_canDoubleCount test
```

测试使用专用帖子 ID（`990000000000000000+`）和合成用户 ID（`990000000000010000+`），每个用例结束自动清理 DB/Redis 数据；`bench_post_counter` 临时表测试结束 drop。

---

## 8. 测试代码与数据说明

- 测试代码：`src/test/java/com/zhiguang/counter/bench/`（`BenchUtil`、`CounterScenarioSupport`、`ScenarioAToggleDedupBench`、`ScenarioBHotPostBench`、`ScenarioCQueryCacheBench`、`ScenarioDResilienceBench`、`ScenarioDCompensationBench`、`KnownIssueColdCacheRaceBench`）
- 原始数据：运行对应 `*Bench` 测试类时，`BenchUtil.writeCsv` 会自动生成 10 份 CSV 到 `docs/test-results/counter/raw/`；本报告已收录全部关键汇总数据，原始 CSV 未随文档保留。
- 历史单次记录（4 份）与面试一页版（`SUMMARY.md`）的内容已全部合并进本报告，未再单独保留。
