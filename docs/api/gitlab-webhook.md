# GitLab Webhook API

## 1. 入口

`POST /api/webhooks/gitlab`

请求头 `X-Gitlab-Token` 必须匹配仓库密钥。请求体中的 `project.web_url` 和 `project.id` 用于定位实例与仓库。新仓库使用服务端生成的独立密钥，已有仓库继续使用原密钥。同仓多项目共用一个回调，必须带有 `project.web_url`。先只读验密，再在仓库锁内按当前密钥和项目配置复核。无效密钥不会创建仓库行或等待排他锁。旧仓库兼容规则见[升级说明](../shared-repository.md)。

## 2. 支持的事件

- `Merge Request Hook`
- `Push Hook`

## 3. 当前处理逻辑

### 3.1 Merge Request Hook

- 同一项目持续启用审查且目标分支未改变时，一个 MR 生命周期对应一条 event 和最多一条 `MR_REVIEW` task
- 按目标分支匹配审查配置。新 head 复用并重置同一 task。同 head 通常只更新生命周期和展示信息。分支转回或项目重新启用后，有效的同 head 投递可恢复当前事件上已取消的任务，封存的事件不会恢复。
- 拉取 Merge Request changes 后，先校验目标分支和 head。GitLab 的 `sha` 和 `diff_refs.head_sha` 至少要有一项，所有提供的值均须匹配 Webhook。无法确认时取消本次执行，不生成结果，也不作为跳过 Push 的依据。
- 根据项目配置决定是否回写 MR Note
- 根据项目配置决定是否发送企业微信通知

### 3.2 Push Hook

- 一次 push webhook 固定对应一条 event 和最多一条 `PUSH_REVIEW` task
- 使用 GitLab Compare `before..after&straight=true` 审查本次 push 的净变化，不按 commits 拆 task
- MR 审查成功且合并 SHA 证据匹配时，目标分支 push 整体忽略；无法确认或 MR 未成功时回退审查完整 range
- 多个内部 semantic batch 只持久化一份结果
- 有问题时只向 `after` SHA 回写一条汇总 Note，正文包含 push range 与问题位置；无问题不回写 Note
- 根据项目配置决定是否发送企业微信通知

## 4. 项目维度命中规则

- 验证仓库与密钥，再按 Push 推送分支或 MR 目标分支匹配。大小写敏感，排除优先，不使用来源分支。
- 零命中不创建事件或任务。多命中记录错误并拒绝请求。停用或关闭自动审查的项目保留占用，不创建审查任务。重复投递会更新已忽略的 MR 事件。如果停用期间 head 发生变化，原审查保留在原提交上，新提交单独记为忽略。
- 以同仓库、同 MR 的 `code_review_event` 记录判断顺序。相同 `updated_at` 仅允许同项目、同目标分支、同 head SHA 的当前事件更新生命周期。已合并的 MR 不能回退，已关闭的 MR 在相同时间戳下不能重新打开。首次收到的目标分支未纳管且没有历史记录时，不保存这次投递的时间，之后收到的首条纳管事件即使更早也会受理。
- Push 去重包含内部项目 ID、仓库、分支、前后 SHA。MR 去重包含内部项目 ID、仓库与 MR ID。旧键只在原项目内兼容。
- MR 改目标时旧任务失效，历史结果保留，新目标独立审查。请保留 `object_attributes.updated_at` 用于识别过期投递。切到未纳管分支也会封存旧事件，取消排队、执行中及等待自动重试的任务。回投必须严格晚于切换时间，无法确定顺序时按[升级说明](../shared-repository.md)保守处理。
- 合并提交 Note 在去重事务提交后发送，失败不回滚，重复投递不会再次发送。审查完成前会核对分支归属和执行令牌，已经失效的结果不会写成成功。
- 回写和通知分别复核项目、分支归属及各自的开关和凭据。单纯刷新项目不会拦截发送。企微消息显示 MR 的目标分支或 Push 的完整分支名。

## 5. 返回语义

受理或忽略返回 HTTP 200。仓库未纳管、密钥错误、来源不可信、匹配冲突或事件无效返回 HTTP 400。
