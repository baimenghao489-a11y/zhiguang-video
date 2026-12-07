package com.stonewu.fusion.service.generation.video;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.stonewu.fusion.common.PageResult;
import com.stonewu.fusion.common.BusinessException;
import com.stonewu.fusion.entity.generation.VideoItem;
import com.stonewu.fusion.entity.generation.VideoTask;
import com.stonewu.fusion.mapper.generation.VideoItemMapper;
import com.stonewu.fusion.mapper.generation.VideoTaskMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import cn.hutool.core.util.StrUtil;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 生视频任务服务
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class VideoGenerationService {

    private final VideoTaskMapper taskMapper;
    private final VideoItemMapper itemMapper;

    @Cacheable(value = "videoTask", key = "#id")
    public VideoTask getById(Long id) {
        VideoTask task = taskMapper.selectById(id);
        if (task == null) throw new BusinessException("生视频任务不存在: " + id);
        return task;
    }

    @Cacheable(value = "videoTask", key = "'taskId:' + #taskId")
    public VideoTask getByTaskId(String taskId) {
        VideoTask task = taskMapper.selectOne(new LambdaQueryWrapper<VideoTask>().eq(VideoTask::getTaskId, taskId));
        if (task == null) throw new BusinessException("生视频任务不存在: " + taskId);
        return task;
    }

    public PageResult<VideoTask> pageByUser(Long userId, int pageNo, int pageSize) {
        return PageResult.of(taskMapper.selectPage(new Page<>(pageNo, pageSize),
                new LambdaQueryWrapper<VideoTask>()
                        .eq(VideoTask::getUserId, userId)
                        .orderByDesc(VideoTask::getCreateTime)));
    }

    @CacheEvict(value = "videoTask", allEntries = true)
    @Transactional
    public VideoTask create(VideoTask task) {
        taskMapper.insert(task);
        return task;
    }

    @CacheEvict(value = "videoTask", allEntries = true)
    @Transactional
    public VideoTask update(VideoTask task) {
        taskMapper.updateById(task);
        return task;
    }

    @CacheEvict(value = "videoTask", allEntries = true)
    @Transactional
    public void updateStatus(Long id, Integer status, String errorMsg) {
        VideoTask task = getById(id);
        task.setStatus(status);
        task.setErrorMsg(errorMsg);
        taskMapper.updateById(task);
    }

    @CacheEvict(value = "videoTask", allEntries = true)
    @Transactional
    public void delete(Long id) {
        taskMapper.deleteById(id);
    }

    // ========== Video Items ==========

    @Cacheable(value = "videoItems", key = "#taskId")
    public List<VideoItem> listItems(Long taskId) {
        return itemMapper.selectList(new LambdaQueryWrapper<VideoItem>().eq(VideoItem::getTaskId, taskId));
    }

    @CacheEvict(value = "videoItems", allEntries = true)
    @Transactional
    public VideoItem createItem(VideoItem item) {
        itemMapper.insert(item);
        return item;
    }

    @CacheEvict(value = "videoItems", allEntries = true)
    @Transactional
    public VideoItem updateItem(VideoItem item) {
        itemMapper.updateById(item);
        return item;
    }

    public List<VideoTask> findPendingTasks() {
        return taskMapper.selectList(new LambdaQueryWrapper<VideoTask>().in(VideoTask::getStatus, 0, 1));
    }

    /**
     * 近期生成任务状态（分镜页「生成中」展示用）。
     * <p>
     * 归属校验靠 userId：任务提交时写入的是提交者的 userId，按 userId 过滤即可保证
     * 只返回本人任务（历史数据 project_id 可能为 NULL，故不用 projectId 做过滤条件）。
     * 前端再把 bizOwnerId 映射到当前页面的镜头条目，跨项目任务天然不会命中。
     * 状态直接查库不走缓存，保证轮询时能及时看到 0-排队/1-处理中 → 2-完成/3-失败 的迁移。
     *
     * @param sinceHours 只查最近 N 小时创建的任务，避免全表扫描
     */
    public List<VideoTaskStatus> listRecentStatuses(Long userId, String bizOwnerType, int sinceHours) {
        LocalDateTime since = LocalDateTime.now().minusHours(sinceHours);
        LambdaQueryWrapper<VideoTask> query = new LambdaQueryWrapper<VideoTask>()
                .eq(VideoTask::getUserId, userId)
                .ge(VideoTask::getCreateTime, since)
                .orderByDesc(VideoTask::getId);
        if (StrUtil.isNotBlank(bizOwnerType)) {
            query.eq(VideoTask::getBizOwnerType, bizOwnerType);
        }
        List<VideoTask> tasks = taskMapper.selectList(query);
        if (tasks.isEmpty()) {
            return List.of();
        }

        // 批量取每个任务首个成品视频 URL（attachToBizOwner 挂载依赖 items 落库，取到即视为可播放）
        List<Long> taskIds = tasks.stream().map(VideoTask::getId).toList();
        Map<Long, String> videoUrlByTask = new HashMap<>();
        for (VideoItem item : itemMapper.selectList(
                new LambdaQueryWrapper<VideoItem>().in(VideoItem::getTaskId, taskIds))) {
            if (StrUtil.isNotBlank(item.getVideoUrl())) {
                videoUrlByTask.putIfAbsent(item.getTaskId(), item.getVideoUrl());
            }
        }

        return tasks.stream()
                .map(t -> new VideoTaskStatus(t.getTaskId(), t.getBizOwnerId(), t.getStatus(),
                        videoUrlByTask.get(t.getId()), t.getErrorMsg(), t.getCreateTime()))
                .toList();
    }

    /** 单条生成任务的轻量状态视图，供前端轮询渲染「生成中/失败/已完成」。 */
    public record VideoTaskStatus(
            String taskId,
            Long bizOwnerId,
            Integer status,
            String videoUrl,
            String errorMsg,
            LocalDateTime createTime) {
    }
}
