# 2026-12-29 读取缺口的选择 epoch 校验

## 实现

- 采集器 `Spool`：
  - `gaps` 表新增 `epoch` 列；旧本地库打开时用 `ALTER TABLE ... ADD COLUMN epoch TEXT NOT NULL DEFAULT ''` 兼容迁移。
  - `append` 在记录缺口时把该房间当时的选择 epoch 用当前用户 DPAPI 封装后写入；心跳前生成的旧缺口 epoch 为空。
  - `gaps`/`batch_gaps` 解密并返回 epoch；`_gap_payload` 上传 `epoch`；旧本地无 epoch 缺口返回 None。
- 服务端 `group_ingest`：
  - `Gap` 新增可选 `epoch` 字段。
  - 心跳时服务端按房间当前 `selection_epochs` 校验缺口；未选房间仍 409；旧/缺失 epoch 缺口不写入 `group_gaps`。
  - 响应新增 `gaps_rejected` 列表；`gaps_accepted + gaps_duplicates + len(gaps_rejected)` 必须等于本批缺口数。
  - 有接受或拒绝缺口时写入只含计数的 `collector_gap` 审计事件（不记录 epoch 或正文）。
- 采集器 `push_gaps`：
  - 校验 `gaps_rejected` 是字符串列表、属于本批缺口、且回执计数覆盖全部缺口；确认后连同被拒绝的本地缺口一起清理。未确认仍抛错保留本地行，不无界推进。
- 服务端没有把 epoch 存入 `group_gaps`；epoch 只用于当前授权校验，缺口内容保持原 idempotency 键。旧版本地缺口（无 epoch）不会被当作新消息或新授权放行。

## 测试

- 采集器全套：**66 passed**。
  - 新增：旧/无 epoch 缺口被服务端拒绝且本地清理；重选后旧 epoch 缺口仍被拒绝；原 gap 上传、丢失回执重试、DPAPI 迁移等回归通过。
- 后端：
  - `pytest tests/test_group_ingest.py -q`：**16 passed**。
  - 新增：重选后旧 epoch 缺口返回 `gaps_rejected`、缺失 epoch 被拒绝、当前 epoch 缺口入库；原消息 epoch/缺口幂等/形状校验通过。
  - 全量：**247 passed, 1 skipped**（SQLite）。
- 本轮未改变消息 epoch 的 `rejected` 行为，也未改变 409 在途路径。

## 限制

- 旧版采集器不会处理新增的 `gaps_rejected`，会反复报未确认；采集器和服务器必须一起升级（本分支按此交付，不直接兼容旧采集器）。
- 有限离线授权期、409 在途清理、真实撤销—重选—缺口上传、生产发布和真机流量仍未实现/验证。
- 无生产变更。