package com.stonewu.fusion.service.project;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.stonewu.fusion.common.BusinessException;
import com.stonewu.fusion.controller.project.vo.ProjectGroupReqVO;
import com.stonewu.fusion.entity.project.Project;
import com.stonewu.fusion.entity.project.ProjectGroup;
import com.stonewu.fusion.mapper.project.ProjectGroupMapper;
import com.stonewu.fusion.mapper.project.ProjectMapper;
import com.stonewu.fusion.security.SecurityUtils;
import com.stonewu.fusion.service.project.dto.ProjectGroupOverviewVO;
import com.stonewu.fusion.service.project.dto.ProjectGroupVO;
import com.stonewu.fusion.service.team.TeamService;
import lombok.RequiredArgsConstructor;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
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
 * 项目分组服务（树形层级）
 * <p>
 * 分组只负责组织与命名，不参与授权：可见性沿用项目规则（个人归属 / 当前团队 / 团队成员的个人归属），
 * 操作分组时需要能访问该分组，移动项目时需要能访问该项目。
 */
@Service
@RequiredArgsConstructor
public class ProjectGroupService {

    private static final int OWNER_TYPE_PERSONAL = 1;
    private static final int OWNER_TYPE_TEAM = 2;

    /** 层级保护上限，避免脏数据造成死循环 */
    private static final int MAX_TREE_DEPTH = 64;

    private final ProjectGroupMapper groupMapper;
    private final ProjectMapper projectMapper;
    private final ProjectService projectService;
    private final TeamService teamService;

