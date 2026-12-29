# 2026-12-29 /huoke/embed 真实 iframe 浏览器测试

新增测试专用文件，未修改生产前端或 Java：

- `tests/check-huoke-iframe.cjs` — 自包含 runner：选择空闲端口、启动 Vite、提供测试宿主页、拦截所有 API 调用、驱动真实 Chrome、清理 Vite。
- `tests/huoke-iframe-host.html` — 仅测试用宿主页，创建同源 iframe `/huoke/embed` 并在 `sessionStorage` 设置本次运行生成的合成 `poolguard-token`。不进入 Vite 生产构建。

## 运行

- Chrome 159.0.8154.113（headless），`C:\Program Files\Google\Chrome\Application\chrome.exe`；Vite `http://127.0.0.1:5173`，`HUOKE_UI_BASE=/huoke/`；Node Playwright 包由环境 `NODE_PATH` 提供，未新增项目依赖。
- 结果：**56 checks passed, 0 failed**；无未预期 route、无外部页面请求、无未捕获页面错误；Vite 已停止且 5173 释放。

## 覆盖

- 真实嵌套 iframe：同源宿主页内加载，子 frame 自证 parent/top 为 iframe；frame URL 精确为 `/huoke/embed`，无查询串、无 `?auth=local`。
- Tower token 模式：宿主与 iframe 都看到合成 token；iframe 不显示本地登录界面，也不调用 `/auth/mode`；18 次 fixture API 请求全部带精确 `Authorization: Bearer <synthetic token>`，0 次 auth 失败/本地 auth 调用。
- 深链：直接 frame 导航 `/huoke/embed` 后重新渲染并刷新 `/overview`；宿主页保持加载。
- 交互：采集读取 pause/resume 两次 POST；QQ 选择冲突 fixture 从 version 3 推进到 4，草稿保留，用户重试提交 version 4 后成功更新到 5；共 2 次选择保存 POST、2 次开关 POST。
- 宽度：1440 和 390 像素下宿主与 iframe 均无横向溢出，iframe 宽度匹配视口。

## 未验证

- 真实 Java Tower SSO、真实 Tower token 下发、生产 `frame-ancestors`/CSP、Java 根页 demo iframe 差异均未测试；宿主页由 Playwright 提供。
- 所有 API 为 fixtures；409 是合成 version 冲突，不是真实并发写；没有真实后端数据、PostgreSQL、collector、通知或账号。
- Vite 开发服务器，不是生产构建/Java 静态资源/反向代理路径；仅 Chrome headless 1440/390。