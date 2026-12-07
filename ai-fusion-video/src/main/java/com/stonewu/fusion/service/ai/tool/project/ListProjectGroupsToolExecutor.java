package com.stonewu.fusion.service.ai.tool.project;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONUtil;
import com.stonewu.fusion.service.ai.ToolExecutionContext;
import com.stonewu.fusion.service.ai.ToolExecutor;
import com.stonewu.fusion.service.project.ProjectGroupService;
import com.stonewu.fusion.service.project.dto.ProjectGroupVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 列出项目分组工具（list_project_groups）
 * <p>
 * 供助手在创建项目前把分组摆给用户选择。分组是用户自定义的层级，
 * 助手不应该替用户决定归属，因此这里只提供事实，不做默认。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ListProjectGroupsToolExecutor implements ToolExecutor {

    private final ProjectGroupService projectGroupService;

    @Override
    public String getToolName() {
        return "list_project_groups";
    }

    @Override
    public boolean isReadOnly() {
        return true;
    }

    @Override
    public String getDisplayName() {
        return "列出项目分组";
    }

    @Override
    public String getToolDescription() {
        return """
                列出用户能访问的项目分组（用户自定义的品类/系列层级），含每个分组的完整路径与项目数量。
                创建项目前先调用此工具，把分组列给用户选择归属；用户明确选择后再创建。
                """;
    }

    @Override
    public String getParametersSchema() {
        return """
                {
                    "type": "object",
                    "properties": {},
                    "required": []
                }
                """;
    }

    @Override
    public String execute(String toolInput, ToolExecutionContext context) {
        try {
            List<ProjectGroupVO> groups = projectGroupService.listTree(context.getUserId());
            Map<Long, ProjectGroupVO> byId = new HashMap<>();
            groups.forEach(group -> byId.put(group.id(), group));

            JSONArray array = new JSONArray();
            for (ProjectGroupVO group : groups) {
                array.add(JSONUtil.createObj()
                        .set("groupId", group.id())
                        .set("name", group.name())
                        .set("parentId", group.parentId())
                        .set("path", buildPath(group, byId))
                        .set("projectCount", group.projectCount())
                        .set("totalProjectCount", group.totalProjectCount()));
            }

            return JSONUtil.createObj()
                    .set("count", groups.size())
                    .set("groups", array)
                    .toString();
        } catch (Exception e) {
            log.error("列出项目分组失败", e);
            return JSONUtil.createObj()
                    .set("status", "error")
                    .set("message", "查询失败: " + e.getMessage())
                    .toString();
        }
    }

    /** 拼出「上级 / 下级」路径，便于助手用自然语言表达层级关系。 */
    private String buildPath(ProjectGroupVO group, Map<Long, ProjectGroupVO> byId) {
        StringBuilder path = new StringBuilder(group.name());
        Long cursor = group.parentId();
        int depth = 0;
        while (cursor != null && depth++ < 64) {
            ProjectGroupVO parent = byId.get(cursor);
            if (parent == null) {
                break;
            }
            path.insert(0, parent.name() + " / ");
            cursor = parent.parentId();
        }
        return path.toString();
    }
}
