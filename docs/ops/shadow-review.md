# V2 影子审查上线与回滚

本方案适用于从当前 main 的 V1 正式审查上线。默认保持 V1，影子能力关闭。平台继续处理所有项目，不按项目切换正式引擎。V2 仅对管理员启用并命中抽样的正式成功结果再做一次审查。

## 1. 选择部署方式

推荐生产先用同一版后端镜像，单独启动一个影子进程。只有平台接入负载均衡，原有登录、Webhook、项目管理、正式任务、GitLab 评论、企微和日报都留在平台。

| 实例 | instance-role | shadow.enabled | shadow.worker-enabled | 处理范围 |
| --- | --- | --- | --- | --- |
| 原有部署或灰度前 | PLATFORM（默认） | false（默认） | false | 原平台和 V1，无需新表 |
| 分进程的平台 | PLATFORM | true | false | 原平台、V1 和影子页面接口 |
| 分进程的影子实例 | SHADOW | true | true | 只执行影子扫描和 V2 任务，无 HTTP 监听、正式轮询、日报或数据库初始化 |
| 可选的单进程 | PLATFORM | true | true | 平台、V1、影子接口和独立的 V2 线程池 |

角色键为 `code-reviewer.app.instance-role`。两个开关键均以 `code-reviewer.shadow.` 开头。SHADOW 缺少总开关、显式关闭影子 worker 或角色值非法时启动失败。SHADOW 强制关闭正式轮询，即使从平台继承了开启配置。单进程共享 CPU、堆内存和连接池，适合验证功能。平台继续保持单实例，当前登录会话保存在进程内，重启后需重新登录。

## 2. 数据库与最小授权

1. 确认目标库、备份恢复点、当前镜像和配置。以部署环境真实的 main 版本为准核对既有升级，尤其是项目归属、MR 版本、评论代码快照和模型表。检查数据库默认引擎为 InnoDB，字符集为 utf8mb4。仅在目标业务库执行，使用既有受控连接，不把口令写入命令或文件。
2. 先检查是否已存在 `review_shadow_project`、`review_shadow_task`，以及原项目、任务表是否带有旧路由试验列 `review_engine`。如果存在不同版本试验表或列，先比对实际结构及数据。本次脚本不会清理旧路由实验，也不会自动修正同名异构表。
3. 由 DBA 执行 [2026-12-30-shadow-review.sql](../../deploy/sql/2026-12-30-shadow-review.sql)。脚本只有两条 `CREATE TABLE IF NOT EXISTS`，没有修改旧表、触发器、外键或历史数据回填。不执行旧路由 SQL，不用 `schema.sql` 覆盖业务库。
4. 执行[上线检查 SQL](../../deploy/checks/2026-12-30-shadow-review-check.sql)，核对两张新表、唯一键、队列索引和引擎。两表初始应无数据。脚本为只读，可以在验收时复用。MySQL 的 DDL 会独立生效，若中途失败先校验已创建表，再修正原因重跑。
5. 平台保留原业务权限。分进程模式的平台需要影子配置表 SELECT、INSERT、UPDATE，以及影子任务表 SELECT、UPDATE。单进程平台还需要影子任务表 INSERT。独立 worker 用专用账号，按下表授权，无需 DDL、DELETE 或正式表写权限。

| 影子账号 | 所需权限 |
| --- | --- |
| project_profile、project_template、llm_model_config、llm_model_project_rel | SELECT |
| code_review_event、code_review_task、code_review_result、code_review_comment、code_review_comment_code_snapshot | SELECT |
| review_shadow_project | SELECT、UPDATE，仅需更新扫描游标和补扫时间 |
| review_shadow_task | SELECT、INSERT、UPDATE |

影子账号能读取项目和模型凭据。使用受控配置挂载，限制账号来源、日志和备份访问。两张新表包含审查结论、建议和代码片段，按源码敏感度保护，设置保留周期并监控增长。本版本不自动清理历史。正式表不增加项目或任务的版本字段。

## 3. 发布步骤

先部署关闭影子功能的新平台和配套前端，确认项目、登录、正式审查与通知正常。平台可在只有旧表的库启动。完成数据库升级后，将下列配置合并进现有环境配置，保留平台原有的正式 worker、模型、规则及 GitLab 配置。同名 YAML 节点只保留一份。

平台进程的示例配置如下。

```yaml
code-reviewer:
  app:
    instance-role: PLATFORM
  shadow:
    enabled: true
    worker-enabled: false
```

独立影子实例使用同一镜像和同一业务库，单独的数据库账号、连接池和日志目录。以下为影子实例配置片段。

```yaml
spring:
  sql:
    init:
      mode: never
  datasource:
    hikari:
      maximum-pool-size: 4
      minimum-idle: 1
code-reviewer:
  app:
    instance-role: SHADOW
    review-worker:
      enabled: false
  shadow:
    enabled: true
    worker-enabled: true
    worker-count: 1
    scan-interval-ms: 15000
```

使用 [独立 Compose 文件](../../deploy/docker-compose.shadow.yml) 时，设置以下变量。它沿用现有 Linux 主机网络，未暴露服务端口。启动前核对主机到目标数据库、GitLab 和模型服务的出站访问。给影子容器单独设置适合该环境的 CPU 与内存上限。

