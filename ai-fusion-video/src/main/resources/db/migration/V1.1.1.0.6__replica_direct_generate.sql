-- 复刻工作台：剧本生成后直接逐段生成视频并合成，不再物化为项目分镜
ALTER TABLE `afv_replica_job`
  ADD COLUMN `result_video_url` varchar(2048) DEFAULT NULL COMMENT '生成结果视频地址' AFTER `current_blueprint_id`,
  ADD COLUMN `result_cover_url` varchar(2048) DEFAULT NULL COMMENT '生成结果封面地址' AFTER `result_video_url`,
  ADD COLUMN `generated_segments` json DEFAULT NULL COMMENT '逐段生成结果 [{unitKey,videoUrl,durationSec,status}]' AFTER `result_cover_url`;
