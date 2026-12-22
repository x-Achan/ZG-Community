# 认证模块架构图

从用户场景出发的全链路图，描述 `com.zhiguang.auth` 模块的：
**发码与限流 → 注册 / 登录（含登录限流） → 双令牌签发 → 无状态鉴权 → 刷新轮换 / 登出 / 改密撤销**。

## 文件

| 文件 | 内容 |
|---|---|
| `index.html` | 总入口：四张图 + 链路说明 + 设计点与数据 + 已知缺口（浏览器直接打开） |
| `01-overview.svg` | 全链路总览：用户场景、AuthController / SecurityFilterChain、AuthService、四个内部组件（VerificationService / LoginAttemptStore / RedisRefreshTokenStore / JwtService）、Redis / MySQL / RSA 密钥 |
| `02-send-code.svg` | 发码六步：格式校验、账号存在性、日限只读预检、`SET NX EX` 冷却闸门、扣额度并存码投递、返回；右侧设计点与 C1 / C2 实测 |
| `03-register-login.svg` | 注册四步（唯一键兜底）、登录三步（密码先占坑再 BCrypt）、`issueTokenPair` 的 claims / 签名 / 白名单，以及验证码 `verify` 的判定 |
| `04-token-lifecycle.svg` | 业务请求验签链、refresh 轮换、logout 撤销单个 refresh、重置密码 `revokeAll` |

图里的类名、方法名、Redis key 与当前工作区代码一致
（含 `LoginAttemptStore`、`VerificationCheckResult`、发码新顺序三处改动）。
实测数值来自 2026-12-22 版 [`docs/test-results/auth-test-report.md`](../test-results/auth-test-report.md)：
A 密码登录限流（A1 / A2）、B 注册并发兜底（B1）、C 发码顺序（C1 / C2），共 5 个用例，Service 层直调。

## 用法

- 浏览：直接用浏览器打开 `index.html`。
- 插入文档：SVG 是独立文件，可直接放进 Markdown：

```md
![认证模块全链路总览](./docs/auth-architecture/01-overview.svg)
```

- 主题：每张 SVG 自带浅色样式，并在 `prefers-color-scheme: dark` 下切换深色配色。
