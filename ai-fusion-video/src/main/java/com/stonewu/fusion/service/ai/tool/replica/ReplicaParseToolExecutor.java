package com.stonewu.fusion.service.ai.tool.replica;

import cn.hutool.json.JSONUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stonewu.fusion.service.ai.ToolExecutionContext;
import com.stonewu.fusion.service.ai.ToolExecutor;
import com.stonewu.fusion.service.replica.ReplicaDtos.JobSummary;
import com.stonewu.fusion.service.replica.ReplicaService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/** 复刻任务解析工具（replica_parse）。 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ReplicaParseToolExecutor implements ToolExecutor {

    private final ReplicaService replicaService;
    private final ObjectMapper objectMapper;

    @Override
    public String getToolName() {
        return "replica_parse";
    }

    @Override
    public String getDisplayName() {
        return "解析复刻参考视频";
    }

    @Override
    public String getToolDescription() {
        return """
                对复刻任务启动参考视频解析（异步）：提取原片蓝图与可替换要素。
                调用后任务进入 parsing 状态并立即返回；需要轮询 replica_detail，直到 job.status 变为 parsed
                （成功）或 failed（失败）。只有 status=parsed 后才能绑定要素。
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
            JobSummary summary = replicaService.parse(replicaId, context.getUserId());
            return objectMapper.writeValueAsString(summary);
        } catch (Exception e) {
            log.error("[replica_parse] 解析失败", e);
            return error("解析失败: " + e.getMessage());
        }
    }

    private static String error(String message) {
        return JSONUtil.createObj().set("status", "error").set("message", message).toString();
    }
}
