-- 视频任务业务挂载目标：生成完成后由消费者自动回填到分镜条目
-- 注意：owner_type/owner_id 为用户归属（1-个人 2-团队），业务挂载使用本组字段
ALTER TABLE afv_video_task
    ADD COLUMN biz_owner_type VARCHAR(32) NULL COMMENT '业务挂载目标类型（storyboard_item=生成完成后自动回填分镜条目）',
    ADD COLUMN biz_owner_id BIGINT NULL COMMENT '业务挂载目标ID（与 biz_owner_type 配套）',
    ADD INDEX idx_video_task_biz_owner (biz_owner_id);
