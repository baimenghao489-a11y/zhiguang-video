package com.stonewu.fusion.service.ai.tool.replica;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stonewu.fusion.service.ai.ToolExecutionContext;
import com.stonewu.fusion.service.ai.ToolExecutor;
import com.stonewu.fusion.service.replica.ReplicaDtos.AdaptRequest;
import com.stonewu.fusion.service.replica.ReplicaDtos.Blueprint;
import com.stonewu.fusion.service.replica.ReplicaDtos.ElementView;
import com.stonewu.fusion.service.replica.ReplicaDtos.JobDetail;
import com.stonewu.fusion.service.replica.ReplicaService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 复刻改编工具（replica_adapt）。 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ReplicaAdaptToolExecutor implements ToolExecutor {

    private final ReplicaService replicaService;
    private final ObjectMapper objectMapper;

    @Override
    public String getToolName() {
        return "replica_adapt";
    }

    @Override
    public String getDisplayName() {
        return "生成复刻新剧本";
    }

    @Override
    public String getToolDescription() {
        return """
                按已绑定要素生成复刻新剧本（镜头顺序、时长、景别、台词保持不变，只替换角色/场景/道具名称）。
                调用前必须先完成 replica_parse 并至少绑定一个要素（replica_bind_element）。
                instruction 可写补充要求（会记录到新剧本的 adaptationNotes）。
                成功返回任务摘要（status/adaptationNotes/nodeCount 与替换明细），job.status 变为 ready。
                """;
    }

    @Override
    public String getParametersSchema() {
        return """
                {
                    "type": "object",
                    "properties": {
                        "replicaId": {"type": "integer", "description": "复刻任务ID"},
                        "modelId": {"type": "integer", "description": "生成新剧本用的模型ID（可选）"},
                        "instruction": {"type": "string", "description": "补充要求（可选），例如‘开头钩子更夸张’"}
                    },
                    "required": ["replicaId"]
                }
                """;
    }

    @Override
    public String execute(String toolInput, ToolExecutionContext context) {
        try {
            JSONObject params = JSONUtil.parseObj(toolInput);
            Long replicaId = params.getLong("replicaId");
            if (replicaId == null) {
                return error("缺少 replicaId");
            }
            AdaptRequest request = AdaptRequest.builder()
                    .modelId(params.getLong("modelId"))
                    .instruction(params.getStr("instruction"))
                    .build();
            JobDetail detail = replicaService.adapt(replicaId, request, context.getUserId());
            // 完整 JobDetail 里带原片/新片两份全量蓝图，体积很大。工具结果只需要
            // 让模型汇报「新剧本要点 + 替换明细」，返回摘要即可，避免把整本蓝图
            // 塞进 SSE 与下一轮上下文拖慢收尾。
            return objectMapper.writeValueAsString(summary(detail));
        } catch (Exception e) {
            log.error("[replica_adapt] 改编失败", e);
            return error("改编失败: " + e.getMessage());
        }
    }

    private Map<String, Object> summary(JobDetail detail) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (detail.getJob() != null) {
            result.put("replicaId", detail.getJob().getId());
            result.put("status", detail.getJob().getStatus());
            result.put("stage", detail.getJob().getStage());
            result.put("adaptedBlueprintId", detail.getJob().getCurrentBlueprintId());
        }
        Blueprint adapted = detail.getAdaptedBlueprint();
        if (adapted != null) {
            result.put("nodeCount", adapted.getNodes() == null ? 0 : adapted.getNodes().size());
            if (adapted.getMeta() != null) {
                result.put("title", adapted.getMeta().getTitle());
                result.put("summary", adapted.getMeta().getSummary());
                result.put("adaptationNotes", adapted.getMeta().getAdaptationNotes());
            }
        }
        List<Map<String, Object>> replacements = new ArrayList<>();
        if (detail.getElements() != null) {
            for (ElementView element : detail.getElements()) {
                if (!"bound".equals(element.getStatus())) continue;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("elementId", element.getId());
                item.put("elementKey", element.getElementKey());
                item.put("type", element.getType());
                item.put("name", element.getName());
                item.put("assetName", element.getAssetName());
                replacements.add(item);
            }
        }
        result.put("replacements", replacements);
        return result;
    }

    private static String error(String message) {
        return JSONUtil.createObj().set("status", "error").set("message", message).toString();
    }
}
