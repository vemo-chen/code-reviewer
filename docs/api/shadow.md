# 影子审查接口

平台提供 `/api/shadow` 下的接口。沿用登录态和 `ApiResponse.data`。只读权限由服务端逐次校验。所有者范围为当前启用且有效的项目、本轮及现任 Owner，普通成员不能查看。同一 Owner 管理多个项目时，省略项目 ID 会汇总其全部可见项目。管理员可查看仍存在的项目的历轮数据。

| 方法与路径 | 授权 | 用途 |
| --- | --- | --- |
| GET /access | 已登录 | 返回 visible、admin、projects，每项含 projectId、projectName、roundNo |
| GET /projects | 管理员 | 项目与启停配置，含 active、ownerName、enabled、sampleRate、enabledAt |
| PUT /projects/{projectId} | 管理员 | 启停或修改抽样比例，成功时 data 为空 |
| GET /comparisons | 管理员、相应 Owner | 分页返回 total、pageNo、pageSize、records，按影子记录 ID 倒序 |
| GET /comparisons/{id}?view=reports | 管理员、相应 Owner | 两份独立的完整报告，供对比页使用 |
| GET /comparisons/{id} | 管理员、相应 Owner | 保留旧版快照摘要和逐项差异，兼容现有调用方 |
| GET /stats | 管理员、相应 Owner | 返回总计、状态分布及 projects 按项目分组的成对分析 |

总开关关闭时仅保留权限探测，返回 `visible=false`、`admin=false` 和空项目数组，不依赖影子表。无权查看的详情及不存在的 ID 均返回 403。列表和汇总通过 SQL 限制数据范围，指定无权查看的项目会被拒绝。接口响应设置 `Cache-Control: no-store`。

## 配置

```json
{
  "enabled": true,
  "sampleRate": 10
}
```

两字段都必填。enabled 是布尔值，sampleRate 是 1 到 100 的整数百分比。首次启用从当前正式结果 ID 高水位开始。重复启用不会重复建轮，调整比例不追溯已扫描的样本。关闭时取消未完成的影子任务，下一次开启建立新轮次。访问权限、正式审查开关和项目成员关系独立管理。

## 查询与读数

列表和汇总都接受可选 `projectId`、`startDate`、`endDate`，日期格式为 yyyy-MM-dd，按影子任务入队日期，包含首尾两天。列表还接受下列参数。

| 参数 | 规则 |
| --- | --- |
| pageNo、pageSize | 默认 1、10，页码从 1 开始，每页最多 50 条 |
| status | PENDING、RUNNING、SUCCESS、FAILED、SKIPPED、CANCELED |
| keyword | 最长 128 字符，按标题、操作人、分支、head SHA 或目标 ID 搜索 |

列表中的 `id` 是影子任务 ID。`originalTaskId` 和 `originalResultId` 关联正式侧。

### 报告详情

对比页使用 `GET /api/shadow/comparisons/{id}?view=reports`。顶层 `status` 表示影子任务状态。`original` 为本次抽样时的正式 V1 报告，`shadow` 为对应的影子 V2 报告。两份报告采用[同一字段定义](../../web-ui/src/api/reviewReport.ts)。

- 报告包含 `status`、`riskLevel`、`summary`、`briefSummary`、`suggestedScore`、`deductionScore`、`finalScore`、`scoreReason`、`advice` 和 `comments`。
- `comments` 按各自的快照顺序返回。字段包括 `filePath`、`lineNo`、`severity`、`category`、`message`、`currentCode`、`suggestion` 和 `suggestedCode`。可选字段包括代码范围、证据类型和置信度。当前代码只取已核实的新版本源码。缺少代码的历史记录不会触发模型调用。
- V2 列表只展示确认的问题。保留同一位置的多条评论，移除引擎生成的待确认统计段落，保留业务正文。该视图不返回问题匹配分组。
- 成功且没有问题时返回 `comments: []`。影子审查尚未成功时 `shadow` 为空。某一侧的快照不可用时该侧为空，另一侧可正常读取。未知的 `view` 返回 400。

### 兼容与统计

省略 `view` 时保留旧详情结构。`original` 和 `shadow` 为摘要，`issues` 中的 `kind` 为 COMMON、ORIGINAL_ONLY 或 SHADOW_ONLY，`pendingIssues` 包含 V2 待确认项。

统计的 `pending` 是排队任务数，`pendingCount` 是 V2 待确认问题数。为兼容原调用方，列表与统计保留旧匹配计数。页面只展示各自的问题数量、得分、Token 和耗时。`original` 和 `shadow` 下的 `issueCount`、`totalTokens`、`avgScore`、`avgTokens`、`avgLatencyMs` 使用成功配对，两侧任一缺失的测量不计入该项。

前端类型见 [web-ui/src/api/shadow.ts](../../web-ui/src/api/shadow.ts)。部署开关和回滚见[操作说明](../ops/shadow-review.md)。