| 变量 | 值 |
| --- | --- |
| REVIEW_SHADOW_IMAGE | 与平台相同的固定版本或 digest |
| REVIEW_SHADOW_CONFIG | 影子实例专用 application-prod.yml 的绝对路径，含受控数据源配置 |
| REVIEW_RULES | 与平台同版本 review-rules.md 的绝对路径 |
| REVIEW_SHADOW_LOGS | 独立、可写的日志目录 |

在仓库根目录执行以下命令。平台用原有发布流程，不要为已有数据库重新启动示例 MySQL。

```sh
docker compose -p cr-shadow -f deploy/docker-compose.shadow.yml config --quiet
docker compose -p cr-shadow -f deploy/docker-compose.shadow.yml up -d
docker compose -p cr-shadow -f deploy/docker-compose.shadow.yml ps
```

检查影子日志有 `Shadow worker started`，没有 `Tomcat started`、`database review task polling workers started`。平台日志应显示原有正式 worker 启动。若暂时只部署一台，将平台的 `shadow.worker-enabled` 设为 true，保留 PLATFORM，不启动第二个进程。

## 4. 灰度配置、验证与指标

管理员在侧栏 **影子审查 → 灰度配置** 选择项目并设置 1–100 的整数百分比。建议先选一个低流量、允许模型访问相关源码的内部项目。初次启用表单默认为 100%，正式灰度建议先改为 5% 或 10%。受控验收可在测试项目使用 100%。个人权限以服务端实时读取的用户和项目归属为准。

| 身份 | 审查对比及效果分析 | 灰度配置 |
| --- | --- | --- |
| 有效系统管理员 | 所有仍存在的项目，含已关闭的历史轮次 | 可读写 |
| 已启用且有效的项目现任 Owner | 本项目当前开启轮次，含该轮转交前结果 | 不可见、不可写 |
| 普通成员、其他 Owner、旧 Owner | 无权访问该项目，包括按 ID 请求 | 无权访问 |

关闭后，Owner 后续请求立即失去权限。已打开的页面在下一次权限刷新或收到拒绝时清空数据，无法撤回已交付给浏览器的内容。页面不展示原始模型响应、请求体或认证信息。字段与权限见[影子审查接口](../api/shadow.md)。管理员对已停用项目可以关闭灰度，不能重新开启。物理删除项目后页面不再展示其快照。

- 按正式结果 ID 的高水位开始，本轮只处理启用后新增且可观察到的成功结果。项目 ID 与结果 ID 决定稳定抽样桶。调整比例不追补已扫描且未命中的历史结果。正式重审生成新结果 ID 时可再次入样。
- 扫描默认 15 秒一次。每项目每页最多 25 个结果，另有低频补扫处理事务乱序提交。正式结果在首次扫描前被替换可能无法留样。每个进程的并发数限制为 1–4，默认 1。建议先保持 1。
- 唯一键为灰度配置 ID、轮次、正式结果 ID。影子任务带执行令牌和 120 秒租约，每 30 秒续租。失败后等待 30 秒、120 秒，最多重试两次。租约过期可被接管，迟到的旧执行者不能覆盖新结果。进程崩溃或超时后重试可能重复调用模型，不能保证外部计费只发生一次。
- 对 MR 校验历史 head、目标分支和唯一基线，可能查询 GitLab 的 `GET /api/v4/projects/:id/merge_requests/:iid/versions`。历史不完整、达到 100 个版本或基线歧义时保守跳过。Push 核对 before/after，手动提交核对 SHA 和首父。无法确认提交、原结果变更、模型名不一致或某侧快照超过 2 MiB 等情况跳过。网络失败可重试。
- 对比页左侧为正式 V1，右侧为影子 V2，可各自滚动。窄屏按 V1、V2 顺序上下显示。两份报告复用正式审查的评估、评分和问题列表，保留各自的顺序。V2 只展示已确认的问题。失败、未完成或快照损坏时仍可查看另一侧。
- 对于新执行的 V2 审查，复核评分结束后优先使用已验证的当前代码。缺失时只从本次变更中唯一、完整且行号匹配的补丁提取。若缺少修复建议或修改代码，有可验证的源码且任务还有额外模型调用额度，使用同一模型分批补充，每批至多 6 项。补充调用计入 Token 和耗时，不改变问题判断、评分或发布行为。补充失败或补充导致快照超过 2 MiB 时保留原报告。修改代码由模型建议，使用前仍需核查。
- 读取历史快照不会重新审查或补写缺失代码。此版本无需变更表结构。升级时先更新提供报告接口的平台后端，再更新前端，影子进程升级后才会为新审查补充代码。
- 效果分析以影子任务入队日期筛选。分别展示成功、失败、跳过、取消、排队、运行、问题数量、评分、Token 和模型耗时。每项对比只用双方均有该数据的成功配对。Token 和耗时使用结果记录值，不能替代账单或端到端延迟。模型名相同也无法证明供应商版本、规则、项目模板和参数始终一致。
- 真正衡量召回与误报时，对同一批提交独立标注缺陷，核对两边独有、共同和双方均未报告的样本。按真实缺陷去重计算检出率，按已核实的错误报告占全部报告的比例计算误报占比。仅凭输出差异无法判断哪一侧正确。

