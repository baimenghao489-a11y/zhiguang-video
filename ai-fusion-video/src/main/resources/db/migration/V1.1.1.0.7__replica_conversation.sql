-- 复刻工作台：持久化对话消息，刷新页面后恢复聊天记录
ALTER TABLE `afv_replica_job`
  ADD COLUMN `conversation_json` json DEFAULT NULL COMMENT '对话消息 [{role,text,at,tone}]' AFTER `generated_segments`;
