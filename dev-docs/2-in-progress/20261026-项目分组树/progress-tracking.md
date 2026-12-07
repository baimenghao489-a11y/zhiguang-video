# 项目分组树 · 进度记录

## S1 落地实现（2026-10-26）

**需求确认**：白老师要求「一个品类下有多条视频」，层级用**树**表达，名称由用户自定义。
结合 `development-plan.md` 的三方案对比，选择 **B+**：独立分组表 + 自引用 `parent_id`，
项目挂在任意节点下。比纯两层的 B 多一个字段，但不需要再改表就能支持多层。

### 数据库

`V1.1.1.0.2__project_group_tree.sql`：

- 新建 `afv_project_group`：`id / parent_id / name / description / sort_order / owner_type / owner_id / properties / deleted / 时间戳`
- `afv_project` 增加 `group_id bigint NULL`（NULL = 未分组）+ `idx_project_group`
- 不建外键，与既有表风格一致；`COMMENT` 全中文

命名测试 `FlywayMigrationNamingTests` 2/2 通过；应用启动时 Flyway 实际执行：
`Successfully applied 1 migration ... now at version v1.1.1.0.2`。

### 后端

| 文件 | 内容 |
|---|---|
| `entity/project/ProjectGroup.java` | 分组实体，`parent_id` 自引用 |
| `mapper/project/ProjectGroupMapper.java` | BaseMapper |
| `service/project/dto/ProjectGroupVO.java` | 扁平节点 + `projectCount`（直接挂载）+ `totalProjectCount`（含子孙） |
| `service/project/ProjectGroupService.java` | 树查询、创建、更新（重命名/换父/排序）、删除、移动项目 |
| `controller/project/ProjectGroupController.java` | `/api/project/group` 下的 tree / create / update / delete / move |
| `entity/project/Project.java` | 增加 `groupId` |
| `controller/project/vo/ProjectCreateReqVO.java` | 增加 `groupId`，创建时可指定分组 |
| `controller/project/ProjectController.java` | 创建项目前校验分组可见性 |

关键规则：

- **分组不参与授权**：可见性沿用项目规则（个人归属 / 当前团队 / 团队成员的个人归属）
- **防环**：`ensureNoCycle` 沿 `parent_id` 向上走，深度上限 64
- **非空分组不删**：有子分组或项目时直接拒绝，避免项目被静默丢到未分组
- **移动项目**需同时具备项目访问权与目标分组访问权
- 缓存：`projectGroup` 全量失效；移动项目同时失效 `project`

### 前端

| 文件 | 内容 |
|---|---|
| `lib/api/project-group.ts`（新） | 分组类型与接口 |
| `app/(dashboard)/projects/_components/project-group-tree.tsx`（新） | 分组树：折叠、悬浮新建子分组/重命名/删除、节点显示含子孙的项目数 |
| `app/(dashboard)/projects/_components/project-group-dialog.tsx`（新） | 新建/重命名弹窗，名称自定义，仅校验非空 |
| `app/(dashboard)/projects/_components/project-card.tsx`（新） | 从页面抽出的项目卡，右下角「移动到分组」下拉 |
| `app/(dashboard)/projects/page.tsx` | 改为左树右卡：全部项目 / 分组树 / 未分组；按选中分组（含子孙）过滤；新建项目落在当前分组 |
| `components/dashboard/create-project-dialog.tsx` | 新增 `groupId` 入参，创建时带上 |
| `lib/api/project.ts` | `Project.groupId`、`ProjectCreateReq.groupId` |

交互细节：

- 卡片整体点击进入项目，移动下拉与删除按钮都做了 `stopPropagation`
- 删除非空分组在前端就拦下并说明原因，不发无效请求
- 分组树的孤儿节点（父分组不可见）提升为顶层，避免数据在界面上消失

### 验证

| 项 | 结果 |
|---|---|
| 后端编译 | BUILD SUCCESS |
| `FlywayMigrationNamingTests` | 2/2 通过 |
| 迁移实际执行 | `v1.1.1.0.2`，`group_id` 与 `afv_project_group` 均已存在 |
| 新接口注册 | `GET /api/project/group/tree`、`PUT /api/project/group/move` 未带 token 均 401 |
| 前端 `tsc --noEmit` | 零报错 |
| 前端 eslint | 0 error（2 条为 `create-project-dialog` 既有告警） |
| 单文件行数 | page 333 / card 175 / tree 205 / dialog 117，均在限制内 |
| 服务 | 后端 pid 11856 @18080；前端 @3000 |

**未验证**：浏览器内真实点击链路（需要登录态）——建分组、拖/移项目、删除拦截的具体表现。

### 遗留

- 从参考视频反推生成的项目仍落在「未分组」，尚未支持反推时选分组（见 technical-debt）
- 分组不支持拖拽排序，`sort_order` 已有但界面未暴露

## S2 生成入口都带上分组（2026-10-26）

白老师追问：「智光助手生成的项目呢，是不是要提示用户主动选择下」。结论是**必须提示**——
助手不得替用户默认选分组，否则视频会静默落到「未分组」，层级就退化成摆设。三条生成入口一起补齐：

### 助手（ai_media）

| 文件 | 内容 |
|---|---|
| `tool/project/ListProjectGroupsToolExecutor.java`（新） | 新工具 `list_project_groups`：返回扁平分组列表 + `path`（如「父 / 子」）+ `projectCount` / `totalProjectCount`，只读 |
| `tool/project/SaveProjectToolExecutor.java` | `save_project` 增加 `groupId` 入参；创建时校验 `canAccessGroup` 后写入，更新时忽略（换组在项目列表里操作） |
| `config/ai/AiAgentRegistry.java` | `ai_media` 的 `toolNames` 加入 `list_project_groups` |
| `prompts/agents/ai-media.system.md` | 新增「创建项目时的分组归属」：先查分组 → 用用户听得懂的说法列出来 → 问清归哪个分组 → 不替用户默认；明确点名分组或说「不用分组」才直接建；不合适时先问要不要新建 |

