# 2026-12-29 Nginx 设备入口/SSO 路由隔离烟测

## 范围

- 使用与生产相同的 `nginx:1.22.1` 临时容器和临时 Docker 网络，在隔离环境加载由 `deploy/nginx-huoke-tower.conf.template` 渲染的配置；上游为临时 Python mock，网关 secret 为测试值。没有访问或修改生产 Nginx、生产后端、生产数据库或真实用户数据。测试网络/容器和临时目录已清理。
- 该测试验证路由模板的鉴权/头清理、精确路径、方法和 4 MiB body 限制；**不是**真实 Java Tower SSO 登录/退出或生产路由验收。

## 实测结果

| 场景 | 期望 | 实测 |
| --- | --- | --- |
| `nginx -t` | 语法通过 | 语法通过，test successful |
| `GET /huoke/api/private` 无凭据 | 401 | 401 |
| `GET /huoke/api/private` 带 `Authorization: Bearer owner-test` + 伪造身份头/Cookie | 200，上游只见 Nginx 注入的 `X-Tower-Identity: tower-single-owner` 和网关 secret，不见原始 Cookie/Authorization/伪造头 | 200；JSON 头集合只有注入身份、网关 secret、Host/Connection |
| `POST /huoke/api/groups/ingest` 带 collector Bearer + Cookie + 伪造 X-Tower/X-Huoke-Gateway + Proxy-Authorization | 200，保留 Authorization/Content-Type/Content-Length；清除 Cookie、X-Tower-Identity、X-Huoke-Gateway、Proxy-Authorization | 200；上游仅见 Host、Content-Type、Content-Length、Authorization、Connection |
| `GET /huoke/api/groups/ingest` | 405 | 405 |
| `GET /_huoke_tower_session` 公开访问 | 404 | 404 |
| `GET /huoke/api/auth/login` | 404（关闭独立密码入口） | 404 |
| `GET /huoke/api/auth/mode` | 200（公开模式发现，不要求 SSO） | 200 |
| device POST 4,194,304 bytes | 200 | 200 |
| device POST 4,194,305 bytes | 413 | 413（`client intended to send too large body`） |

## 结论与未验证

- Nginx 模板语法、无 SSO 拒绝、human API 注入身份、设备入口头清理、设备仅 POST、旧密码入口关闭、内部 auth 子路径不可公开访问、4 MiB 限制均符合设计，并已用与生产同版本的 Nginx 验证。
- mock 上游的认证只检查测试 Bearer；真实 Java SSO/Tower 会话、真实登录/退出/角色边界、生产 Nginx 实际配置和证书/域名仍需要在获授权的生产暗部署阶段验证。
- 前端通过 Authorization Bearer 调用工作台；该 token 的现有 Java 登录存储方式属于已存在的 Java SSO 链路，本轮没有改动。生产 SSO 未据此视为验收。
