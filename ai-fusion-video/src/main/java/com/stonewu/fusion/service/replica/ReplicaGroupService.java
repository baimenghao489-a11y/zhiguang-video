package com.stonewu.fusion.service.replica;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.stonewu.fusion.common.BusinessException;
import com.stonewu.fusion.controller.replica.vo.ReplicaGroupReqVO;
import com.stonewu.fusion.entity.replica.ReplicaGroup;
import com.stonewu.fusion.entity.replica.ReplicaJob;
import com.stonewu.fusion.mapper.replica.ReplicaGroupMapper;
import com.stonewu.fusion.mapper.replica.ReplicaJobMapper;
import com.stonewu.fusion.security.SecurityUtils;
import com.stonewu.fusion.service.replica.dto.ReplicaGroupOverviewVO;
import com.stonewu.fusion.service.replica.dto.ReplicaGroupVO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 复刻任务分组服务（树形层级）。
 * <p>
 * 与项目分组相互独立：复刻任务归单个用户所有，分组同样按用户隔离，不涉及团队授权。
 */
@Service
@RequiredArgsConstructor
public class ReplicaGroupService {

    private static final int MAX_TREE_DEPTH = 64;

    private final ReplicaGroupMapper groupMapper;
    private final ReplicaJobMapper jobMapper;

    public List<ReplicaGroupVO> listTree(Long userId) {
        List<ReplicaGroup> groups = listGroups(userId);
        if (groups.isEmpty()) {
            return List.of();
        }

        Map<Long, Integer> directCounts = countJobsByGroup(userId);
        Map<Long, List<ReplicaGroup>> childrenMap = groups.stream()
                .filter(group -> group.getParentId() != null)
                .collect(Collectors.groupingBy(ReplicaGroup::getParentId));

        List<ReplicaGroupVO> result = new ArrayList<>(groups.size());
        for (ReplicaGroup group : groups) {
            int total = subtreeJobCount(group.getId(), childrenMap, directCounts, new HashSet<>());
            result.add(new ReplicaGroupVO(
                    group.getId(),
                    group.getParentId(),
                    group.getName(),
                    group.getDescription(),
                    group.getSortOrder(),
                    directCounts.getOrDefault(group.getId(), 0),
                    total));
        }
        return result;
    }

    public ReplicaGroupOverviewVO overview(Long userId) {
        Long total = jobMapper.selectCount(new LambdaQueryWrapper<ReplicaJob>()
                .eq(ReplicaJob::getUserId, userId));
        Long ungrouped = jobMapper.selectCount(new LambdaQueryWrapper<ReplicaJob>()
                .eq(ReplicaJob::getUserId, userId)
                .isNull(ReplicaJob::getGroupId));
        return new ReplicaGroupOverviewVO(
                total == null ? 0 : total.intValue(),
                ungrouped == null ? 0 : ungrouped.intValue());
    }

    @Transactional
    public ReplicaGroup create(ReplicaGroupReqVO req) {
        Long userId = SecurityUtils.requireCurrentUserId();
        if (req.getParentId() != null && !canAccessGroup(req.getParentId(), userId)) {
            throw new BusinessException("父分组不存在或无权访问");
        }
        String name = StrUtil.trimToNull(req.getName());
        if (name == null) {
            throw new BusinessException("分组名称不能为空");
        }
        ReplicaGroup group = ReplicaGroup.builder()
                .userId(userId)
                .name(name)
                .parentId(req.getParentId())
                .description(req.getDescription())
                .sortOrder(req.getSortOrder() == null ? 0 : req.getSortOrder())
                .build();
        groupMapper.insert(group);
        return group;
    }

