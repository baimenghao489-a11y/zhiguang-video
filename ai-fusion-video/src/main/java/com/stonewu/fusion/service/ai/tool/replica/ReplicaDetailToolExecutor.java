package com.stonewu.fusion.service.ai.tool.replica;

import cn.hutool.json.JSONUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stonewu.fusion.service.ai.ToolExecutionContext;
import com.stonewu.fusion.service.ai.ToolExecutor;
import com.stonewu.fusion.service.replica.ReplicaDtos.JobDetail;
import com.stonewu.fusion.service.replica.ReplicaService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/** 复刻任务详情工具（replica_detail）。 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ReplicaDetailToolExecutor implements ToolExecutor {

    private final ReplicaService replicaService;
    private final ObjectMapper objectMapper;

    @Override
    public String getToolName() {
        return "replica_detail";
    }

    @Override
    public boolean isReadOnly() {
        return true;
    }

    @Override
    public String getDisplayName() {
        return "复刻任务详情";
    }

    @Override
    public String getToolDescription() {
        return """
                查询复刻任务详情：任务状态、原蓝图、新剧本、可替换要素及其绑定情况。
                关键字段：
                - job.status：任务阶段（parsed 表示解析完成、可绑定要素；ready 表示新剧本已生成）
                - elements[]：可替换要素，含 id、type(character/scene/prop)、name(原名)、description、
                  replaceRecommended、occurrences(出现的镜头)、status(bound/kept/unbound)、
                  assetItemId(已绑定素材)、assetName(替换后名称)
                - originalBlueprint：原片蓝图（meta/beats/nodes/generationPlan）
                - adaptedBlueprint：替换后的新剧本（仅生成过新剧本时存在）
                用途：绑定要素前先读 elements 拿 elementId；判断是否已生成新剧本/已物化。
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
            JobDetail detail = replicaService.detail(replicaId, context.getUserId());
            return objectMapper.writeValueAsString(detail);
        } catch (Exception e) {
            log.error("[replica_detail] 查询失败", e);
            return error("查询失败: " + e.getMessage());
        }
    }

    private static String error(String message) {
        return JSONUtil.createObj().set("status", "error").set("message", message).toString();
    }
}
