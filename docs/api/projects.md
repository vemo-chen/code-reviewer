# 项目管理 API

## 1. 说明

项目管理接口用于维护项目维度配置。系统会根据项目的真实 GitLab URL 自动补全 `gitlab_project_id`，同一 GitLab 实例和仓库 ID 可绑定多个项目，其有效分支范围必须互斥。详见[迁移与配置](../shared-repository.md)。

基础路径：

- `POST /api/projects`
- `PUT /api/projects/{id}`
- `GET /api/projects/{id}`
- `GET /api/projects`
- `DELETE /api/projects/{id}`
- `POST /api/projects/{id}/refresh`

## 2. 请求字段

- `projectName`：系统内自定义项目名称，必填
- `sourcePlatform`：来源平台，当前默认 `gitlab`，可不传
- `gitlabProjectUrl`：真实 GitLab 项目 URL，必填
- `gitlabWebhookToken` 沿用原字段名，填写 GitLab Personal Access Token。创建时必填，编辑留空保留原值，更改 URL 时必须重新填写。
- 客户端不传 `repositoryWebhookSecret`。同仓新增项目复用原有回调和密钥，无需管理 Webhook 的权限。若已有仓库无法确定原密钥，返回 `GITLAB_WEBHOOK_KEY_MISSING`，请联系管理员核查。
- 仅首次接入新仓库时自动配置 Webhook 并生成独立密钥，保存可能返回 `GITLAB_WEBHOOK_FORBIDDEN`（回调权限不足）、`GITLAB_WEBHOOK_URL_INVALID`（平台回调地址未配置或无效）、`GITLAB_WEBHOOK_CONFLICT`（重复回调）、`GITLAB_WEBHOOK_FAILED`（远端配置失败）或 `GITLAB_WEBHOOK_UNCONFIRMED`（未收到有效确认，请重试保存）。测试连接和刷新分支不改动 GitLab。
- `reviewBranches`、`excludedReviewBranches` 为精确分支列表。编辑省略时保留，空字符串清空。包含为空即全部，排除优先。冲突返回 HTTP 400 和 `PROJECT_BRANCH_CONFLICT`，`message` 按项目分行，可直接作为纯文本显示。
- 项目配置中的分支列表字符串以中英文逗号、分号或空白分隔。单个分支名无法包含这些字符或通配符，页面会禁选此类远端分支并拦截手动输入。手动批次的 `reviewBranches` 省略、传 `null` 或 `[]` 时使用项目允许的全部分支。非空数组中任一项为 `null`、空字符串、含空白或分隔符、含通配符或超出范围时，整批返回 `CUSTOM_REVIEW_BRANCH_SCOPE_INVALID`。
- `ownerUserId` 与 `memberUserIds` 指定负责人和成员，非管理员创建时默认为本人负责。
- `aiReviewEnabled` 默认为 `true`，省略或开启自动审查时必须指定 `llmModelId`，否则返回 `PROJECT_LLM_MODEL_REQUIRED`。
- `gitlabNoteEnabled`：是否回写 GitLab Note
- `wecomNotifyEnabled`：是否开启企业微信通知
- `wecomWebhookUrl`：项目级企业微信 webhook，可选
- `promptContent`：项目级 Prompt 补充内容，可选
- `active`：项目是否启用

## 3. 返回字段

- `id`
- `projectKey`
- `projectName`
- `sourcePlatform`
- `gitlabProjectId`
- `gitlabProjectUrl`
- `aiReviewEnabled`
- `gitlabNoteEnabled`
- `wecomNotifyEnabled`
- `apiTokenConfigured`、`wecomWebhookConfigured` 只表示是否已配置。API 凭据、仓库密钥和企微 URL 均不返回。
- `reviewBranches`、`excludedReviewBranches`
- `promptContent`
- `active`
- `createdAt`
- `updatedAt`

## 4. promptContent 使用建议

`promptContent` 用于补充项目专属规则，不建议重复公共规则。推荐只写：

- 项目硬性规范
- 项目特有架构约束
- 需要重点关注的模块与风险点
- 明确的忽略项

运行时 Prompt 顺序：

1. 系统指令
2. 公共 `review-rules.md`
3. 项目级 `promptContent`
4. 本次代码变更上下文
5. 输出 JSON 约束

