# 影子审查接口

平台提供 `/api/shadow` 下的接口。沿用登录态和 `ApiResponse.data`。只读权限由服务端逐次校验。所有者范围为当前启用且有效的项目、本轮及现任 Owner，普通成员不能查看。同一 Owner 管理多个项目时，省略项目 ID 会汇总其全部可见项目。管理员可查看仍存在的项目的历轮数据。

| 方法与路径 | 授权 | 用途 |
| --- | --- | --- |
| GET /access | 已登录 | 返回 visible、admin、projects，每项含 projectId、projectName、roundNo |
| GET /projects | 管理员 | 项目与启停配置，含 active、ownerName、enabled、sampleRate、enabledAt |
| PUT /projects/{projectId} | 管理员 | 启停或修改抽样比例，成功时 data 为空 |
| GET /comparisons | 管理员、相应 Owner | 分页返回 total、pageNo、pageSize、records，按影子记录 ID 倒序 |
| GET /comparisons/{id} | 管理员、相应 Owner | 影子记录 ID 对应的 V1 与 V2 快照和逐项差异 |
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

列表中的 id 是影子任务 ID。originalTaskId 和 originalResultId 关联正式侧。详情的 original、shadow 为两侧摘要，issues 中的 kind 为 COMMON、ORIGINAL_ONLY 或 SHADOW_ONLY，pendingIssues 包含 V2 待确认项。跳过、失败和取消的记录都不代表 V2 检出零个问题。

统计的 pending 是排队任务数，pendingCount 是 V2 待确认问题数。commonCount、originalOnlyCount、shadowOnlyCount 按文件路径、正行号、类别、压缩空白后的描述做一一匹配。original 和 shadow 下的 issueCount、totalTokens、avgScore、avgTokens、avgLatencyMs 使用成功配对，两侧任一缺失的测量不计入该项。问题差异只能用于筛选人工复查样本。

完整类型见 [web-ui/src/api/shadow.ts](../../web-ui/src/api/shadow.ts)。部署开关和回滚见[操作说明](../ops/shadow-review.md)。