    @Transactional
    public ReplicaGroup update(ReplicaGroupReqVO req) {
        Long userId = SecurityUtils.requireCurrentUserId();
        ReplicaGroup existing = requireEditableGroup(req.getId(), userId);
        if (req.getParentId() != null) {
            if (!canAccessGroup(req.getParentId(), userId)) {
                throw new BusinessException("父分组不存在或无权访问");
            }
            ensureNoCycle(existing.getId(), req.getParentId());
        }
        groupMapper.update(null, new LambdaUpdateWrapper<ReplicaGroup>()
                .eq(ReplicaGroup::getId, existing.getId())
                .set(ReplicaGroup::getName, StrUtil.trimToNull(req.getName()))
                .set(ReplicaGroup::getDescription, req.getDescription())
                .set(ReplicaGroup::getParentId, req.getParentId())
                .set(req.getSortOrder() != null, ReplicaGroup::getSortOrder, req.getSortOrder()));
        return groupMapper.selectById(existing.getId());
    }

    @Transactional
    public void delete(Long id) {
        Long userId = SecurityUtils.requireCurrentUserId();
        requireEditableGroup(id, userId);

        Long childCount = groupMapper.selectCount(new LambdaQueryWrapper<ReplicaGroup>()
                .eq(ReplicaGroup::getParentId, id));
        if (childCount != null && childCount > 0) {
            throw new BusinessException("该分组下还有子分组，请先移出或删除子分组");
        }
        Long jobCount = jobMapper.selectCount(new LambdaQueryWrapper<ReplicaJob>()
                .eq(ReplicaJob::getGroupId, id));
        if (jobCount != null && jobCount > 0) {
            throw new BusinessException("该分组下还有 " + jobCount + " 个复刻任务，请先移出");
        }
        groupMapper.deleteById(id);
    }

    public boolean canAccessGroup(Long groupId, Long userId) {
        ReplicaGroup group = groupMapper.selectById(groupId);
        return group != null && userId != null && userId.equals(group.getUserId());
    }

    private ReplicaGroup requireEditableGroup(Long id, Long userId) {
        if (id == null) {
            throw new BusinessException("分组ID不能为空");
        }
        ReplicaGroup group = groupMapper.selectById(id);
        if (group == null) {
            throw new BusinessException("分组不存在");
        }
        if (!canAccessGroup(id, userId)) {
            throw new BusinessException("无权操作该分组");
        }
        return group;
    }

    private void ensureNoCycle(Long groupId, Long newParentId) {
        if (groupId.equals(newParentId)) {
            throw new BusinessException("不能把分组移动到自身下面");
        }
        Long cursor = newParentId;
        int depth = 0;
        while (cursor != null) {
            if (cursor.equals(groupId)) {
                throw new BusinessException("不能把分组移动到自己的子分组下");
            }
            ReplicaGroup parent = groupMapper.selectById(cursor);
            if (parent == null) {
                return;
            }
            cursor = parent.getParentId();
            if (++depth > MAX_TREE_DEPTH) {
                throw new BusinessException("分组层级异常，请检查分组结构");
            }
        }
    }

    private List<ReplicaGroup> listGroups(Long userId) {
        return groupMapper.selectList(new LambdaQueryWrapper<ReplicaGroup>()
                .eq(ReplicaGroup::getUserId, userId)
                .orderByAsc(ReplicaGroup::getSortOrder)
                .orderByAsc(ReplicaGroup::getId));
    }

    private Map<Long, Integer> countJobsByGroup(Long userId) {
        Map<Long, Integer> counts = new HashMap<>();
        for (ReplicaJob job : jobMapper.selectList(new LambdaQueryWrapper<ReplicaJob>()
                .eq(ReplicaJob::getUserId, userId))) {
            if (job.getGroupId() == null) {
                continue;
            }
            counts.merge(job.getGroupId(), 1, Integer::sum);
        }
        return counts;
    }

    private int subtreeJobCount(Long groupId,
                                Map<Long, List<ReplicaGroup>> childrenMap,
                                Map<Long, Integer> directCounts,
                                Set<Long> visited) {
        if (!visited.add(groupId)) {
            return 0;
        }
        int sum = directCounts.getOrDefault(groupId, 0);
        for (ReplicaGroup child : childrenMap.getOrDefault(groupId, List.of())) {
            sum += subtreeJobCount(child.getId(), childrenMap, directCounts, visited);
        }
        return sum;
    }
}
