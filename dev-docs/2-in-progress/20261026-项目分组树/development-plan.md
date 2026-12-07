# 项目分层级需求分析（品类 → 视频）

- 日期：2026-10-26
- 状态：待决策，尚未开始实施
- 提出人：白老师（背景：一个品类下会有多条视频，当前列表扁平）

---

## 一、现状（事实，附证据）

### 1.1 层级结构

| 层 | 表 | 与上层关系 |
|---|---|---|
| 项目 | `afv_project` | 顶层，`scope` + `ownerType/ownerId` 决定可见性 |
| 剧本 | `afv_script` | 一个项目 **唯一** 一个（`project_id`） |
| 分镜 | `afv_storyboard` | 一个项目 **唯一** 一个（`project_id`） |
| 剧集 | `afv_storyboard_episode` / `afv_script_episode` | 分镜/剧本内部层级，用于分段 |
| 场次 | `afv_storyboard_scene` | 剧集下面 |
| 镜头 | `afv_storyboard_item` | 场次下面，视频生成以镜头为单位 |

实测本地库（127.0.0.1:43306 / ai_fusion_video，2026-10-26 14:56）：

```
项目总数 = 2
id=1 棚拍人像口播短片        → 剧本 1、分镜 1
id=2 牧鲜典益生菌牛初乳营养粉 → 剧本 1、分镜 1
```

**结论：一个项目 = 一条视频的完整工作区**，不是"一个系列"。`projects/[id]/page.tsx` 的注释也写明「固定复用项目唯一分镜容器」。

### 1.2 品类信息其实存在，但是"死的"

反推时 `ApplyRequest.category` 会写进 `afv_project.properties` 的 JSON：

- `ReferenceVideoReverseService:297` → `properties.put("category", ...)`
- 同时拼进项目描述（`:308`）

但：

1. **不是一等字段**，没有索引，只能 `JSON_EXTRACT` 查；
2. **前端完全不读**：项目卡只显示 `name` / `description` / `status`；
3. **手动新建项目没有品类**（`ProjectCreateReq` 只有 name/description/properties）；
4. **实测两条项目 `properties` 均为 NULL** —— 说明实际使用中连这个都没落上（反推时品类留空，或该路径未填）。

### 1.3 列表接口是"全量倒序"

`ProjectService.listAccessibleByUser()`：按当前团队/个人归属查出**全部**项目，`orderByDesc(createTime)`，无分页、无筛选、无分组。前端 `projectApi.list()` 一次取回，本地做搜索框过滤。

### 1.4 数据模型里没有任何分组概念

- 全库 40 张表，无 `project_group` / `folder` / `parent_id`；
- `afv_project` 无 `sort` / `order` 字段；
- `BaseEntity` 只有 `createTime` / `updateTime` / `deleted`；
- 权限在**项目级**（`afv_project_member`、`scope`、`ownerType/ownerId`）。

### 1.5 当前最新迁移版本

`V1.1.1.0.1__skill_store.sql` → 下一个应为 `V1.1.1.0.2__xxx.sql`（若产品版本仍为 1.1.1）。

---

## 二、问题定义（先确认要解决哪一个）

用户原话："一个种类下会有好多视频"。拆成可判定的子问题：

| # | 子问题 | 是否必须 |
|---|---|---|
| Q1 | 列表上把同一品类的视频归堆展示 | 是 |
| Q2 | 建视频时能直接选已有品类 / 新建品类 | 是 |
| Q3 | 品类可重命名、可合并、可删除 | 待定 |
| Q4 | 空品类（还没有视频）能存在 | 待定 |
| Q5 | 品类能排序、能设封面/说明 | 待定 |
| Q6 | 品类级共享资料（卖点、人群、口径、画风、参考素材） | 待定，**决定方案上限** |
| Q7 | 品类级权限 / 协作 | 暂不需要（权限仍在项目级） |
| Q8 | 同一视频的多版本（A/B 版） | 暂不需要 |

**关键分歧在 Q6**：如果"一个品类下的多条视频"共用卖点与画风，那品类本身是需要承载资料的实体，而不只是一个标签字符串。

---

## 三、三种方案

### 方案 A：复用 `properties.category` 做软分组（零迁移）

前端把所有项目按 `category` 字符串聚合渲染折叠区块；后端不动。

| 维度 | 评估 |
|---|---|
| 改动面 | 前端 1~2 个文件（列表页分组渲染 + 新建/编辑弹窗加品类输入） |
| 数据迁移 | 无 |
| 支持 Q1/Q2 | 是 |
| 支持 Q3/Q4/Q5/Q6 | 否（重命名=批量改 JSON；无空组；无排序/封面；无法挂资料） |
| 主要风险 | 错字即分裂成两组（"牧野真"vs"牧鲜典"）；无法约束取值 |
| 工作量 | 约 0.5~1 天 |

### 方案 B：新增 `afv_project_group` + `afv_project.group_id`（推荐）

```
afv_project_group
  id, name, description, cover_url, properties(JSON), sort,
  owner_type, owner_id, create_time, update_time, deleted
afv_project
  + group_id BIGINT NULL  (idx_group)
```

接口：
- `POST/PUT/DELETE /api/project/group`
- `GET /api/project/group/list`（带每个组的项目数）
- `PUT /api/project/{id}/group`（移动单个项目）
- `PUT /api/project/group/move`（批量移动）
- `GET /api/project/list?groupId=`（过滤，或返回分组聚合结构）

