-- 复刻分组（树形层级）：复刻工作台独立于项目分组，任务通过 group_id 挂在任意节点下
CREATE TABLE `afv_replica_group` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `user_id` bigint NOT NULL COMMENT '拥有者用户ID',
  `parent_id` bigint DEFAULT NULL COMMENT '父分组ID，NULL 表示顶层',
  `name` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '分组名称（用户自定义）',
  `description` varchar(1024) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '分组说明',
  `sort_order` int NOT NULL DEFAULT '0' COMMENT '同级排序，升序',
  `deleted` tinyint NOT NULL DEFAULT '0' COMMENT '逻辑删除标志',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  KEY `idx_replica_group_user` (`user_id`, `parent_id`, `sort_order`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='复刻任务分组（树形层级）';

-- 复刻任务按分组筛选/计数
ALTER TABLE `afv_replica_job`
  ADD KEY `idx_replica_job_group` (`group_id`) USING BTREE;

-- 旧的 group_id 指向的是项目分组 id，语义已切换为复刻分组；新树为空，历史任务先归回「未分组」
UPDATE `afv_replica_job` SET `group_id` = NULL WHERE `group_id` IS NOT NULL;
