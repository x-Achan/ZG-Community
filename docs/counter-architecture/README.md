# 计数模块架构图

从用户场景出发的全链路图，描述 `com.zhiguang.counter` 模块的：
**点赞 / 取消写路径 → Redis 判重与计数 → Kafka 异步落库 → 定时对账**，以及读路径的批量读与兜底。

## 文件

| 文件 | 内容 |
|---|---|
| `index.html` | 总入口：四张图 + 链路说明 + 设计点与实测数据 + 已知缺口（浏览器直接打开） |
| `01-overview.svg` | 全链路总览：用户场景、应用入口、CounterService、Redis / Kafka / MySQL、消费与对账旁路 |
| `02-write-path.svg` | 写路径 `toggle` 六步流程，右侧标注每步的设计点与代价 |
| `03-read-path.svg` | 读路径：`getCounts` 批量读、`getActionPostIds` pipeline + SQL 兜底、`getCount` single-flight、`isLiked` |
| `04-async-reconcile.svg` | `CounterEventConsumer` 末态合并批量落库；`CounterReconcileTask` ZSet 轮询与 Lua 差值修正 |

图里的类名、方法名、Lua 脚本名、Redis key 格式均与代码一致；数值来自
[`docs/test-results/counter-test-report.md`](../test-results/counter-test-report.md)（代码版本 `f920da0`）。

## 用法

- 浏览：直接用浏览器打开 `index.html`。
- 插入文档：SVG 是独立文件，可直接放进 Markdown：

```md
![计数模块全链路总览](./docs/counter-architecture/01-overview.svg)
```

- 主题：每张 SVG 自带浅色样式，并在 `prefers-color-scheme: dark` 下切换深色配色。
- 重新生成 / 改数据：直接编辑对应 SVG 文本，或修改 `index.html` 中对应说明。
