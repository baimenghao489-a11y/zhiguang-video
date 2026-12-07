package com.stonewu.fusion.service.ai.tool.replica;

import cn.hutool.json.JSONUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stonewu.fusion.service.ai.ToolExecutionContext;
import com.stonewu.fusion.service.ai.ToolExecutor;
import com.stonewu.fusion.service.replica.ReplicaDtos.MaterializeResult;
import com.stonewu.fusion.service.replica.ReplicaService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/** 复刻物化工具（replica_materialize）。 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ReplicaMaterializeToolExecutor implements ToolExecutor {

    private final ReplicaService replicaService;
    private final ObjectMapper objectMapper;

    @Override
    public String getToolName() {
        return "replica_materialize";
    }

    @Override
    public String getDisplayName() {
        return "复刻物化为项目分镜";
    }

    @Override
    public String getToolDescription() {
        return """
                把复刻蓝图（原蓝图或新剧本）物化成项目与分镜，供后续逐镜生成视频。
                物化会创建项目、分镜集、场次与镜头条目，并把已绑定要素写入镜头的角色/道具/场景引用，
                生成视频时会自动注入对应素材做参考。
                成功后返回 projectId/storyboardId/storyboardEpisodeId/storyboardSceneId/itemCount，
                再结合 get_storyboard 拿到分镜条目 ID，逐镜调用 generate_video（传 storyboardItemId）。
                """;
    }

    @Override
    public String getParametersSchema() {
        return """
                {
                    "type": "object",
                    "properties": {
                        "replicaId": {"type": "integer", "description": "复刻任务ID"}
                    },
                    "required": ["replicaId"]
                }
                """;
    }

    @Override
    public String execute(String toolInput, ToolExecutionContext context) {
        try {
            Long replicaId = JSONUtil.parseObj(toolInput).getLong("replicaId");
            if (replicaId == null) {
                return error("缺少 replicaId");
            }
            MaterializeResult result = replicaService.materialize(replicaId, context.getUserId());
            return objectMapper.writeValueAsString(result);
        } catch (Exception e) {
            log.error("[replica_materialize] 物化失败", e);
            return error("物化失败: " + e.getMessage());
        }
    }

    private static String error(String message) {
        return JSONUtil.createObj().set("status", "error").set("message", message).toString();
    }
}
