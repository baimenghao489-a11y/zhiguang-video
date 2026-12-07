package com.stonewu.fusion.controller.project;

import com.stonewu.fusion.common.CommonResult;
import com.stonewu.fusion.controller.project.vo.ProjectGroupReqVO;
import com.stonewu.fusion.entity.project.ProjectGroup;
import com.stonewu.fusion.security.SecurityUtils;
import com.stonewu.fusion.service.project.ProjectGroupService;
import com.stonewu.fusion.service.project.dto.ProjectGroupOverviewVO;
import com.stonewu.fusion.service.project.dto.ProjectGroupVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 项目分组 Controller（树形层级，名称由用户自定义）
 */
@Tag(name = "项目分组管理")
@RestController
@RequestMapping("/api/project/group")
@RequiredArgsConstructor
public class ProjectGroupController {

    private final ProjectGroupService projectGroupService;

    @Operation(summary = "获取分组树（扁平返回，前端按 parentId 组装）")
    @GetMapping("/tree")
    public CommonResult<List<ProjectGroupVO>> tree() {
        return CommonResult.success(projectGroupService.listTree(SecurityUtils.requireCurrentUserId()));
    }

    @Operation(summary = "全部项目数与未分组项目数")
    @GetMapping("/overview")
    public CommonResult<ProjectGroupOverviewVO> overview() {
        return CommonResult.success(projectGroupService.overview(SecurityUtils.requireCurrentUserId()));
    }

    @Operation(summary = "创建分组")
    @PostMapping
    public CommonResult<ProjectGroup> create(@Valid @RequestBody ProjectGroupReqVO reqVO) {
        return CommonResult.success(projectGroupService.create(reqVO));
    }

    @Operation(summary = "更新分组（重命名、调整上级、排序）")
    @PutMapping
    public CommonResult<ProjectGroup> update(@Valid @RequestBody ProjectGroupReqVO reqVO) {
        return CommonResult.success(projectGroupService.update(reqVO));
    }

    @Operation(summary = "删除分组；有子分组或项目时拒绝")
    @DeleteMapping("/{id}")
    public CommonResult<Void> delete(@PathVariable Long id) {
        projectGroupService.delete(id);
        return CommonResult.success(null);
    }

    @Operation(summary = "把项目移动到分组；groupId 为空表示移出到未分组")
    @PutMapping("/move")
    public CommonResult<Void> moveProject(@RequestParam Long projectId,
                                          @RequestParam(required = false) Long groupId) {
        projectGroupService.moveProject(projectId, groupId);
        return CommonResult.success(null);
    }
}
