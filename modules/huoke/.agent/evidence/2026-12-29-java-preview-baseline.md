# 2026-12-29 Java 本地预览基线阻塞调查

## 结论

**干净分支的 Java 根页面无法由本分支安全修复。** 阻塞来自基线自身缺少已引用但从未入库的 `workspace.js`/`workspace.css`；此外本地预览还需要两个只与演示 iframe 有关的 `app.js` 差异。没有把另一个工作树里未审核的构建产物复制进本分支。

## 证据

- 当前干净工作树 HEAD `fba780d`（调查时）：
  - `app.js` 第 1 行 `import './workspace.js?v=1'`；
  - `index.html` 第 10 行引用 `workspace.css?v=1`；
  - `backend/src/main/resources/static/workspace.js` 与 `workspace.css` 不存在。
- 缺失文件在可达 git 历史中从未存在：`git log --all` 与对所有 ref 的对象路径扫描均找不到它们；它们也不在 `.gitignore` 中。
- 引入时间点：`db31a3d`（2026-12-25，`main` 的 tip、当前分支 merge-base）替换了旧 app shell；其父提交 `d4f5d93` 没有 Workspace 引用。之后的 feature 提交没有改根 `app.js`/`index.html`。
- 本机 `D:\Project\poolManagement` 工作树实际位于 `feature/huoke-readonly-ingest`（`af467b5`），工作树很脏：
  - 存在未跟踪的 `backend/src/main/resources/static/workspace.js` 和 `workspace.css`；
  - 存在未跟踪的 `frontend/` 源（Bun 构建，`package.json` 只构建 `workspace.js`，`README` 说明 CSS 单独维护）；
  - 其根 `app.js` 同时包含大量财务/质量/导航重构，以及演示 iframe 差异；
  - 该构建产物调用了本分支后端不提供的接口/桥接（例如 `manageChannel`、`/quality/publication`），不是可安全直接复制的对应版本。
- 本地预览还需要两处 `app.js` 差异（不是只补文件就够）：
  1. 删除/绕过 `active==='huoke' && state.mode==='DEMO'` 时返回“本地演示未连接独立获客服务”的占位分支；
  2. DEMO 下打开 `/huoke/embed?auth=local`（否则 `main.tsx` 把 iframe 当作 Tower 授权入口，而 `deploy/huoke-local.ps1 check` 等的是本地 owner 登录界面）。
- 因此 `deploy/huoke-local.ps1 check` 会在等待 `#login-user` 时超时；这并不表示 `deploy/huoke-local.ps1` 的脚本逻辑本身有问题。

## 处理建议

1. 由基线/前端负责人先在 `main` 提交完整、可复现的 Workspace 前端基线（源、构建、两个资源及必要的 demo iframe 差异），并验证干净 checkout 与 jar 包含资源。
2. 本分支再 rebase/merge 该基线后重跑 `deploy/huoke-local.ps1 check` 和真实浏览器验证。
3. 在基线未提供前，不把 `D:\Project\poolManagement` 的未跟踪构建产物、财务/质量/导航改动或 `frontend/` 重构混入本分支；也不以本地诊断覆盖物作为验收证据。

## 其它

- 干净分支已有 `/huoke/embed` iframe，但演示模式占位与缺少 `?auth=local` 仍需按上面处理。
- 该阻塞与三 agent 安全审查、Nginx 隔离烟测和本次代码修复无关；生产 Java 代码仍保持未改动。
