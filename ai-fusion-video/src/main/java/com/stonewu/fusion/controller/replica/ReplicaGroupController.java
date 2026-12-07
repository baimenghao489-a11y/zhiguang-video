package com.stonewu.fusion.controller.replica;

import com.stonewu.fusion.common.CommonResult;
import com.stonewu.fusion.controller.replica.vo.ReplicaGroupReqVO;
import com.stonewu.fusion.entity.replica.ReplicaGroup;
import com.stonewu.fusion.security.SecurityUtils;
import com.stonewu.fusion.service.replica.ReplicaGroupService;
import com.stonewu.fusion.service.replica.dto.ReplicaGroupOverviewVO;
import com.stonewu.fusion.service.replica.dto.ReplicaGroupVO;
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
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 复刻分组 Controller（树形层级，名称由用户自定义）。
 */
@Tag(name = "复刻分组管理")
@RestController
@RequestMapping("/api/replica/group")
@RequiredArgsConstructor
public class ReplicaGroupController {

    private final ReplicaGroupService replicaGroupService;

    @Operation(summary = "获取复刻分组树（扁平返回，前端按 parentId 组装）")
    @GetMapping("/tree")
    public CommonResult<List<ReplicaGroupVO>> tree() {
        return CommonResult.success(replicaGroupService.listTree(SecurityUtils.requireCurrentUserId()));
    }

    @Operation(summary = "全部复刻任务数与未分组任务数")
    @GetMapping("/overview")
    public CommonResult<ReplicaGroupOverviewVO> overview() {
        return CommonResult.success(replicaGroupService.overview(SecurityUtils.requireCurrentUserId()));
    }

    @Operation(summary = "创建复刻分组")
    @PostMapping
    public CommonResult<ReplicaGroup> create(@Valid @RequestBody ReplicaGroupReqVO reqVO) {
        return CommonResult.success(replicaGroupService.create(reqVO));
    }

    @Operation(summary = "更新复刻分组（重命名、调整上级、排序）")
    @PutMapping
    public CommonResult<ReplicaGroup> update(@Valid @RequestBody ReplicaGroupReqVO reqVO) {
        return CommonResult.success(replicaGroupService.update(reqVO));
    }

    @Operation(summary = "删除复刻分组；有子分组或任务时拒绝")
    @DeleteMapping("/{id}")
    public CommonResult<Void> delete(@PathVariable Long id) {
        replicaGroupService.delete(id);
        return CommonResult.success(null);
    }
}
