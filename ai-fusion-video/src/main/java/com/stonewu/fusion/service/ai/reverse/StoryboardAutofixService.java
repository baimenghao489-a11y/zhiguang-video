package com.stonewu.fusion.service.ai.reverse;

import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.stonewu.fusion.common.BusinessException;
import com.stonewu.fusion.entity.ai.AiModel;
import com.stonewu.fusion.entity.storyboard.Storyboard;
import com.stonewu.fusion.entity.storyboard.StoryboardItem;
import com.stonewu.fusion.service.ai.reverse.ReverseVideoDtos.ReverseShot;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.AutofixResult;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.CheckReport;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.Issue;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.ShotCheck;
import com.stonewu.fusion.service.storyboard.StoryboardService;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 分镜缺失项自动补全服务。
 * <p>
 * 与检查器分工明确：检查器是纯规则、零成本、可随时跑；本服务只在确实存在问题时调用模型，
 * 且严格限定「只补缺失字段，不改已写内容」，避免模型把用户已经调好的措辞改掉。
 * <p>
 * 全部镜头通过检查时直接返回，不产生任何模型调用。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class StoryboardAutofixService {

    private static final String PROMPT_PATH = "prompts/reverse/storyboard-completeness.system.md";
    /**
     * 补全的输出额度。一次可能补多个镜头的提示词，单镜头约 300 字，
     * 取 16384 覆盖 30 镜头以内；超出部分由复检暴露，不做静默截断。
     */
    private static final int MAX_TOKENS = 16384;
    private static final int MAX_SHOT_COUNT = 60;

    private static final ObjectMapper JSON = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    private final StoryboardCompletenessChecker checker;
    private final ReverseModelInvoker invoker;
    private final StoryboardService storyboardService;

    /**
     * 补全尚在编辑中的镜头卡（未写库）。
     *
     * @param shots   镜头卡
     * @param modelId 用于补全的模型，为空取默认
     * @return 补全结果与复检报告
     */
    public AutofixResult fixShots(List<ReverseShot> shots, Long modelId) {
        if (shots == null || shots.isEmpty()) {
            throw new BusinessException(400, "待补全的镜头不能为空");
        }
        CheckReport before = checker.checkShots(shots);
        if (before.errorCount() == 0 && before.warnCount() == 0) {
            log.info("[StoryboardAutofix] 无需补全: shots={}", shots.size());
            return new AutofixResult(shots, before, "全部镜头已通过检查，未调用模型");
        }
        List<ReverseShot> fixed = invokeModel(shots, before, modelId).shots();
        CheckReport after = checker.checkShots(fixed);
        return new AutofixResult(fixed, after, buildNotes(before, after));
    }

    /**
     * 补全已写入分镜的镜头并写回数据库。
     * <p>
     * 刻意不加 {@code @Transactional}：模型调用可能持续数分钟，
     * 若包在事务里会长期占用数据库连接。每条 updateItem 各自独立提交，
     * 补全过程即使中途失败，已补好的镜头也不会回滚成半成品。
     *
     * @param storyboardId 分镜 ID
     * @param modelId      用于补全的模型，为空取默认
     * @return 补全结果与复检报告
     */
    public AutofixResult fixStoryboard(Long storyboardId, Long modelId) {
        Storyboard storyboard = storyboardService.getById(storyboardId);
        if (storyboard == null) {
            throw new BusinessException(404, "分镜不存在: " + storyboardId);
        }
        List<StoryboardItem> items = storyboardService.listItems(storyboardId);
        if (items == null || items.isEmpty()) {
            throw new BusinessException(400, "分镜里没有镜头，无法补全");
        }
        List<ReverseShot> shots = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            shots.add(toShot(items.get(i), i));
        }

        CheckReport before = checker.checkShots(shots);
        if (before.errorCount() == 0 && before.warnCount() == 0) {
            log.info("[StoryboardAutofix] 无需补全: storyboardId={}", storyboardId);
            return new AutofixResult(shots, checker.checkStoryboard(storyboardId),
                    "全部分镜已通过检查，未调用模型");
        }

        FixOutcome outcome = invokeModel(shots, before, modelId);
        List<ReverseShot> fixed = outcome.shots();
        for (int i = 0; i < items.size() && i < fixed.size(); i++) {
            applyToItem(items.get(i), fixed.get(i),
                    outcome.repairFields().getOrDefault(i, java.util.Set.of()));
        }
        CheckReport after = checker.checkStoryboard(storyboardId);
        log.info("[StoryboardAutofix] 补全完成: storyboardId={}, error {}→{}, warn {}→{}",
                storyboardId, before.errorCount(), after.errorCount(),
                before.warnCount(), after.warnCount());
        return new AutofixResult(fixed, after, buildNotes(before, after));
    }

    /** 一次模型补全的产出：镜头结果 + 每镜被点名「修复」（允许覆盖已写值）的字段。 */
    private record FixOutcome(List<ReverseShot> shots, Map<Integer, java.util.Set<String>> repairFields) {
    }

    private FixOutcome invokeModel(List<ReverseShot> shots, CheckReport report, Long modelId) {
        if (shots.size() > MAX_SHOT_COUNT) {
            throw new BusinessException(400,
                    "镜头数 " + shots.size() + " 超过补全上限 " + MAX_SHOT_COUNT + "，请分批处理");
        }
        AiModel model = invoker.requireChatModel(modelId);
        Map<Integer, java.util.Set<String>> repairFields = new LinkedHashMap<>();
        String payload = buildPayload(shots, report, repairFields);

        Msg systemMsg = Msg.builder()
                .role(MsgRole.SYSTEM)
                .textContent(invoker.loadPrompt(PROMPT_PATH))
                .build();
        Msg userMsg = Msg.builder()
                .role(MsgRole.USER)
                .textContent(payload)
                .build();

        String raw = invoker.call(model, List.of(systemMsg, userMsg),
                MAX_TOKENS, ReverseModelInvoker.DEFAULT_TIMEOUT);
        AutofixPayload parsed = invoker.parseJson(raw, AutofixPayload.class, "补全结果");
        if (parsed == null || parsed.shots() == null || parsed.shots().isEmpty()) {
            throw new BusinessException(502, "模型未返回补全结果，请重试");
        }
        if (parsed.shots().size() != shots.size()) {
            throw new BusinessException(502, "补全后镜头数不一致：原 " + shots.size()
                    + " 个，返回 " + parsed.shots().size() + " 个");
        }
        return new FixOutcome(parsed.shots(), repairFields);
    }

    /**
     * 组装补全请求体：原镜头 + 每镜的问题清单。
     * <p>
     * 把问题清单显式传给模型，而不是让它自己找问题，可以显著减少「顺手改写已写内容」。
     * 问题分两类：字段为空的进 {@code missingFields}（只补不改）；字段有值但检查不过的进
     * {@code repairFields}（error 级，如台词没写进提示词），同时记录到出参供写回时授权覆盖——
     * 没有这份授权，{@link #applyToItem} 的「只补空」保护会把模型的修复结果原路丢掉。
     */
    private String buildPayload(List<ReverseShot> shots, CheckReport report,
                                Map<Integer, java.util.Set<String>> repairFields) {
        Map<Integer, ShotCheck> checkByIndex = new LinkedHashMap<>();
        if (report.shots() != null) {
            for (int i = 0; i < report.shots().size(); i++) {
                checkByIndex.put(i, report.shots().get(i));
            }
        }

        List<Map<String, Object>> issueList = new ArrayList<>();
        for (int i = 0; i < shots.size(); i++) {
            ShotCheck check = checkByIndex.get(i);
            if (check == null || check.issues() == null || check.issues().isEmpty()) {
                continue;
            }
            List<String> missing = new ArrayList<>();
            List<String> repair = new ArrayList<>();
            List<String> reasons = new ArrayList<>();
            java.util.Set<String> fields = new java.util.LinkedHashSet<>();
            for (Issue issue : check.issues()) {
                boolean isRepair = StoryboardCheckDtos.SEVERITY_ERROR.equals(issue.severity())
                        && StrUtil.isNotBlank(issue.field());
                if (isRepair) {
                    if (!repair.contains(issue.field())) {
                        repair.add(issue.field());
                    }
                    fields.add(issue.field());
                } else if (!missing.contains(issue.field())) {
                    missing.add(issue.field());
                }
                reasons.add(issue.label() + "：" + issue.message() + "；建议 " + issue.suggestion());
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("index", i + 1);
            entry.put("missingFields", missing);
            entry.put("repairFields", repair);
            entry.put("reasons", reasons);
            if (!fields.isEmpty()) {
                repairFields.put(i, fields);
            }
            issueList.add(entry);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("shots", shots);
        body.put("issuesByShot", issueList);
        body.put("instruction", "missingFields 只补空缺；repairFields 是检查不过的已有字段，必须修复后"
                + "输出完整新值（以原内容为基础，只做点名要求的修复）。其余字段原样返回，数量与顺序不变");
        try {
            return JSON.writeValueAsString(body);
        } catch (Exception e) {
            throw new BusinessException(500, "序列化补全请求失败: " + e.getMessage());
        }
    }

    private String buildNotes(CheckReport before, CheckReport after) {
        if (after.errorCount() == 0 && after.warnCount() == 0) {
            return "已补全全部可自动处理项，当前无 error 与 warn";
        }
        StringBuilder notes = new StringBuilder("补全后仍有未解决项：");
        if (after.errorCount() > 0) {
            notes.append("error ").append(after.errorCount()).append(" 条，");
        }
        if (after.warnCount() > 0) {
            notes.append("warn ").append(after.warnCount()).append(" 条，");
        }
        notes.append("多为需要人工判断的内容（如听不清的台词、品类专属卖点），详见报告");
        log.info("[StoryboardAutofix] 补全前后: error {}→{}, warn {}→{}",
                before.errorCount(), after.errorCount(), before.warnCount(), after.warnCount());
        return notes.toString();
    }

    private ReverseShot toShot(StoryboardItem item, int index) {
        BigDecimal startSec = null;
        BigDecimal endSec = null;
        if (item.getDuration() != null && item.getDuration().signum() > 0) {
            startSec = BigDecimal.valueOf(index).multiply(item.getDuration());
            endSec = startSec.add(item.getDuration());
        }
        JsonNode custom = readCustom(item.getCustomData());
        return new ReverseShot(
                index + 1,
                startSec,
                endSec,
                item.getShotType(),
                item.getCameraAngle(),
                item.getCameraMovement(),
                item.getTransition(),
                item.getContent(),
                textOf(custom, "subject"),
                textOf(custom, "action"),
                textOf(custom, "context"),
                textOf(custom, "mood"),
                item.getDialogue(),
                textOf(custom, "onScreenText"),
                textOf(custom, "sellingPoint"),
                StrUtil.isNotBlank(item.getVideoPrompt()) ? item.getVideoPrompt() : item.getSceneExpectation(),
                textOf(custom, "negativePrompt"),
                item.getSound(),
                item.getFocalLength(),
                item.getCameraEquipment());
    }

    /**
     * 把补全结果写回分镜条目。
     * <p>
     * 默认只写「原值为空」的字段，避免模型返回的空值把用户已有内容清掉；
     * 例外是 {@code repairFields} 里点名的字段（error 级检查不过，如台词未写进提示词），
     * 这类字段必须允许覆盖，否则模型的修复结果会被「只补空」保护原路丢弃，
     * 复检 error 永远不变。覆盖仍要求新值非空，模型摆烂返回空值时宁可不改。
     */
    private void applyToItem(StoryboardItem item, ReverseShot shot, java.util.Set<String> repairFields) {
        if (shot == null) {
            return;
        }
        java.util.Set<String> repair = repairFields == null ? java.util.Set.of() : repairFields;
        if (StrUtil.isBlank(item.getContent()) && StrUtil.isNotBlank(shot.content())) {
            item.setContent(shot.content());
        }
        if (shouldWrite(item.getVideoPrompt(), shot.videoPrompt(), repair.contains("videoPrompt"))) {
            item.setVideoPrompt(shot.videoPrompt().trim());
        }
        if (StrUtil.isBlank(item.getShotType()) && StrUtil.isNotBlank(shot.shotType())) {
            item.setShotType(shot.shotType());
        }
        if (StrUtil.isBlank(item.getCameraAngle()) && StrUtil.isNotBlank(shot.cameraAngle())) {
            item.setCameraAngle(shot.cameraAngle());
        }
        if (StrUtil.isBlank(item.getCameraMovement()) && StrUtil.isNotBlank(shot.cameraMovement())) {
            item.setCameraMovement(shot.cameraMovement());
        }
        if (StrUtil.isBlank(item.getTransition()) && StrUtil.isNotBlank(shot.transition())) {
            item.setTransition(shot.transition());
        }
        if (StrUtil.isBlank(item.getDialogue()) && StrUtil.isNotBlank(shot.dialogue())) {
            item.setDialogue(shot.dialogue());
        }
        if (StrUtil.isBlank(item.getSound()) && StrUtil.isNotBlank(shot.sound())) {
            item.setSound(shot.sound());
        }
        if (StrUtil.isBlank(item.getFocalLength()) && StrUtil.isNotBlank(shot.focalLength())) {
            item.setFocalLength(shot.focalLength());
        }
        if (StrUtil.isBlank(item.getCameraEquipment()) && StrUtil.isNotBlank(shot.cameraEquipment())) {
            item.setCameraEquipment(shot.cameraEquipment());
        }

        Map<String, Object> custom = readCustomMap(item.getCustomData());
        boolean customChanged = false;
        customChanged |= putIfAbsent(custom, "sellingPoint", shot.sellingPoint());
        customChanged |= putIfAbsent(custom, "negativePrompt", shot.negativePrompt());
        customChanged |= putIfAbsent(custom, "subject", shot.subject());
        customChanged |= putIfAbsent(custom, "action", shot.action());
        customChanged |= putIfAbsent(custom, "context", shot.context());
        customChanged |= putIfAbsent(custom, "mood", shot.mood());
        if (customChanged) {
            try {
                item.setCustomData(JSON.writeValueAsString(custom));
            } catch (Exception e) {
                log.warn("[StoryboardAutofix] 扩展数据序列化失败: itemId={}", item.getId());
            }
        }
        storyboardService.updateItem(item);
    }

    /** 写入判定：原值为空且有新值就写；原值非空时仅在点名修复且新值不同时才覆盖。 */
    private boolean shouldWrite(String current, String updated, boolean repairAuthorized) {
        if (StrUtil.isBlank(updated)) {
            return false;
        }
        if (StrUtil.isBlank(current)) {
            return true;
        }
        return repairAuthorized && !updated.trim().equals(current.trim());
    }

    private boolean putIfAbsent(Map<String, Object> target, String key, String value) {
        if (StrUtil.isBlank(value)) {
            return false;
        }
        Object existing = target.get(key);
        if (existing != null && StrUtil.isNotBlank(String.valueOf(existing))) {
            return false;
        }
        target.put(key, value.trim());
        return true;
    }

    private Map<String, Object> readCustomMap(String customData) {
        if (StrUtil.isBlank(customData)) {
            return new LinkedHashMap<>();
        }
        try {
            JsonNode node = JSON.readTree(customData);
            @SuppressWarnings("unchecked")
            Map<String, Object> map = JSON.convertValue(node, Map.class);
            return map == null ? new LinkedHashMap<>() : new LinkedHashMap<>(map);
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private JsonNode readCustom(String customData) {
        if (StrUtil.isBlank(customData)) {
            return null;
        }
        try {
            return JSON.readTree(customData);
        } catch (Exception e) {
            return null;
        }
    }

    private String textOf(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        return node.get(field).asText();
    }

    /** 模型返回的补全结果结构。 */
    private record AutofixPayload(List<ReverseShot> shots, String notes) {
    }
}