| 维度 | 评估 |
|---|---|
| 改动面 | 迁移 1 个 + 后端 4 文件（entity/mapper/service/controller）+ DTO/VO；前端列表页分组视图、新建/编辑弹窗、拖拽或下拉移动 |
| 数据迁移 | 1 次 DDL；老项目 `group_id = NULL` → UI 归入「未分组」，零数据回填风险 |
| 支持 Q1~Q6 | 全部支持（Q6 用 `properties` 承载，或后续加明细表） |
| 权限 | group 不作为授权主体，仍按项目授权；组可见性 = 组内可见项目数 > 0 |
| 主要风险 | 组与项目权限不一致时列表语义要定义清楚（建议：只显示"组内至少有一个我有权看的项目"的组） |
| 工作量 | 约 2~3 天（含迁移 + 接口 + 列表页改造 + 回归） |

### 方案 C：自引用树 `parent_id`（任意层级）

`afv_project` 自身加 `parent_id`，项目即节点，支持"品类 → 系列 → 视频"。

| 维度 | 评估 |
|---|---|
| 优点 | 将来任意层级不用再改表 |
| 缺点 | 查询要递归/闭包表；移动要防环；列表接口与前端都要按树渲染；当前只有两层需求 |
| 工作量 | 3~5 天，且后续每次列表查询都要处理树的可见性继承 |

---

## 四、推荐：方案 B

**理由（按权重排序）**：

1. Q6 很可能成立。"同一品类多条视频"通常共用卖点与人群，品类需要承载资料；`properties` 一行 JSON 就能先接住，不必现在建明细表。
2. Q3（重命名）在 A 案里是数据事故风险，在 B 案里是一条 UPDATE。
3. B 的 DDL 是纯增量、可空、无回填，回滚成本低。
4. C 案的能力当前用不上，且会让"列表接口 + 权限继承"永久背上树的复杂度。

**不建议"A 先上、B 后补"**：A 会把品类写进 `properties` 形成既成数据，B 上线时还要写一次 JSON → 组表的迁移脚本，等于做两遍。

---

## 五、B 案落地拆解（供确认，不涉及本次实施）

### 5.1 数据库

`V1.1.1.0.2__project_group.sql`：
- 建 `afv_project_group`（字段见上，`COMMENT` 用中文）
- `ALTER TABLE afv_project ADD COLUMN group_id BIGINT NULL COMMENT '所属项目分组'`
- `CREATE INDEX idx_project_group ON afv_project(group_id)`
- 不建外键（项目既有表风格未使用外键，保持一致）

### 5.2 后端

- `entity/project/ProjectGroup.java`、`mapper/project/ProjectGroupMapper.java`
- `service/project/ProjectGroupService.java`（`@Cacheable` / `@CacheEvict` 按项目规范）
- `controller/project/ProjectGroupController.java`
- `ProjectService`：`listAccessibleByUser` 增加 `groupId` 可选过滤；新增 `moveToGroup(projectIds, groupId)`（校验项目归属）
- `ReferenceVideoReverseService.apply` 与 `ProjectCreateReq` 增加 `groupId` / `groupName`

### 5.3 前端

- 项目页：左侧或顶部按组切换 + 组内项目卡；「未分组」固定置底
- 新建/反推弹窗：品类下拉（可输入新建）
- 项目卡：显示所属组标签；支持"移动到…"
- 组级操作：重命名、删除（有项目时提示"先移出"）

### 5.4 边界处理

| 场景 | 建议行为 |
|---|---|
| 删除非空分组 | 拒绝，提示项目数；或提供"移到未分组"确认 |
| 组内项目全部不可见 | 该组不显示 |
| 老项目 | `group_id = NULL` → 「未分组」，不做自动归组 |
| 组名重复 | 允许（同名不同 id），列表靠 id 区分；若要唯一需加唯一索引 |

---

## 六、待确认（需白老师回答）

1. **Q6**：同一品类下的多条视频，是否共用卖点/人群/画风/参考素材？若是，品类要能存这些。
2. **命名**：界面上"项目"是否改叫"视频"？层级叫"品类"还是"系列/项目组"？（影响所有文案与接口命名）
3. **Q8**：是否需要"同一视频的多个版本"，即三层。
4. **现有 2 个项目的品类**：手工补一下，还是先不做数据治理？
5. 是否需要「未分组」之外的"全部"视图（平铺所有视频，跨组搜索）。

---

## 七、工作量与验证口径

| 方案 | 迁移 | 后端 | 前端 | 预计 |
|---|---|---|---|---|
| A | 无 | 无 | 2 文件 | 0.5~1 天 |
| **B** | 1 个 DDL | 4 文件 + 2 处改造 | 4~6 文件 | 2~3 天 |
| C | 1 个 DDL | 5 文件 | 6~8 文件 | 3~5 天 |

验证要求（沿用项目现有基线）：
- `./mvnw -Dtest=FlywayMigrationNamingTests test` + 应用启动完成 Flyway validate
- 后端单测覆盖：按组过滤、移动权限校验、删除非空组
- 前端 `tsc --noEmit` 零报错
- 真实链路：新建分组 → 反推写入到该组 → 列表按组展示 → 移动到另一组
