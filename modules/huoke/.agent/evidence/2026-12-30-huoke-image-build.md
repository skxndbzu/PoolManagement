# 2026-12-30 huoke Web 镜像构建与容器烟测

## 快照与构建

- HEAD `fd8e134`（代码提交 `152897c`），工作树干净。
- 构建源：`git archive HEAD modules/huoke`，149 个条目，快照 SHA-256 `eb1b87ae…`。
- 构建：`docker build --pull=false --build-arg HUOKE_UI_BASE=/huoke/ -f modules/huoke/Dockerfile`，Node 22 构建前端、Python 3.12 安装 `requirements.lock`。
- 结果：成功。临时镜像 `huoke-qa-web:20261230-011140`，镜像 ID / RepoDigest `sha256:32104ac2e849693781b8bc0759ead0a21f6dc85e16d6cea517e81cb37412ba3f`，约 317 MiB；`huoke` 用户、`/app`、端口 8000。
- 构建过程未使用真实密钥、生产 DB 或生产数据；临时镜像没有推送或部署。

## 容器烟测

临时容器仅使用 `--network none`、无端口映射和 dummy/local 环境，默认 `uvicorn app.main:app`：

- 进程以 `uid=10001(huoke)` 启动；应用导入成功；日志出现 `Application startup complete`。
- `GET /api/auth/mode` → **200** `{"tower":false}`，`Cache-Control: no-store`。
- `GET /healthz` → **200** `{"status":"ok","environment":"staging","real_send_enabled":false}`。
- `GET /` → **200**，HTML 引用 `/huoke/assets/index-FG4FPjg-.js` 与 `/huoke/assets/index-GHLtmlVb.css`；两者直接请求返回 200，Content-Type 正确。
- 直接请求容器 `/huoke/` 与 `/huoke/assets/...` 为 404；这是设计：容器内 SPA 挂在 `/`，`/huoke/` 前缀由网关剥离。`deploy/huoke.Caddyfile` 使用 `handle_path /huoke/*`。
- 额外只读核对生产 Nginx：已有 `location ^~ /huoke/` 与精确 `/huoke/embed` 指向 `http://127.0.0.1:18091/`（剥离 `/huoke` 前缀）；公开 `https://tower.bluebirdapi.com/huoke/`、`/huoke/embed` 返回 200。该只读检查没有读取或输出 secret，也没有修改生产。

## 清理

临时构建上下文、镜像、烟测容器、为构建拉取的 `node:22-bookworm-slim` 和 `python:3.12-slim` 均已删除；未留下 QA 容器/镜像/目录。Docker BuildKit 的宿主缓存层保留，不是镜像/容器/卷。

**结论：该提交可以构建出独立 huoke Web 镜像，且默认启动与静态资源可用；生产部署、真实 SSO iframe 和 24 小时观察仍未执行。**