验收时对同一目标库至少检查以下情况。

1. 灰度项目与对照项目各完成一次正式审查。确认两者都按原规则发布、通知和计入日报。仅命中抽样的灰度项目产生影子记录。正式任务列表、结果和修复状态无第二份记录。
2. 管理员、该项目 Owner 能查看配对与统计，其他用户无法越权。Owner 调用配置接口被拒绝。换 Owner、停用、重新启用后再次验证旧账号和历史 ID。
3. 停影子实例后提交一次正式审查，确认 V1 照常完成。重新启动后，仍开启的项目会继续处理积压。观察正式队列、数据库连接、模型限流、Token 支出和影子成功率。共享数据库与模型配额仍可能产生资源竞争，正式延迟、失败率或费用超出既有预算时先停止灰度。
4. 运行上线检查 SQL，排查跨轮、过期租约和不完整成功记录。对照 GitLab 与通知记录，确认 V2 没有任何发布行为。

## 5. 停止和回滚

- **停单项目**。管理员关闭项目灰度。本轮 PENDING、RUNNING 被取消，执行令牌作废，保留历史。已发出的请求可能完成并产生费用，返回结果无法覆盖已取消任务。再次启用建立新轮次。
- **紧急止损**。独立模式可先停影子进程，再在平台逐项关闭。若只停进程不关配置，恢复后会追赶积压。单进程模式先关项目，再将两个影子开关置为 false 并重启平台。若平台不可用，可通过下方事务只关闭影子表。
- **回退版本**。确认影子进程全部停止，移除额外启动参数，恢复升级前的前后端镜像和平台配置。原有表无需反向迁移。保留影子表用于审计，按数据保留流程另行处理。回退后验证登录、旧项目、正式任务领取、发布、通知和日报。不要恢复整个旧库覆盖上线期间的正式数据。

```sh
docker compose -p cr-shadow -f deploy/docker-compose.shadow.yml stop review-shadow
```

以下应急事务会**关闭全部项目灰度**。仅在需要全停时由 DBA 在目标库执行，先确保没有管理员并发开启。

```sql
START TRANSACTION;
UPDATE review_shadow_project SET enabled=0, updated_at=NOW() WHERE enabled=1;
UPDATE review_shadow_task
SET status='CANCELED', execution_token=NULL, lease_until=NULL,
    next_retry_at=NULL, finished_at=NOW(), updated_at=NOW()
WHERE status IN ('PENDING','RUNNING');
COMMIT;
```

## 6. 本次交付的验证记录

正式侧基线为 main 提交 `e256331`。验证使用隔离数据库、回环地址的模拟 GitLab 与模型服务，未连接生产系统。未测试生产流量、真实模型检出率、模型账单或实际消息投递。前端使用 Chrome，后端使用 Java 17 运行 Maven 测试，项目编译目标为 Java 8。

| 检查 | 观察结果 |
| --- | --- |
| 后端打包和测试 | 774 项通过，无跳过，含 52 项影子测试。历史回放用 15 个提交和两个额外断言验证上下文和补丁，没有调用模型 |
| 原库默认关闭 | MySQL 8.0.46 上 19 张原表，无影子表。同项目同一手动提交在 main 和新版本的 GitLab 请求、模型请求、正式结果内容与 Token 一致 |
| 升级 | MySQL 5.7.44、8.0.46 均连续执行两次升级脚本并运行检查 SQL。8.0 对比原表建表定义，19 张一致，仅多出两张影子表 |
| 分进程 | 两种 MySQL 各启动一个平台和两个独立影子进程。每次各有 9 条灰度任务，9 个不同任务各领一次、全部成功、无重试。两个影子进程均有领取，正式表仅授 SELECT，对照项目未产生影子记录。停掉两进程后平台继续完成正式任务 |
| 单进程 | MySQL 8.0 同一 JVM 内 3 条样本全部成功，独立队列无重复领取 |
| 页面和权限 | 12 项前端测试、类型检查、生产构建通过。22 个模拟接口浏览器场景覆盖 320–1920 px。两种 MySQL 均用真实 API 完成管理员启用、Owner 访问详情与统计、转移归属、停用、并发重开 6 次只增一轮，旧轮隔离生效 |
| 回退 | MySQL 8.0 全停事务保留 26 条成功样本，取消待执行和运行中的 2 条样本。保留新表启动 main，正式审查完成，未发起影子请求 |

仓库内的测试可以用下面的命令复验。运行前确保指向隔离测试环境。历史测试要求本地存在相应 Git 对象。上表中的多进程 MySQL 演练与浏览器联调是额外的运行验证，验收时按第 4 节在目标环境复查。

```sh
mvn '-Dtest=*Test,*Tests,ReviewHistoryReplayIT' package
cd web-ui
npm test
npx --no-install vue-tsc --noEmit
npm run build
```
