package com.stonewu.fusion.service.generation.image;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.stonewu.fusion.common.PageResult;
import com.stonewu.fusion.common.BusinessException;
import com.stonewu.fusion.entity.generation.ImageItem;
import com.stonewu.fusion.entity.generation.ImageTask;
import com.stonewu.fusion.mapper.generation.ImageItemMapper;
import com.stonewu.fusion.mapper.generation.ImageTaskMapper;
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
 * 生图任务服务
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ImageGenerationService {

    private final ImageTaskMapper taskMapper;
    private final ImageItemMapper itemMapper;

    @Cacheable(value = "imageTask", key = "#id")
    public ImageTask getById(Long id) {
        ImageTask task = taskMapper.selectById(id);
        if (task == null) throw new BusinessException("生图任务不存在: " + id);
        return task;
    }

    @Cacheable(value = "imageTask", key = "'taskId:' + #taskId")
    public ImageTask getByTaskId(String taskId) {
        ImageTask task = taskMapper.selectOne(new LambdaQueryWrapper<ImageTask>().eq(ImageTask::getTaskId, taskId));
        if (task == null) throw new BusinessException("生图任务不存在: " + taskId);
        return task;
    }

    public PageResult<ImageTask> pageByUser(Long userId, int pageNo, int pageSize) {
        return PageResult.of(taskMapper.selectPage(new Page<>(pageNo, pageSize),
                new LambdaQueryWrapper<ImageTask>()
                        .eq(ImageTask::getUserId, userId)
                        .orderByDesc(ImageTask::getCreateTime)));
    }

    @CacheEvict(value = "imageTask", allEntries = true)
    @Transactional
    public ImageTask create(ImageTask task) {
        taskMapper.insert(task);
        return task;
    }

    @CacheEvict(value = "imageTask", allEntries = true)
    @Transactional
    public ImageTask update(ImageTask task) {
        taskMapper.updateById(task);
        return task;
    }

    @CacheEvict(value = "imageTask", allEntries = true)
    @Transactional
    public void updateStatus(Long id, Integer status, String errorMsg) {
        ImageTask task = getById(id);
        task.setStatus(status);
        task.setErrorMsg(errorMsg);
        taskMapper.updateById(task);
    }

    @CacheEvict(value = "imageTask", allEntries = true)
    @Transactional
    public void delete(Long id) {
        taskMapper.deleteById(id);
    }

    // ========== Image Items ==========

    @Cacheable(value = "imageItems", key = "#taskId")
    public List<ImageItem> listItems(Long taskId) {
        return itemMapper.selectList(new LambdaQueryWrapper<ImageItem>().eq(ImageItem::getTaskId, taskId));
    }

    /**
     * 直连数据库读取任务下的图片明细，绕过 imageItems 缓存。
     * <p>
     * 消费者在任务收尾阶段回填业务挂载结果时必须用本方法：此时同一线程可能已缓存过
     * 尚未写入 imageUrl 的旧列表，走缓存会读到空 URL 导致「图生成了却没挂上」。
     */
    public List<ImageItem> listItemsFresh(Long taskId) {
        return itemMapper.selectList(new LambdaQueryWrapper<ImageItem>().eq(ImageItem::getTaskId, taskId));
    }

    @CacheEvict(value = "imageItems", allEntries = true)
    @Transactional
    public ImageItem createItem(ImageItem item) {
        itemMapper.insert(item);
        return item;
    }

    @CacheEvict(value = "imageItems", allEntries = true)
    @Transactional
    public ImageItem updateItem(ImageItem item) {
        itemMapper.updateById(item);
        return item;
    }

    public List<ImageTask> findPendingTasks() {
        return taskMapper.selectList(new LambdaQueryWrapper<ImageTask>().in(ImageTask::getStatus, 0, 1));
    }

    /**
     * 按业务归属查询生图任务（最新在前）
     * <p>
     * 用于异步生图场景：Agent 只持有子资产ID，需要反查该子资产的生图任务状态
     * （等待阶段判断是否失败，或排查挂载异常）。
     */
    public List<ImageTask> listByBizOwner(String bizOwnerType, Long bizOwnerId) {
        if (bizOwnerType == null || bizOwnerId == null) {
            return List.of();
        }
        return taskMapper.selectList(new LambdaQueryWrapper<ImageTask>()
                .eq(ImageTask::getBizOwnerType, bizOwnerType)
                .eq(ImageTask::getBizOwnerId, bizOwnerId)
                .orderByDesc(ImageTask::getId));
    }

    /**
     * 近期生成任务状态（资产页「生成中」展示用，与视频侧 listRecentStatuses 同构）。
     * <p>
     * 按 userId（归属锚点）+ bizOwnerType + 近 N 小时过滤，不走 projectId 过滤：
     * 历史任务 project_id 为 NULL，按项目过滤会漏；前端按 bizOwnerId 映射到当前页资产条目，
     * 跨项目任务天然不命中。状态直查库不走缓存，保证轮询能看到及时迁移。
     *
     * @param sinceHours 只查最近 N 小时创建的任务，避免全表扫描
     */
    public List<ImageTaskStatus> listRecentStatuses(Long userId, String bizOwnerType, int sinceHours) {
        LocalDateTime since = LocalDateTime.now().minusHours(sinceHours);
        LambdaQueryWrapper<ImageTask> query = new LambdaQueryWrapper<ImageTask>()
                .eq(ImageTask::getUserId, userId)
                .ge(ImageTask::getCreateTime, since)
                .orderByDesc(ImageTask::getId);
        if (StrUtil.isNotBlank(bizOwnerType)) {
            query.eq(ImageTask::getBizOwnerType, bizOwnerType);
        }
        List<ImageTask> tasks = taskMapper.selectList(query);
        if (tasks.isEmpty()) {
            return List.of();
        }

        // 批量取每个任务首个成品图片 URL（挂载依赖 items 落库，取到即视为可用）
        List<Long> taskIds = tasks.stream().map(ImageTask::getId).toList();
        Map<Long, String> imageUrlByTask = new HashMap<>();
        for (ImageItem item : itemMapper.selectList(
                new LambdaQueryWrapper<ImageItem>().in(ImageItem::getTaskId, taskIds))) {
            if (StrUtil.isNotBlank(item.getImageUrl())) {
                imageUrlByTask.putIfAbsent(item.getTaskId(), item.getImageUrl());
            }
        }

        return tasks.stream()
                .map(t -> new ImageTaskStatus(t.getTaskId(), t.getBizOwnerId(), t.getStatus(),
                        imageUrlByTask.get(t.getId()), t.getErrorMsg(), t.getCreateTime()))
                .toList();
    }

    /** 单条生成任务的轻量状态视图，供前端轮询渲染「生成中/失败/已完成」。 */
    public record ImageTaskStatus(
            String taskId,
            Long bizOwnerId,
            Integer status,
            String imageUrl,
            String errorMsg,
            LocalDateTime createTime) {
    }
}
