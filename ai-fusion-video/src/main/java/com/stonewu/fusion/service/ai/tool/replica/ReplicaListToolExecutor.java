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

import java.util.List;

/** 复刻任务列表工具（replica_list）。 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ReplicaListToolExecutor implements ToolExecutor {

    private final ReplicaService replicaService;
    private final ObjectMapper objectMapper;

    @Override
    public String getToolName() {
        return "replica_list";
    }

    @Override
    public boolean isReadOnly() {
        return true;
    }

    @Override
    public String getDisplayName() {
        return "复刻任务列表";
    }

    @Override
    public String getToolDescription() {
        return """
                列出当前用户的参考视频复刻任务，用于在对话中定位要修改的任务。
                返回数组，每个元素的 id 字段就是 replicaId，后续调用 replica_detail 需要它。
                status 取值：draft/parsing/parsed/adapting/ready/materializing/materialized/failed；
                projectId 非空表示已物化为项目分镜，不能再改要素。
                """;
    }

    @Override
    public String getParametersSchema() {
        return "{\"type\":\"object\",\"properties\":{},\"required\":[]}";
    }

    @Override
    public String execute(String toolInput, ToolExecutionContext context) {
        try {
            List<JobSummary> jobs = replicaService.list(context.getUserId());
            return objectMapper.writeValueAsString(jobs);
        } catch (Exception e) {
            log.error("[replica_list] 查询失败", e);
            return error("查询失败: " + e.getMessage());
        }
    }

    private static String error(String message) {
        return JSONUtil.createObj().set("status", "error").set("message", message).toString();
    }
}
