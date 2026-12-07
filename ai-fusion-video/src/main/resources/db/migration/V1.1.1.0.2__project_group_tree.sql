-- 项目分组（树形层级）：品类、系列等由用户自定义命名，项目挂在任意节点下
CREATE TABLE `afv_project_group` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `parent_id` bigint DEFAULT NULL COMMENT '父分组ID，NULL 表示顶层',
  `name` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '分组名称（用户自定义）',
  `description` varchar(1024) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '分组说明',
  `sort_order` int NOT NULL DEFAULT '0' COMMENT '同级排序，升序',
  `owner_type` int NOT NULL COMMENT '拥有者类型：1-个人 2-团队',
  `owner_id` bigint NOT NULL COMMENT '拥有者ID',
  `properties` json DEFAULT NULL COMMENT '扩展配置JSON',
  `deleted` tinyint NOT NULL DEFAULT '0' COMMENT '逻辑删除标志',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  KEY `idx_project_group_parent` (`parent_id`, `sort_order`) USING BTREE,
  KEY `idx_project_group_owner` (`owner_type`, `owner_id`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='项目分组（树形层级）';

-- 项目归属分组：NULL 表示未分组
ALTER TABLE `afv_project`
  ADD COLUMN `group_id` bigint DEFAULT NULL COMMENT '所属分组ID，NULL 表示未分组' AFTER `owner_id`;

ALTER TABLE `afv_project`
  ADD KEY `idx_project_group` (`group_id`) USING BTREE;
