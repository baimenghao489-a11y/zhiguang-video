# 进度跟踪

状态说明：未开始 / 进行中 / 已完成 / 阻塞

## 阶段总览

| 阶段 | 内容 | 状态 | 备注 |
| --- | --- | --- | --- |
| S0 | 基线样本集与盲评流程 | 未开始 | 需先准备 10 条样本视频/提示词 |
| S1 | 提示词层改造与 A/B | 未开始 | 依赖 S0 基线 |
| S2 | 角色定妆照集 | 未开始 | 可与 S4 并行 |
| S3 | 模型 A/B 对比 | 未开始 | 依赖 S0 |
| S4 | 反推模块 P1 | 已完成（模型侧已实测） | 实现路径与原计划有偏差，见下方说明 |
| S5 | 口型驱动架构评估 | 未开始 | 仅出结论 |

## S0 基线

- [ ] 选定 10 条固定样本：正脸近景说话 / 中景说话 / 侧脸说话 / 无台词语境，各若干
- [ ] 固定模型、分辨率、时长、参考图，记录全部参数
- [ ] 5 人盲评打分，记录均值与方差
- [ ] 抽取人脸 embedding，记录同一性余弦相似度
- [ ] 形成基线数据表，作为 S1/S3 的对照

## S1 提示词层

- [ ] 核对 `{台词}` 格式在 Seedance 2.0 上的实际效果（A/B 单变量）
- [ ] 修订 `storyboard-video-executor.system.md` 的台词写入规则
- [ ] 增加人物描述块规范（外貌锚点、服装、光质），固定措辞复用
- [ ] 增加说话镜头约束：景别、单镜时长上限、避免长正面特写
- [ ] 同批样本重跑，与基线对比

## S2 定妆照集

- [ ] 明确 Asset/AssetItem 承载多视角定妆照的方式（properties 或新增 itemType）
- [ ] 前端资产详情增加定妆照分组与上传
- [ ] 生成时按角色自动选取参考图（正面优先作首帧）

## S3 模型对比

- [ ] Seedance 2.0 标准版 / 2.0 fast / 1.5 pro / veo 3.1 同提示词出样
- [ ] 记录分辨率上限差异与单条成本
- [ ] 盲评选型，结论写入本文档

## S4 反推模块 P1

与规划文档的偏差：原计划「ffmpeg 抽帧 + 子 Agent」，实际改为「模型直读视频 + 独立 Controller/Service」。原因：`VideoBlock` 原生支持 URL 与 fps，直读省掉抽帧与场景切分两步，实现成本低一个量级；子 Agent 会引入会话与工具审批开销，单次结构化输出不需要。

已实现：

- [x] 公网 URL 校验：`reverse` 入口校验 http(s)，上传走 `/api/storage/assistant-upload` 的 `transport=url`，未配置公网存储时直接报错而非静默降级
- [x] 后端 `ReferenceVideoReverseService`：`ChatModelBase` 单次调用、无工具、8 分钟超时、镜头数上限 60
- [x] 结构化输出：`ReverseVideoDtos` 六个 record，JSON 括号截取 + 失败即报错（无重试兜底）
- [x] 反推提示词 `prompts/reverse/reference-video-reverse.system.md`（S-A-C-S-C、负面词、卖点归属、台词 `{}` 规范）
- [x] 改写提示词 `prompts/reverse/prompt-refine.system.md` + 镜头数一致性校验
- [x] 写入：`apply` 单事务，自动建项目/分镜/分镜集/场次；`customData` 承载负向词、卖点、字幕、时间码
- [x] 前端 `/api/ai/reverse/*` 封装、`ReverseVideoDialog`、`ReverseShotCard`、项目页入口按钮
- [x] 后端 `mvn compile` 通过（JDK 21，567 源文件，BUILD SUCCESS）
- [x] 前端 `tsc --noEmit` 通过（exit=0，零报错）

已实测（2026-10-23，方舟 `deepseek-v4-1-flash-economy-261017`，真实公网视频）：

