# 2026-12-28 生产塔台 SSO 兼容与独立设备入口模板

## 线上只读核对（未修改生产）

- `GET https://tower.bluebirdapi.com/huoke/api/auth/mode` 返回 `{"tower":true}`；`/huoke/healthz` 返回 200。
- 线上 `tower-huoke-web-1` 已运行一套未进入当前工作分支的塔台 SSO 补丁：配置含 `TOWER_AUTH_MODE`、`TOWER_GATEWAY_SECRET`、`TOWER_REVIEWER_USERNAME`，`X-Tower-Identity` 与 `X-Huoke-Gateway` 校验后映射 reviewer/operator。
- 核对时线上环境未配置 `COLLECTOR_DEVICE_ID`/`COLLECTOR_TOKEN`；镜像仍为 `retired-gateways`，没有 `app.group_ingest`。
- 线上 Nginx 对 `/huoke/api/` 使用 `auth_request` 到塔台会话接口，再注入网关身份头；`/huoke/api/auth/mode` 无需登录，其他 `/huoke/api/auth/` 返回 404。当前没有 `/huoke/api/groups/ingest` 的独立设备路由。
- 只读检查确认：网关密钥长度达到要求、所有者身份已配置并与网关使用的身份一致。密钥值未写入任何仓库文件、证据或脚本。
- 本轮没有修改生产配置、容器或数据。

## 实现

- `backend/app/config.py` 新增 `tower_auth_mode`、`tower_gateway_secret`（`SecretStr`）、`tower_reviewer_username`。
- `backend/app/main.py`：
  - 启动时在塔台模式下校验网关密钥长度和所有者身份；非塔台模式继续校验不同 ops/reviewer token；若配置设备令牌则要求与人工/网关密钥不同。
  - 塔台模式下人用 API 只接受网关身份头和网关证明，拒绝本地 Bearer、Cookie 会话；网关证明错误或缺失返回 401；指定所有者映射 reviewer，其余塔台身份映射 operator。
  - `/api/auth/mode` 按模式返回 tower；塔台模式下其余 `/api/auth/*` 返回 404。保留退役网关路径 404 与安全响应头。
  - 设备入口路由仍独立使用设备 Bearer，不参与人用 tower 身份校验。
- `deploy/nginx-huoke-tower.conf.template`：
  - 版本化塔台 SSO 路由和 `POST /huoke/api/groups/ingest` 精确设备入口。
  - 设备入口不经过 `auth_request`，关闭原始请求头转发，仅携带设备 Authorization、Content-Type 与 Content-Length；清除 Cookie、代理凭据和塔台身份头。
  - 设备路径 4 MiB、限速、连接/读取超时，非 POST 返回 405。
  - 人用 `/huoke/api/` 保留 Tower `auth_request` 与网关证明头，`Authorization` 不转发到后端；`/huoke/api/auth/mode` 免登录，其余 auth 端点 404。
  - 网关身份常量与网关密钥分离；密钥使用 `@HUOKE_GATEWAY_SECRET@` 占位符，部署时渲染，不能提交实际值。
- `.env.example` 和模块文档补充了 SSO 与设备凭据变量名，不含真实值。

## 验证

- `tests/test_tower_auth.py`：4 项通过。
  - tower 模式无证明/错证明/伪造头/本地 token 拒绝；
  - 网关证明下 reviewer/operator 角色映射与 reviewer 权限边界；
  - tower 模式禁止本地登录/状态端点；
  - tower 模式下设备入口仍接受独立设备 Bearer，设备令牌和人用 token 都不能访问人用 API；
  - 启动时网关密钥/所有者身份缺失拒绝；
  - Nginx 模板静态断言：精确设备路由、无 auth_request、清头、4 MiB、限流、超时、人用路由仍走 SSO、无明文 64 位十六进制密钥。
- 完整后端 pytest：**219 项通过，1 项跳过**（需要 PostgreSQL 行锁）。

## 未完成 / 风险

- 代码和 Nginx 模板尚未部署到生产；生产仍需备份、向后兼容迁移、暗部署、真实 SSO 登录/退出/角色验证和回滚演练。
- Nginx 模板没有在真实 Nginx 上做语法或端到端转发测试；现有线上 Nginx 配置不在仓库里。
- 模板中的网关密钥占位符必须在受控部署时渲染；当前生产密钥值没有被写入仓库。
- 网关模板已为设备路由配置限流；后续轮次已为采集器补上 429 Retry-After 退避与“退避时继续采样”模拟测试（见 `2026-12-28-collector-rate-limit.md`），尚未与真实 Nginx 联调。
- 真实塔台会话（含浏览器登录/iframe/断线）和设备心跳尚未在线上验证；生产也还没有设备令牌。
- 生产旧 SSO 补丁现在被分支代码覆盖为版本化实现，但线上仍在运行旧镜像。