约束设计：**软约束而非硬拒绝**。`save_project` 不传 `groupId` 仍可创建（落未分组），
避免「先建项目后归类」的流程被卡死；提示词负责把「先问」变成习惯，见 TD-31。

### 参考视频反推

| 文件 | 内容 |
|---|---|
| `service/ai/reverse/ReverseVideoDtos.java` | `ApplyRequest` 增加 `groupId` |
| `service/ai/reverse/ReferenceVideoReverseService.java` | 建项目时写入 `groupId` |
| `controller/ai/ReferenceVideoReverseController.java` | 新建项目路径校验分组可见性，越权直接拒绝 |
| `lib/api/reference-reverse.ts` | `ApplyRequest.groupId` |
| `components/dashboard/reverse-video/reverse-video-dialog.tsx` | 复核区新增「归入分组」下拉（按层级缩进），默认「不分组（未分组）」并在旁边说明用途；分组为空时提示先去项目页建组 |

### 验证

| 项 | 结果 |
|---|---|
| 后端编译（JDK 21） | BUILD SUCCESS |
| `AiAgentToolRegistrationTests` | 7/7 通过（校验每个 `toolNames` 都有对应执行器、schema 合法） |
| 前端 `tsc --noEmit` | 零报错 |
| 前端 eslint（改动文件） | 0 error |
| 服务 | 后端 pid 14008 @18080（新工具已加载，`/api/project/group/tree` 返回 401）；前端 @3000 返回 200 |

**过程问题**：首次以 `spring-boot:run` 起后端后，又在同一模块跑 `mvn test`，重写 `target/classes` 导致运行中应用重启失败（exit 1）。现在改为「先跑测试、再起服务」，或直接停服务后编译。

**未验证**：助手真实对话里的分组提问话术与选择效果（需要登录态与模型调用）。

## S3 分组树搬进侧边栏（方案 A，2026-10-26）

白老师看到界面上「左侧项目列表」与「右侧分组」两列并排，问两者什么关系；确认后者只是页内筛选后，
选择方案 A：**分组树进全局侧边栏，页面只留卡片**，避免两套竖排层级。

### 选中态改为 URL

`?group=<id>` / `?group=ungrouped`；`/projects` 无参数即「全部」。刷新、深链、后退都能回到同一视图。
新增 `lib/project-group-selection.ts`（`parseGroupSelection` / `projectsHref`）。分组被删或链接失效时
页内回落到「全部」并用 `router.replace` 清掉参数，避免停在永远为空的视图。

### 前后端改动

| 文件 | 内容 |
|---|---|
| `service/project/dto/ProjectGroupOverviewVO.java`（新） | `totalCount` / `ungroupedCount` |
| `service/project/ProjectGroupService.java` | `overview(userId)`，缓存 key `projectGroup::overview:<userId>` |
| `controller/project/ProjectGroupController.java` | `GET /api/project/group/overview` |
| `service/project/ProjectService.java` | create / update / delete 的 `@CacheEvict` 增加 `projectGroup`，否则建删项目后角标不动 |
| `lib/api/project-group.ts` | `ProjectGroupOverview` + `overview()` |
| `lib/store/project-group-store.ts`（新） | 分组树 + 计数的唯一数据源；`version` 自增；树必需、计数可选（`allSettled`），计数接口挂了树也不消失 |
| `components/dashboard/sidebar-project-groups.tsx`（新） | 侧边栏分组树：层级缩进、折叠、角标、悬浮「新建子分组/重命名/删除」、「+」新建顶层；收起侧栏时隐藏 |
| `components/dashboard/project-group-dialog.tsx`（移动） | 从 `projects/_components/` 移到全局组件，改用仓库写接口 |
| `components/dashboard/sidebar-nav.tsx` | 进入 `/projects` 时加载分组；导航区改 `OverlayScrollArea` 以容纳长树；`项目列表` 仅在无 `?group=` 时高亮 |
| `app/(dashboard)/projects/page.tsx` | 删除左侧 `aside`，改由 URL 决定筛选；卡片区占满宽度 |
| 删除 | `projects/_components/project-group-tree.tsx`、`projects/_components/project-group-dialog.tsx`（已迁走） |

### 层级与交互约定

- 「项目列表」= 全部项目，不再重复一个「全部项目」节点；分组区只列真实分组 + 「未分组」
- 点分组节点 = 导航 + 筛选一步到位；选中项靠背景与字重，不依赖颜色单独表达
- 侧边栏收起为图标模式时分组树隐藏，展开后回到原选中项（选中态在 URL 里，不会丢）

### 验证

| 项 | 结果 |
|---|---|
| 后端编译（JDK 21） | BUILD SUCCESS |
| 前端 `tsc --noEmit` | 零报错 |
| 前端 eslint（7 个改动文件） | 0 error |
| 单文件行数 | page 280 / sidebar-tree 262 / sidebar-nav 320，均 <1000，业务组件 <400 |

**待白老师重启后端**：新接口 `/api/project/group/overview` 需要重启后才存在（前端已做降级，未重启时「未分组」角标为 0）。
**未验证**：浏览器内实际观感（缩进宽度、移动端抽屉内的树、悬浮操作是否拥挤）。
