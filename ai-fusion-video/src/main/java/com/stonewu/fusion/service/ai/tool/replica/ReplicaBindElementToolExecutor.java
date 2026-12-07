package com.stonewu.fusion.service.ai.tool.replica;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stonewu.fusion.service.ai.ToolExecutionContext;
import com.stonewu.fusion.service.ai.ToolExecutor;
import com.stonewu.fusion.service.replica.ReplicaDtos.BindElementRequest;
import com.stonewu.fusion.service.replica.ReplicaDtos.ElementView;
import com.stonewu.fusion.service.replica.ReplicaService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/** 复刻要素绑定工具（replica_bind_element）。 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ReplicaBindElementToolExecutor implements ToolExecutor {

    private final ReplicaService replicaService;
    private final ObjectMapper objectMapper;

    @Override
    public String getToolName() {
        return "replica_bind_element";
    }

    @Override
    public String getDisplayName() {
        return "绑定复刻要素素材";
    }

    @Override
    public String getToolDescription() {
        return """
                把复刻要素绑定到自有素材（换主体/换产品/换场景）。
                要素从 replica_detail 的 elements[] 里取（elementId 与 type）。
                用法：
                - 替换：status="bound"，并传 assetItemId（素材形象图片ID，从 list_project_assets 或
                  query_asset_items 查）；可选 name 指定替换后的主体名（不传则用素材名）。
                - 保留原要素：status="kept"。
                - 解绑：status="unbound"。
                绑定后会立刻让旧新剧本失效；需要再调 replica_adapt 重新生成新剧本。
                """;
    }

    @Override
    public String getParametersSchema() {
        return """
                {
                    "type": "object",
                    "properties": {
                        "replicaId": {"type": "integer", "description": "复刻任务ID"},
                        "elementId": {"type": "integer", "description": "要素ID（来自 replica_detail.elements[].id）"},
                        "status": {"type": "string", "enum": ["bound", "kept", "unbound"], "description": "绑定状态"},
                        "assetId": {"type": "integer", "description": "资产ID（可选）"},
                        "assetItemId": {"type": "integer", "description": "资产形象条目ID（bound 时必填）"},
                        "name": {"type": "string", "description": "替换后的主体名（可选）"},
                        "description": {"type": "string", "description": "替换后的要素描述（可选）"},
                        "bindingNote": {"type": "string", "description": "绑定备注（可选）"}
                    },
                    "required": ["replicaId", "elementId", "status"]
                }
                """;
    }

    @Override
    public String execute(String toolInput, ToolExecutionContext context) {
        try {
            JSONObject params = JSONUtil.parseObj(toolInput);
            Long replicaId = params.getLong("replicaId");
            Long elementId = params.getLong("elementId");
            if (replicaId == null || elementId == null) {
                return error("缺少 replicaId 或 elementId");
            }
            BindElementRequest request = BindElementRequest.builder()
                    .status(params.getStr("status"))
                    .assetId(params.getLong("assetId"))
                    .assetItemId(params.getLong("assetItemId"))
                    .name(params.getStr("name"))
                    .description(params.getStr("description"))
                    .bindingNote(params.getStr("bindingNote"))
                    .build();
            ElementView view = replicaService.bindElement(replicaId, elementId, request, context.getUserId());
            return objectMapper.writeValueAsString(view);
        } catch (Exception e) {
            log.error("[replica_bind_element] 绑定失败", e);
            return error("绑定失败: " + e.getMessage());
        }
    }

    private static String error(String message) {
        return JSONUtil.createObj().set("status", "error").set("message", message).toString();
    }
}
