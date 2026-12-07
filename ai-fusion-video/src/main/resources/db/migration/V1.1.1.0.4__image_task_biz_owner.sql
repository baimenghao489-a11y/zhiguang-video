-- 图片任务业务挂载目标：生成完成后由消费者自动回填到业务对象，不依赖 Agent 二次调用
-- 背景：批量生图原先只能同步等待（submitAndWait），一批要等最慢的那张完成才能发下一批，
-- 空转严重。改为异步提交后，Agent 拿不到 imageUrl，因此必须由系统按 bizOwner 自动回填。
-- 注意：owner_type/owner_id 为用户归属（1-个人 2-团队），业务挂载使用本组字段
ALTER TABLE afv_image_task
    ADD COLUMN biz_owner_type VARCHAR(32) NULL COMMENT '业务挂载目标类型（asset_item=生成完成后自动回填子资产图片）',
    ADD COLUMN biz_owner_id BIGINT NULL COMMENT '业务挂载目标ID（与 biz_owner_type 配套）',
    ADD INDEX idx_image_task_biz_owner (biz_owner_id);