- [x] 链路可行性：`AgentScope OpenAIChatModel` 会把 `VideoBlock` 序列化为 `video_url` 内容块，方舟正常读取视频内容（花苞开放样片，耗时 8.3 秒，返回画面描述准确）
- [x] 模型能力确认：该模型输入类型含视频，`support_vision=1`、`multimodal_input_types=["video","image"]` 配置正确，非误配
- [x] 输出额度：`max_tokens=393216` 与 `8192` 均被方舟接受，此前的 502 来自 `max_tokens`/`max_completion_tokens` 同时下发，已修
- [x] 完整反推：`sintel/trailer.mp4`（52 秒）输出 25 个镜头、14304 字符、JSON 完整可解析，耗时 131 秒
- [x] 额度回归：`max_tokens=8192` 时在第 10 个镜头、6011 字符处被截断（推理模型 reasoning 占用额度），已把 `MAX_TOKENS` 上调至 32768，并同步解析失败文案
- [x] 回归用例：`ReferenceVideoReverseSerializationTests`（默认跳过，`ARK_VIDEO_SMOKE_API_KEY` 存在时才发起真实调用）

待人工验收：

- [ ] 前端页面点击链路：上传 → 反推 → 逐镜编辑 → 写入分镜
- [ ] 镜头切分准确率、字段填充率、提示词可用率（需业务侧盲评）
- [ ] 50MB / 长视频下的耗时上限（当前 52 秒视频 131 秒，接近但未触及 8 分钟超时）
- [ ] `fps` 是否真正生效：请求已带 `fps=1.0` 且方舟接受，但未验证抽帧密度是否随之变化；快切视频可能漏镜
- [ ] 音轨语义是否可用（决定台词字段是「识别」还是「留空」）

## S5 架构评估

- [ ] 评估独立口型驱动的接入方式与成本（含配音来源问题）
- [ ] 给出「是否值得做」的结论与前置条件

## S6 分镜完整性检查与自动补全（2026-10-26）

**起因**：反推与助手生成分镜后没有校验环节，缺项（尤其台词未写入视频提示词）只能靠人工听成品发现，形成反复沟通。

**已实现**（后端 5 文件 + 前端 4 文件）：

| 组件 | 职责 |
|---|---|
| `StoryboardCompletenessChecker` | 纯规则检查，不调模型。三级：error 阻塞 / warn 影响质量 / info 完善度 |
| `StoryboardAutofixService` | 只补缺失字段、不改已写内容；全部通过时不调用模型 |
| `ReverseModelInvoker` | 结构化调用共享组件，统一处理额度参数互斥、实例缓存、超时映射 |
| `CheckStoryboardCompletenessToolExecutor` | 助手可调用的 `check_storyboard_completeness` 工具 |
| `ReferenceVideoReverseController` | 新增 `/check`、`/autofix`；`/apply` 返回体附带检查报告 |

**规则覆盖的字段**：content、videoPrompt、duration、dialogue、sound、shotType、cameraAngle、cameraMovement、transition、negativePrompt、sellingPoint、focalLength、cameraEquipment。

**核心规则（对应 TD-15 的根治）**：
- `dialogue` 有内容但台词正文未出现在 `videoPrompt` → **error**
- `videoPrompt` 含「说台词/开口/口播」等表述但 `dialogue` 为空 → **error**
- 台词字数 ÷ 时长 > 5.5 字/秒 → warn（启发式）
- 有台词但 `sound` 为空 → warn

**顺带修掉的真实缺陷**：`ReverseShot` 原本没有 `sound` 字段，导致「有台词但缺声音描述」会成为永久无法修复的 warn。已加到 DTO、反推提示词、`toItem`、`toShot`、`applyToItem`、前端类型与镜头卡编辑框。

**验证**：
- `StoryboardCompletenessCheckerTests` 7 个用例全部通过（`BUILD SUCCESS`），覆盖台词缺失、反向臆造、语速过快、字段齐全、缺项多项并列、空分镜
- 测试过程中抓到 2 个真实缺陷：① 空分镜的全局 error 未计入统计，导致 `readyForGeneration` 误判为 true；② 上述 `sound` 字段缺失
- 前端 `tsc --noEmit` 零报错

## S7 检查与补全改为异步任务（2026-10-26）

