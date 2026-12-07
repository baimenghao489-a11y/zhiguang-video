package com.stonewu.fusion.service.ai.tool.storyboard;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.stonewu.fusion.entity.storyboard.Storyboard;
import com.stonewu.fusion.service.ai.ToolExecutionContext;
import com.stonewu.fusion.service.ai.ToolExecutor;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.CheckReport;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.Issue;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.ShotCheck;
import com.stonewu.fusion.service.ai.reverse.StoryboardCompletenessChecker;
import com.stonewu.fusion.service.ai.tool.ToolResourceAccessGuard;
import com.stonewu.fusion.service.project.ProjectService;
import com.stonewu.fusion.service.project.dto.ProjectWorkspaceOverview;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 分镜完整性检查工具（check_storyboard_completeness）。
 * <p>
 * 生成或修改分镜之后必须调用本工具，把缺失项一次性暴露给用户，
 * 避免「生成完看起来没问题、生成视频才发现没台词」这类需要反复沟通的返工。
 * 纯规则执行，不产生模型调用。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class CheckStoryboardCompletenessToolExecutor implements ToolExecutor {

    /** 单次返回的问题条数上限，避免 60 个镜头的问题刷满上下文。 */
    private static final int MAX_ISSUE_ITEMS = 30;

    private final StoryboardCompletenessChecker checker;
    private final ProjectService projectService;
    private final ToolResourceAccessGuard accessGuard;

    @Override
    public String getToolName() {
        return "check_storyboard_completeness";
    }

    @Override
    public boolean isReadOnly() {
        return true;
    }

    @Override
    public String getDisplayName() {
        return "检查分镜完整性";
    }

    @Override
    public String getToolDescription() {
        return """
                检查分镜的完整性，逐镜头列出缺失或不合格的细节项，返回 error / warn / info 三级问题。

                必须在以下场景调用：
                - 生成剧本、生成分镜、反推视频、批量修改分镜之后，作为交付前的自检
                - 批量生成视频之前

                重点关注两类 error（会直接导致成片错误）：
                1. 分镜有台词（dialogue）但视频提示词（videoPrompt）里没写台词原文
                   → 视频模型只会动画嘴型、不发声，这是最常见的问题
                2. 视频提示词要求说话但台词为空 → 模型会随机发挥

                检查是纯规则计算，可反复调用、不消耗模型额度。
                拿到结果后应主动向用户列出 error 项和修复建议，不要只说"检查通过"。
                """;
    }

    @Override
    public String getParametersSchema() {
        return """
                {
                    "type": "object",
                    "properties": {
                        "storyboardId": {
                            "type": "integer",
                            "description": "分镜ID；与 projectId 二选一"
                        },
                        "projectId": {
                            "type": "integer",
                            "description": "项目ID，用于自动定位该项目的主分镜"
                        }
                    }
                }
                """;
    }

    @Override
    public String execute(String toolInput, ToolExecutionContext context) {
        try {
            JSONObject params = JSONUtil.parseObj(toolInput);
            Long storyboardId = params.getLong("storyboardId");
            if (storyboardId == null) {
                Long projectId = params.getLong("projectId");
                if (projectId == null) {
                    return error("缺少 storyboardId 或 projectId");
                }
                ProjectWorkspaceOverview overview = projectService.getWorkspaceOverview(projectId);
                if (overview == null || overview.storyboard() == null) {
                    return error("该项目还没有分镜");
                }
                storyboardId = overview.storyboard().getId();
            }
            Storyboard storyboard = accessGuard.requireStoryboard(storyboardId, context.getUserId());
            if (storyboard == null) {
                return error("无权访问该分镜或分镜不存在: " + storyboardId);
            }

            CheckReport report = checker.checkStoryboard(storyboardId);
            return toJson(report).toString();
        } catch (Exception e) {
            log.warn("[CheckStoryboard] 检查失败", e);
            return error("检查失败: " + e.getMessage());
        }
    }

    private JSONObject toJson(CheckReport report) {
        JSONObject result = JSONUtil.createObj()
                .set("status", "ok")
                .set("storyboardId", report.storyboardId())
                .set("totalShots", report.totalShots())
                .set("passShots", report.passShots())
                .set("errorCount", report.errorCount())
                .set("warnCount", report.warnCount())
                .set("infoCount", report.infoCount())
                .set("readyForVideoGeneration", report.readyForGeneration())
                .set("conclusion", buildConclusion(report));

        JSONArray shots = new JSONArray();
        int emitted = 0;
        for (ShotCheck shot : report.shots()) {
            if (shot.issues() == null || shot.issues().isEmpty()) {
                continue;
            }
            if (emitted >= MAX_ISSUE_ITEMS) {
                break;
            }
            JSONArray issues = new JSONArray();
            for (Issue issue : shot.issues()) {
                issues.add(JSONUtil.createObj()
                        .set("field", issue.field())
                        .set("label", issue.label())
                        .set("severity", issue.severity())
                        .set("message", issue.message())
                        .set("suggestion", issue.suggestion()));
            }
            shots.add(JSONUtil.createObj()
                    .set("shotNumber", shot.shotNumber())
                    .set("summary", shot.summary())
                    .set("issues", issues));
            emitted++;
        }
        result.set("problemShots", shots);

        if (report.globalIssues() != null && !report.globalIssues().isEmpty()) {
            JSONArray global = new JSONArray();
            for (Issue issue : report.globalIssues()) {
                global.add(JSONUtil.createObj()
                        .set("field", issue.field())
                        .set("severity", issue.severity())
                        .set("message", issue.message()));
            }
            result.set("globalIssues", global);
        }
        return result;
    }

    private String buildConclusion(CheckReport report) {
        if (report.totalShots() == 0) {
            return "分镜为空，没有任何镜头";
        }
        if (report.errorCount() == 0 && report.warnCount() == 0) {
            return "全部 " + report.totalShots() + " 个镜头通过检查，可以直接生成视频";
        }
        StringBuilder text = new StringBuilder();
        text.append("共 ").append(report.totalShots()).append(" 个镜头，")
                .append(report.passShots()).append(" 个无阻塞问题；");
        if (report.errorCount() > 0) {
            text.append("error ").append(report.errorCount()).append(" 条（必须修复）、");
        }
        if (report.warnCount() > 0) {
            text.append("warn ").append(report.warnCount()).append(" 条、");
        }
        if (report.infoCount() > 0) {
            text.append("info ").append(report.infoCount()).append(" 条、");
        }
        text.setLength(text.length() - 1);
        text.append("。");
        if (!report.readyForGeneration()) {
            text.append("当前不建议直接生成视频，先修 error 项。");
        }
        return text.toString();
    }

    private String error(String message) {
        return JSONUtil.createObj().set("status", "error").set("message", message).toString();
    }
}