    /**
     * 当前用户可见的全部分组（扁平返回，前端按 parentId 组装成树）。
     * <p>
     * 同时给出直接项目数与含子孙的项目数，折叠节点时可直接显示总数。
     */
    @Cacheable(value = "projectGroup", key = "'user:' + #userId")
    public List<ProjectGroupVO> listTree(Long userId) {
        List<ProjectGroup> groups = listVisibleGroups(userId);
        if (groups.isEmpty()) {
            return List.of();
        }

        Map<Long, Integer> directCounts = countProjectsByGroup(userId);
        Map<Long, List<ProjectGroup>> childrenMap = groups.stream()
                .filter(group -> group.getParentId() != null)
                .collect(Collectors.groupingBy(ProjectGroup::getParentId));

        List<ProjectGroupVO> result = new ArrayList<>(groups.size());
        for (ProjectGroup group : groups) {
            int total = subtreeProjectCount(group.getId(), childrenMap, directCounts, new HashSet<>());
            result.add(new ProjectGroupVO(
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

    /**
     * 全部项目数与未分组项目数。
     * <p>
     * 侧边栏的树会在每页显示这两个数字，单独给一个轻量接口，
     * 免得为了两个计数去拉全量项目列表。
     */
    @Cacheable(value = "projectGroup", key = "'overview:' + #userId")
    public ProjectGroupOverviewVO overview(Long userId) {
        List<Project> projects = projectService.listAccessibleByUser(userId);
        int ungrouped = 0;
        for (Project project : projects) {
            if (project.getGroupId() == null) {
                ungrouped++;
            }
        }
        return new ProjectGroupOverviewVO(projects.size(), ungrouped);
    }

    @CacheEvict(value = "projectGroup", allEntries = true)
    @Transactional
    public ProjectGroup create(ProjectGroupReqVO req) {        Long userId = SecurityUtils.requireCurrentUserId();
        if (req.getParentId() != null && !canAccessGroup(req.getParentId(), userId)) {
            throw new BusinessException("父分组不存在或无权访问");
        }
        ProjectGroup group = ProjectGroup.builder()
                .name(req.getName().trim())
                .parentId(req.getParentId())
                .description(req.getDescription())
                .sortOrder(req.getSortOrder() == null ? 0 : req.getSortOrder())
                .build();
        applyOwnership(group, userId);
        groupMapper.insert(group);
        return group;
    }

    @CacheEvict(value = "projectGroup", allEntries = true)
    @Transactional
    public ProjectGroup update(ProjectGroupReqVO req) {
        Long userId = SecurityUtils.requireCurrentUserId();
        ProjectGroup existing = requireEditableGroup(req.getId(), userId);
        if (req.getParentId() != null) {
            if (!canAccessGroup(req.getParentId(), userId)) {
                throw new BusinessException("父分组不存在或无权访问");
            }
            ensureNoCycle(existing.getId(), req.getParentId());
        }
        groupMapper.update(null, new LambdaUpdateWrapper<ProjectGroup>()
                .eq(ProjectGroup::getId, existing.getId())
                .set(ProjectGroup::getName, req.getName().trim())
                .set(ProjectGroup::getDescription, req.getDescription())
                .set(ProjectGroup::getParentId, req.getParentId())
                .set(req.getSortOrder() != null, ProjectGroup::getSortOrder, req.getSortOrder()));
        return groupMapper.selectById(existing.getId());
    }

    /**
     * 删除分组。
     * <p>
     * 有子分组或仍有项目时不删除，避免项目被静默丢到「未分组」。
     */
    @CacheEvict(value = "projectGroup", allEntries = true)
    @Transactional
    public void delete(Long id) {
        Long userId = SecurityUtils.requireCurrentUserId();
        requireEditableGroup(id, userId);

        Long childCount = groupMapper.selectCount(new LambdaQueryWrapper<ProjectGroup>()
                .eq(ProjectGroup::getParentId, id));
        if (childCount != null && childCount > 0) {
            throw new BusinessException("该分组下还有子分组，请先移出或删除子分组");
        }
        Long projectCount = projectMapper.selectCount(new LambdaQueryWrapper<Project>()
                .eq(Project::getGroupId, id));
        if (projectCount != null && projectCount > 0) {
            throw new BusinessException("该分组下还有 " + projectCount + " 个项目，请先移出");
        }
        groupMapper.deleteById(id);
    }

    /** 把项目移动到分组；groupId 为 null 表示移出到「未分组」。 */
    @CacheEvict(value = { "project", "projectGroup" }, allEntries = true)
    @Transactional
    public void moveProject(Long projectId, Long groupId) {
        Long userId = SecurityUtils.requireCurrentUserId();
        Project project = projectService.getById(projectId);
        if (!projectService.canAccessProject(project, userId)) {
            throw new BusinessException("无权修改该项目");
        }
        if (groupId != null && !canAccessGroup(groupId, userId)) {
            throw new BusinessException("分组不存在或无权访问");
        }
        projectMapper.update(null, new LambdaUpdateWrapper<Project>()
                .eq(Project::getId, projectId)
                .set(Project::getGroupId, groupId));
    }

    public boolean canAccessGroup(Long groupId, Long userId) {
        ProjectGroup group = groupMapper.selectById(groupId);
        if (group == null) {
            return false;
        }
        if (OWNER_TYPE_PERSONAL == group.getOwnerType() && userId.equals(group.getOwnerId())) {
            return true;
        }
        Long currentTeamId = teamService.getCurrentTeamIdByUser(userId);
        if (currentTeamId == null) {
            return false;
        }
        if (OWNER_TYPE_TEAM == group.getOwnerType() && currentTeamId.equals(group.getOwnerId())) {
            return true;
        }
        return OWNER_TYPE_PERSONAL == group.getOwnerType()
                && teamService.listMemberUserIds(currentTeamId).contains(group.getOwnerId());
    }

    private ProjectGroup requireEditableGroup(Long id, Long userId) {
        if (id == null) {
            throw new BusinessException("分组ID不能为空");
        }
        ProjectGroup group = groupMapper.selectById(id);
        if (group == null) {
            throw new BusinessException("分组不存在");
        }
        if (!canAccessGroup(id, userId)) {
            throw new BusinessException("无权操作该分组");
        }
        return group;
    }

    /** 防止把分组挂到自己的子孙下面，形成环。 */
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
            ProjectGroup parent = groupMapper.selectById(cursor);
            if (parent == null) {
                return;
            }
            cursor = parent.getParentId();
            if (++depth > MAX_TREE_DEPTH) {
                throw new BusinessException("分组层级异常，请检查分组结构");
            }
        }
    }

    private List<ProjectGroup> listVisibleGroups(Long userId) {
        Long currentTeamId = teamService.getCurrentTeamIdByUser(userId);
        LambdaQueryWrapper<ProjectGroup> wrapper = new LambdaQueryWrapper<>();
        if (currentTeamId == null) {
            wrapper.eq(ProjectGroup::getOwnerType, OWNER_TYPE_PERSONAL)
                    .eq(ProjectGroup::getOwnerId, userId);
        } else {
            List<Long> memberUserIds = teamService.listMemberUserIds(currentTeamId);
            wrapper.and(outer -> outer
                    .and(teamOwned -> teamOwned
                            .eq(ProjectGroup::getOwnerType, OWNER_TYPE_TEAM)
                            .eq(ProjectGroup::getOwnerId, currentTeamId))
                    .or(personalOwned -> personalOwned
                            .eq(ProjectGroup::getOwnerType, OWNER_TYPE_PERSONAL)
                            .in(ProjectGroup::getOwnerId, memberUserIds)));
        }
        wrapper.orderByAsc(ProjectGroup::getSortOrder).orderByAsc(ProjectGroup::getId);
        return groupMapper.selectList(wrapper);
    }

    private Map<Long, Integer> countProjectsByGroup(Long userId) {
        Map<Long, Integer> counts = new HashMap<>();
        for (Project project : projectService.listAccessibleByUser(userId)) {
            if (project.getGroupId() == null) {
                continue;
            }
            counts.merge(project.getGroupId(), 1, Integer::sum);
        }
        return counts;
    }

    private int subtreeProjectCount(Long groupId,
                                    Map<Long, List<ProjectGroup>> childrenMap,
                                    Map<Long, Integer> directCounts,
                                    Set<Long> visited) {
        if (!visited.add(groupId)) {
            return 0;
        }
        int sum = directCounts.getOrDefault(groupId, 0);
        for (ProjectGroup child : childrenMap.getOrDefault(groupId, List.of())) {
            sum += subtreeProjectCount(child.getId(), childrenMap, directCounts, visited);
        }
        return sum;
    }

    private void applyOwnership(ProjectGroup group, Long userId) {
        TeamService.OwnerScope ownerScope = teamService.getRequiredCurrentOwnerScopeByUser(userId);
        group.setOwnerType(ownerScope.getOwnerType());
        group.setOwnerId(ownerScope.getOwnerId());
        if (StrUtil.isBlank(group.getName())) {
            throw new BusinessException("分组名称不能为空");
        }
    }
}