**起因**：点分镜页「完整性检查」返回失败。日志证据（09:37:50）：
`补全结果解析失败: Unrecognized field "focalLength" (ReverseShot)`。
补全提示词要求模型填焦距/器材，但 `ReverseShot` 没有这两个字段，且
`ReverseModelInvoker` 的 ObjectMapper 是严格模式，整批结果直接解析失败。
同时补全要等模型数分钟，同步 HTTP 让弹窗长时间挂起、失败只剩一句笼统报错。

**根因修复**（问题不只是「加个字段」，而是三处不一致）：
1. `ReverseShot` 缺 `focalLength` / `cameraEquipment` → 补齐 DTO
2. `ReverseModelInvoker` 用严格 mapper → 改为 `FAIL_ON_UNKNOWN_PROPERTIES=false`，
   模型多返回字段不应导致整批失败
3. 检查器 `toView(ReverseShot)` 原本给这两项传 `null` → 恒报 info 且补全无效，
   现透传真实值；`toShot` / `applyToItem` / `toItem` / 前端镜头卡同步补齐

**异步任务改造**：

| 组件 | 职责 |
|---|---|
| `StoryboardTaskService` | 提交与查询任务；状态存 Redis（30 分钟 TTL，key `reverse:task:*`） |
| `StoryboardTaskDtos` | 四态状态机 pending → running → succeeded/failed，带 stage 与 progress |
| `AsyncConfig.storyboardTaskExecutor` | 独立线程池 core 2 / max 4 / queue 64，不与 ffmpeg、MVC 共用 |
| Controller | `POST /check/tasks`、`POST /autofix/tasks`、`GET /tasks/{id}`；旧的同步 `/check`、`/autofix` 移除 |

**为什么用 Redis 而不是进程内 Map**：重启后任务状态仍可查，多实例部署轮询落到任意节点都能读到。

**前端**：
- 新增 `lib/hooks/use-storyboard-task.ts`：提交 + 900ms 轮询 + 序号中断（切换任务不串状态）
- `storyboard-check-dialog` / `reverse-video-dialog` 全部改走任务
- `CheckReportPanel` 新增 `stage` / `progress`，补全时显示阶段文案与进度条
- 失败原因直接取任务状态的 `error`，不再只有「请求失败」

**验证**：
- `StoryboardCompletenessCheckerTests` 7/7（需要补 focalLength/cameraEquipment 构造参数）
- 新增 `StoryboardTaskStateSerializationTests` 4/4：运行中/成功/失败三态往返 +
  `finished()` 不被序列化
- 后端 BUILD SUCCESS，执行器日志确认 `corePoolSize=2, maxPoolSize=4, queueCapacity=64`
- 前端 `tsc --noEmit` 零报错
- 后端 pid 36772 运行于 18080，`/check/tasks`、`/tasks/{id}` 未带 token 返回 401（路由存在）

**过程中踩到的坑**：`mvn -o` 离线模式下 surefire 3.5.5 插件报
`SurefireReportParameters` 缺失，必须联网执行；且改 `private record` → 包级可见后
增量编译未刷新，需 `mvn clean test`。

## S8 检查/补全任务接入右上角任务中心（2026-10-26）

**起因**：白老师问「这个任务能通过小喇叭在任务中心看到进度吗」。答案是不能——
检查与补全走自己的 `useStoryboardTask` + Redis 任务，与 `pipeline-store` 的任务中心
没有任何交点；且轮询绑在弹窗组件上，关弹窗即停止拉状态。

**为什么不能简单塞进任务中心**（三个结构性差异）：

1. 任务中心只认 `PipelineTask`：一类是 AI pipeline（SSE + `/api/ai/pipeline/*`），
   一类是 `addSimpleTask`/`markSimpleTask` 的「非 AI 任务」通道——后者全仓库调用点为 0，
   一直是空置的。
2. `PipelineTask` 只有 running/done/error/cancelled + timeline 文本，没有 stage/progress 字段。
3. 轮询生命周期在组件内，关掉弹窗就没人拉了，任务中心自然没有东西可显示。

**实现**：

