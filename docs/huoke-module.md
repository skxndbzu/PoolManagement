# 青鸟获客模块

青鸟塔台仓库是获客代码的维护入口。Java 塔台保留原有号池功能；获客源码和测试位于 `modules/huoke/`，运行在独立 Python 进程，不与塔台共用数据库。导入来源为 `skxndbzu/huoke` 的 `c9d16e445dc3a9117f5b64850ccee3528645496a`，导入前与旧 staging 的后端和前端及测试源码对照。

## 本地验收

此 Compose **仅用于隔离预览**。塔台用 demo 数据，获客用独立的新 PostgreSQL 和 Redis 卷，网关只绑定 `127.0.0.1`。需要 Docker Compose v2 和 OpenSSL。在仓库根目录执行：

```bash
export TOWER_DEMO_PASSWORD=$(openssl rand -hex 24)
export HUOKE_DB_PASSWORD=$(openssl rand -hex 24)
export HUOKE_GATEWAY_SECRET=$(openssl rand -hex 32)
docker compose -f compose.huoke.yml up --build -d --wait
bash tests/test-huoke-module.sh
```

访问 `http://127.0.0.1:19090/`，塔台账号 `admin`，密码是本次生成的 `TOWER_DEMO_PASSWORD`。从侧栏选择「获客工作台」可在塔台内容区打开，不离开塔台。仅 `/huoke/embed` 允许同源嵌入，独立入口 `/huoke/` 保持禁止嵌入。工作台复用当前标签页的塔台登录；网关对每个获客 API 请求向塔台 `/api/auth/session` 校验，只传已验证的身份给获客后端，不转发塔台管理员凭据，塔台登出后旧会话立即失效。塔台模式不接受独立工作台令牌、旧 Cookie 或账号密码接口。默认塔台管理员只获得获客运维权限；`HUOKE_TOWER_REVIEWER_USERNAME` 可显式指定获客所有者对应的单个塔台账号。单独启动 Java 不包含获客代理，完整预览用上述 Compose。

## 工作台界面

获客工作台与「检测策略」「检测记录」同级，沿用塔台的浅灰底、白色卡片和紫色交互色，不在嵌入页重复绘制侧栏。新版保留业务规则；工作台登录由塔台接管，审核仍需独立授权。

- **今日待办**：四张可点击的统计卡片直达待核实、待联系、待回复和到期跟进队列；窄屏两列显示，其他队列和概况默认折叠。
- **线索库**：按需求、待办和来源查找，再打开档案；市场阈值和其他高级条件在「更多筛选」。
- **消息审核**：查看草稿、核对联系依据、逐条确认；全局发送队列控制只在本页显示。
- **采集渠道**：公开来源、社交与导入、运行记录、审计事件分别查看。渠道出现在这里，不代表采集已启用。
- **工作台设置**：账号与权限、分析模型、成本与限额、效果统计。「账号与权限」显示当前获客权限；登录和退出都由塔台管理。

安装 Playwright 和 Chromium 后，可运行 `python tests/check-huoke-ui.py http://127.0.0.1:19090/huoke/embed` 验证桌面和窄屏的页面分区与交互。测试会拦截模块 API 并使用夹具，不登录或写入后端；Chromium 路径可通过 `CHROME` 指定。

默认不启动获客 worker 或 beat，并强制关闭真实发送及定时来源采集。只有在隔离试验中才选择 `--profile huoke-jobs` 验证后台。该项目内所有容器共享一个发布入口，但不共用业务表或会话。停止预览使用 `docker compose -f compose.huoke.yml down`，不带 `--volumes` 可保留预览数据。

## 上线前的检查

1. 先把 8090 线上运行的塔台完整源码同步到可维护的 Git 基线，再将入口和代理接入该版本。公开 `main` 不能直接替换线上服务。
2. 独立备份并在隔离环境还原获客 PostgreSQL、私密配置和相关卷；核对线索、审核、队列、暂停状态及数据行数。不把生产资料复制到 GitHub。给获客子路径保留正确的公开 Host 和 HTTPS scheme；确认塔台已提供受保护的 `/api/auth/session`，使用可信网关校验会话、清理客户端身份头、在隔离网络上向获客传递身份并使用独立网关密钥，并实测统一登录、登出、旧凭据拒绝、权限与回滚；同域下两应用都属于可信前端。
3. 先用既有塔台功能和备份恢复数据进行演练，再单独切换入口。保留真实发送关闭，不同时运行两套 worker/beat；如仍需外部只读采集器，先设计独立、最小权限的机器身份；旧令牌采集器不能直接连接塔台鉴权模式，不能给它塔台管理员的浏览器会话。旧 `huoke` 仓库、服务器和数据保留作回退，不因源码导入而删除或关闭。

`modules/huoke/docs/deployment.md` 记录的是旧独立部署，不是本集成的上线命令。

当前线上塔台仍运行包含资金功能的既有 JAR；`deploy/render-live-huoke-navigation.py` 根据该版本的未修改 `app.js` 和上一版 Nginx 配置生成侧栏升级配置，不替换 JAR。更新旧 JAR 后应重新验证匹配点及嵌入 CSP，不应盲用此过渡脚本。