深度审查开启时，系统按方法、函数等最小语义单元扩展代码上下文。单次模型输出预算由项目绑定模型的 `maxTokens` 决定；超出预算时按原顺序拆成多个内部 batch，任何 unit 都不会因达到预算而被丢弃。所有 batch 最终聚合为一条 task 和一份用户可见结果；模型以 `finish_reason=length` 截断时在 task 内二分 batch，单 unit 使用一次 COMPACT 兜底。

## 5. 创建项目示例

`POST /api/projects`

```json
{
  "projectName": "MAS Core",
  "gitlabWebhookToken": "<project-api-token>",
  "reviewBranches": "main,release",
  "llmModelId": 3,
  "gitlabProjectUrl": "http://gitlab.example.com/group/mas-core",
  "aiReviewEnabled": true,
  "gitlabNoteEnabled": true,
  "wecomNotifyEnabled": true,
  "wecomWebhookUrl": "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=project-key",
  "promptContent": "# 项目硬性规范\n- Bean 注入必须使用 @Resource\n- 不允许使用 @Data\n- Service 之间不允许互相注入\n- 业务方法中不允许出现魔法值，必须使用枚举表达业务语义",
  "active": true
}
```

响应示例：

```json
{
  "success": true,
  "code": "OK",
  "message": "success",
  "data": {
    "id": 1,
    "projectKey": "project:f1f689c442df4364bb88f7919b1493b0",
    "projectName": "MAS Core",
    "sourcePlatform": "gitlab",
    "gitlabProjectId": 1001,
    "gitlabProjectUrl": "http://gitlab.example.com/group/mas-core",
    "aiReviewEnabled": true,
    "gitlabNoteEnabled": true,
    "wecomNotifyEnabled": true,
    "apiTokenConfigured": true,
    "wecomWebhookConfigured": true,
    "reviewBranches": "main,release",
    "promptContent": "# 项目硬性规范...",
    "active": true,
    "createdAt": "2026-04-08T04:00:00.000+00:00",
    "updatedAt": "2026-04-08T04:00:00.000+00:00"
  }
}
```

说明：创建时会自动调用 GitLab API，根据 `gitlabProjectUrl` 补全 `gitlabProjectId`。

## 6. 更新项目示例

`PUT /api/projects/{id}`

```json
{
  "projectName": "MAS Core Updated",
  "ownerUserId": 2,
  "gitlabWebhookToken": "<project-api-token>",
  "gitlabProjectUrl": "http://gitlab.example.com/group/mas-core-updated",
  "aiReviewEnabled": false,
  "gitlabNoteEnabled": false,
  "wecomNotifyEnabled": false,
  "promptContent": "请重点关注 DTO 边界和 Service 分层约束。",
  "active": true
}
```

仓库地址变化后会重新校验 GitLab ID 与实例。负责人可在换到首次接入的仓库时设置独立密钥，不能修改已有仓库密钥。最后一个项目换出或被删除后，原仓库下次接入需要重新配置密钥。

## 7. 查询接口

### 7.1 查询项目详情

`GET /api/projects/{id}`

### 7.2 查询项目列表

`GET /api/projects`

当前按 `id desc` 返回。

## 8. 删除与刷新

### 8.1 删除项目

`DELETE /api/projects/{id}`

响应：

```json
{
  "success": true,
  "code": "OK",
  "message": "success",
  "data": "deleted"
}
```

### 8.2 刷新 GitLab 项目信息

`POST /api/projects/{id}/refresh`

刷新会复核仓库身份与分支冲突。若 URL 已指向其他仓库，刷新拒绝改绑。存在审查事件、任务、批次或日报时，禁止换仓和删除。仍维护模型时须先移交模型。缺少 GitLab ID 的旧项目刷新返回 `PROJECT_GITLAB_ID_REQUIRED`。刷新、编辑或手动批次查询 GitLab 期间项目配置变化会返回 `PROJECT_CHANGED`，请重新读取后再提交。

`POST /api/projects/gitlab/test` 和 `POST /api/projects/gitlab/branches` 在编辑时可传 `projectId` 与原始 `gitlabProjectUrl`，仅管理员或负责人可以复用已保存的凭据。地址变更后须显式提供新凭据。