| 文件 | 改动 |
|---|---|
| `lib/store/storyboard-task-store.ts`（新） | 全局任务仓库：`records` 按任务中心 key 存记录，`activeByScope` 记录界面订阅；`startStoryboardTask` 在模块级循环轮询，与组件生命周期解耦 |
| `lib/store/pipeline-store.ts` | 新增 `updateSimpleTaskNote`（替换进行中说明，避免每 900ms 追加刷屏）；`addSimpleTask` 的 `projectId` 放宽为 `number \| null`（视频反推入口没有项目） |
| `lib/hooks/use-storyboard-task.ts` | 从「自己 useState + 轮询」改为订阅全局仓库；新增 `detach()`（只解订阅、不中止任务） |
| `storyboard-check-dialog` | 加 `projectId`；关闭改为 `detach`；重开时 `attachRunningStoryboardTask` 挂回同一任务而不是重复提交；补全成功的 `onFixed` 改由任务记录驱动（重开也能刷新表格） |
| `reverse-video-dialog` | 每次打开用独立 scope；报告改为读任务记录；`task.reset()` → `task.detach()` |
| `check-report-panel` | 提示文案补充「可在右上角任务中心查看进度」 |

**任务中心里的呈现**：
- 标签：`分镜完整性检查 · 分镜 12` / `分镜自动补全 · 分镜 12`；反推入口带镜头数
- 运行中：`正在按规则检查镜头` / `正在调用模型补全缺失项 · 45%`（`updateSimpleTaskNote` 实时替换）
- 完成：`检查完成：13 个镜头，通过 13 个，29 项警告`
- 失败：`markSimpleTask` 的 errorText 写后端原文，铃铛里可见

**边界**：任务中心列表存在内存 zustand 里，刷新页面即清空（AI pipeline 同样如此）；
已结束记录保留 10 分钟由 `pruneSettledRecords` 回收。

**验证**：`tsc --noEmit` 零报错；eslint 四个改动文件零告警；`/login` 200、`/projects` 307（鉴权跳转正常）。
**未验证**：浏览器内真实点击链路（需要登录态）；铃铛面板里简单任务的实际排版效果。

## S9 补齐两个检查缺口：落地即提示 + 进页自动复检（2026-10-26）

**背景**：白老师问「生成项目会生成好，并自动检查吗」。核对后发现四个环节里只有两个是自动的：

| 环节 | 改动前 | 证据 |
|---|---|---|
| 反推完成 | 自动检查 | `reverse-video-dialog.tsx` 反推成功后 `void runCheck(data.shots)` |
| AI 改写后 | 自动检查 | 同上 |
| 写入分镜（生成项目） | **后端算了报告，前端丢弃** | `ReferenceVideoReverseService.apply` 里 `completenessChecker.checkStoryboard(...)` 并放进 `ApplyResult.report`；前端只 toast 了 `itemCount` |
| 进入分镜页 | **不检查**，需手动点按钮 | `checkDialogOpen` 默认 `false` |

**改动**：

1. **写入分镜后使用已有报告**：`handleApply` 读 `applied.report`，有阻塞项时
   `toast.warning("已写入 N 个镜头，仍有 M 项阻塞问题，正在打开检查面板")`，
   并把 projectId 写入 `sessionStorage[storyboard-check-pending]` 做跨页交接；
   无阻塞项则提示镜头数与警告数。
2. **进分镜页自动复检一次**：待 `loading` 结束且 `allItems.length > 0`（空分镜跳过，避免
   每次进页都弹「分镜里没有任何镜头」），用全局任务仓库跑一次规则检查；
   读到交接标记或 `errorCount > 0` 时自动打开检查面板。
3. **自动复检登记策略**：新增 `registerInTaskCenter` 选项，进页复检传 `false`，
   用本地 key（`local:*`），不往铃铛里塞任务——否则每次进页多一条已完成记录。
   用户主动触发的检查/补全仍照常登记。
4. **挂接范围放宽**：`attachRunningStoryboardTask` → `attachStoryboardTask`，
   除运行中任务外，还挂接 5 分钟内刚结束的记录。这样自动复检先跑完再打开弹窗时，
   弹窗直接显示结果，不会为看一眼再提交一次。

**验证**：`tsc --noEmit` 零报错；eslint 无新增告警（page.tsx 的 4 条 exhaustive-deps
警告为既有问题，位于 351/472/571/943 行，与本次改动无关）。
**未验证**：浏览器内真实链路（需登录态）；自动弹窗在真实数据下的打扰程度需白老师体感判断。
