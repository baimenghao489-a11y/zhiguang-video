package com.stonewu.fusion.service.replica;

import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.stonewu.fusion.entity.replica.ReplicaJob;
import com.stonewu.fusion.service.ai.DialogueTextSupport;
import com.stonewu.fusion.service.ai.reverse.ReferenceVideoReverseService;
import com.stonewu.fusion.service.ai.reverse.ReverseVideoDtos;
import com.stonewu.fusion.service.replica.ReplicaDtos.Beat;
import com.stonewu.fusion.service.replica.ReplicaDtos.Blueprint;
import com.stonewu.fusion.service.replica.ReplicaDtos.BlueprintDraft;
import com.stonewu.fusion.service.replica.ReplicaDtos.Dialogue;
import com.stonewu.fusion.service.replica.ReplicaDtos.ElementDraft;
import com.stonewu.fusion.service.replica.ReplicaDtos.Generation;
import com.stonewu.fusion.service.replica.ReplicaDtos.GenerationPlan;
import com.stonewu.fusion.service.replica.ReplicaDtos.GenerationUnit;
import com.stonewu.fusion.service.replica.ReplicaDtos.Meta;
import com.stonewu.fusion.service.replica.ReplicaDtos.Node;
import com.stonewu.fusion.service.replica.ReplicaDtos.ShotLanguage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** 把参考视频解析成高层复刻蓝图，并抽取可替换要素。 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ReplicaAnalysisService {

    private static final String BLUEPRINT_PROMPT_PATH = "prompts/replica/replica-blueprint.system.md";
    private static final String ADAPT_PROMPT_PATH = "prompts/replica/replica-adapt.system.md";
    private static final String CHAT_PROMPT_PATH = "prompts/replica/replica-chat.system.md";
    private static final int MAX_UNIT_SECONDS = 30;
    private static final String DEFAULT_RESOLUTION = "1080p";
    private static final ObjectMapper JSON = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            // 与反推解析保持一致：模型输出中的原始换行/控制字符按字面值解析，避免解析失败。
            .enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS)
            .build();

    private final ReferenceVideoReverseService reverseService;

    public record AnalysisResult(Blueprint blueprint, List<ElementDraft> elements,
                                 BigDecimal totalDurationSec, String summary, String checksum) {
    }

    public AnalysisResult analyze(ReplicaJob job, Consumer<ReverseVideoDtos.ReverseProgress> progressListener) {
        Consumer<ReverseVideoDtos.ReverseProgress> progress =
                progressListener == null ? p -> { } : progressListener;
        progress.accept(new ReverseVideoDtos.ReverseProgress("准备参考视频", 5, null, 0));
        ReverseVideoDtos.ReverseRequest request = new ReverseVideoDtos.ReverseRequest(
                job.getModelId(), job.getSourceVideoUrl(), job.getProjectName(), job.getCategory(),
                job.getPlatform(), job.getExtraRequirement(), null, null, job.getGroupId(),
                job.getProjectType(), job.getAspectRatio(), job.getArtStyle());
        ReverseVideoDtos.ReverseResult reverse = reverseService.reverseStreaming(
                request, job.getUserId(), progress);
        if (reverse == null || reverse.shots() == null || reverse.shots().isEmpty()) {
            throw new IllegalStateException("模型未返回有效镜头");
        }
        progress.accept(new ReverseVideoDtos.ReverseProgress("整理复刻蓝图", 96, null, 0));
        BlueprintDraft draft = extractDraft(job, reverse);
        BigDecimal total = resolveTotalDuration(reverse);
        List<Node> nodes = buildNodes(job, reverse.shots(), draft);
        if (total.signum() <= 0 && !nodes.isEmpty()) {
            // 模型没给整片时长时，退回最后一个镜头的结束时间，避免进度/分段判断失真
            total = nodes.get(nodes.size() - 1).getEndSec();
        }
        List<Beat> beats = buildBeats(draft, reverse.shots(), nodes);
        List<ElementDraft> elements = buildElements(draft, reverse.shots());
        applyElementRefs(nodes, elements);
        GenerationPlan plan = buildPlan(nodes);
        Meta meta = Meta.builder()
                .title(StrUtil.blankToDefault(job.getProjectName(), reverse.projectName()))
                .summary(StrUtil.blankToDefault(
                        draft != null && draft.getMeta() != null ? draft.getMeta().getSummary() : null,
                        reverse.videoSummary()))
                .structurePattern(draft != null && draft.getMeta() != null
                        ? draft.getMeta().getStructurePattern() : null)
                .category(StrUtil.blankToDefault(job.getCategory(), reverse.category()))
                .sourceVideoUrl(job.getSourceVideoUrl())
                .totalDurationSec(total)
                .build();
        Blueprint blueprint = Blueprint.builder()
                .schemaVersion(1).meta(meta).beats(beats).nodes(nodes).generationPlan(plan).build();
        String checksum = checksum(nodes);
        log.info("[ReplicaAnalysis] 蓝图完成: replicaId={}, nodes={}, elements={}, units={}, duration={}",
                job.getId(), nodes.size(), elements.size(),
                plan.getUnits() == null ? 0 : plan.getUnits().size(), total);
        return new AnalysisResult(blueprint, elements, total, meta.getSummary(), checksum);
    }

    /** 第二次模型调用：把镜头卡压缩成结构 + 可替换要素；失败时退回启发式结果。 */
    private BlueprintDraft extractDraft(ReplicaJob job, ReverseVideoDtos.ReverseResult reverse) {
        try {
            String prompt = loadBlueprintPrompt();
            String shotsJson = JSON.writeValueAsString(reverse.shots());
            String raw = reverseService.callTextModel(job.getModelId(), prompt, "镜头卡 JSON:\n" + shotsJson);
            String json = extractJsonObject(raw);
            if (StrUtil.isBlank(json)) {
                log.warn("[ReplicaAnalysis] 蓝图模型未返回 JSON，使用启发式结果: replicaId={}", job.getId());
                return null;
            }
            BlueprintDraft draft = JSON.readValue(json, BlueprintDraft.class);
            return sanitizeDraft(draft, reverse.shots());
        } catch (Exception e) {
            log.warn("[ReplicaAnalysis] 蓝图压缩失败，使用启发式结果: replicaId={}, reason={}",
                    job.getId(), e.getMessage());
            return null;
        }
    }

    private String loadBlueprintPrompt() throws IOException {
        ClassPathResource resource = new ClassPathResource(BLUEPRINT_PROMPT_PATH);
        try (var in = resource.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private String loadAdaptPrompt() throws IOException {
        ClassPathResource resource = new ClassPathResource(ADAPT_PROMPT_PATH);
        try (var in = resource.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private String loadPrompt(String path) throws IOException {
        ClassPathResource resource = new ClassPathResource(path);
        try (var in = resource.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * 判断用户消息是「改写剧本」还是「闲聊/提问」，供对话入口做轻重分流。
     * <p>
     * 用关键词快判，返回 {@code "chat"} 或 {@code "rewrite"}。不为分类再额外发一次
     * 模型请求：推理模型一次往返就要几十秒，先分类再回答的两连击正是用户体感上
     * 「卡几分钟」的根因，词表秒判能省掉一整轮模型调用。
     */
    public String classifyIntent(ReplicaJob job, String instruction) {
        if (job == null || StrUtil.isBlank(instruction)) {
            return "chat";
        }
        return looksLikeRewrite(instruction) ? "rewrite" : "chat";
    }

    /**
     * 改写意图命中词表：出现任一改写/替换类动词即走改写分支。
     * <p>
     * 「换」「改」是主锚点，覆盖「换成/换成/改成/改为/修改/改写」等绝大多数改写说法；
     * 「替换」「调整」「重写」补充更正式的说法。其余（纯提问、闲聊）落 chat。
     */
    private static final List<String> REWRITE_MARKERS = List.of("换", "改", "替换", "调整", "重写");

    private static boolean looksLikeRewrite(String instruction) {
        String text = StrUtil.trimToEmpty(instruction);
        for (String marker : REWRITE_MARKERS) {
            if (text.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 轻量对话：只回答/追问，不读蓝图、不产出 JSON、不落库。
     * 用于「闲聊/澄清」阶段的快速回复，避免一句「你好」触发全量蓝图改写。
     * <p>
     * 返回最终回复全文；正文与思考增量通过回调实时吐出，供对话 SSE 逐字展示。
     */
    public String chatStream(ReplicaJob job, String instruction, List<String> imageUrls,
                             String scriptContext,
                             java.util.function.Consumer<String> textDelta,
                             java.util.function.Consumer<String> thinkingDelta) {
        if (job == null || StrUtil.isBlank(instruction)) {
            return null;
        }
        try {
            String prompt = loadPrompt(CHAT_PROMPT_PATH);
            // 把当前复刻剧本摘要注入上下文，让模型能针对实际镜头/要素回答问题，
            // 而不是对着一个空泛的“复刻助手”身份瞎答。
            String userText = StrUtil.isBlank(scriptContext)
                    ? instruction
                    : "当前复刻剧本如下：\n" + scriptContext + "\n\n用户消息：\n" + instruction;
            ReferenceVideoReverseService.StreamedText streamed = reverseService.streamTextModel(
                    job.getModelId(), prompt, userText, imageUrls, textDelta, thinkingDelta);
            return streamed.text();
        } catch (Exception e) {
            log.warn("[ReplicaAnalysis] 轻量对话失败: replicaId={}, reason={}",
                    job.getId(), e.getMessage());
            return null;
        }
    }

    /**
     * 按用户指令对蓝图做一次「只改文字、不动结构」的语义改写。
     * <p>
     * 模型输出 {@link ReplicaDtos.TextRewrite}，调用方按 nodeKey/unitKey/beat.id 回填；
     * 任何异常或空结果都返回 null，由调用方退回机械替换，保证流程不中断。
     */
    public ReplicaDtos.TextRewrite rewriteAdaptedText(ReplicaJob job, ReplicaDtos.Blueprint original,
                                                      Map<String, String> replacements, String instruction,
                                                      List<String> imageUrls) {
        if (job == null || original == null || StrUtil.isBlank(instruction)) {
            return null;
        }
        try {
            String prompt = loadAdaptPrompt();
            String content = "原始蓝图 JSON:\n" + JSON.writeValueAsString(original)
                    + "\n\n要素替换映射（原名 → 替换名）:\n" + JSON.writeValueAsString(replacements)
                    + "\n\n用户指令:\n" + instruction;
            String raw = (imageUrls == null || imageUrls.isEmpty())
                    ? reverseService.callTextModel(job.getModelId(), prompt, content)
                    : reverseService.callTextModel(job.getModelId(), prompt, content, imageUrls);
            Split split = splitReplyAndJson(raw);
            String json = split.json();
            if (StrUtil.isBlank(json)) {
                log.warn("[ReplicaAnalysis] 语义改写模型未返回 JSON，退回机械替换: replicaId={}", job.getId());
                return null;
            }
            ReplicaDtos.TextRewrite rewrite = JSON.readValue(json, ReplicaDtos.TextRewrite.class);
            rewrite.setReply(StrUtil.blankToDefault(split.reply(), rewrite.getReply()));
            return rewrite;
        } catch (Exception e) {
            log.warn("[ReplicaAnalysis] 语义改写失败，退回机械替换: replicaId={}, reason={}",
                    job.getId(), e.getMessage());
            return null;
        }
    }

    /**
     * 按用户指令做一次流式语义改写：与 {@link #rewriteAdaptedText} 输出一致，
     * 但把模型的思考与回复正文实时通过回调吐出，供对话 SSE 逐字展示。
     * <p>
     * 提示词要求模型先把「给用户的回复」作为纯文本输出（分隔符 {@code <<<JSON>>>} 之前），
     * 再输出改写 JSON。这样回复一开写就能逐字流式回显，不必等整段 JSON 生成完，
     * 彻底摆脱「reply 字段埋在 JSON 尾部导致打字机失效」的问题。
     */
    public ReplicaDtos.TextRewrite rewriteAdaptedTextStreaming(ReplicaJob job, ReplicaDtos.Blueprint original,
                                                               Map<String, String> replacements, String instruction,
                                                               List<String> imageUrls,
                                                               java.util.function.Consumer<String> replyDelta,
                                                               java.util.function.Consumer<String> thinkingDelta) {
        if (job == null || original == null || StrUtil.isBlank(instruction)) {
            return null;
        }
        try {
            String prompt = loadAdaptPrompt();
            String content = "原始蓝图 JSON:\n" + JSON.writeValueAsString(original)
                    + "\n\n要素替换映射（原名 → 替换名）:\n" + JSON.writeValueAsString(replacements)
                    + "\n\n用户指令:\n" + instruction;
            StringBuilder raw = new StringBuilder();
            ReferenceVideoReverseService.StreamedText streamed = reverseService.streamTextModel(
                    job.getModelId(), prompt, content, imageUrls,
                    chunk -> {
                        raw.append(chunk);
                        String preview = extractStreamReply(raw.toString());
                        if (replyDelta != null && preview != null) {
                            replyDelta.accept(preview);
                        }
                    },
                    thinkingDelta);
            Split split = splitReplyAndJson(streamed.text());
            String json = split.json();
            if (StrUtil.isBlank(json)) {
                log.warn("[ReplicaAnalysis] 语义改写模型未返回 JSON，退回机械替换: replicaId={}", job.getId());
                return null;
            }
            ReplicaDtos.TextRewrite rewrite = JSON.readValue(json, ReplicaDtos.TextRewrite.class);
            rewrite.setReply(StrUtil.blankToDefault(split.reply(), rewrite.getReply()));
            return rewrite;
        } catch (Exception e) {
            log.warn("[ReplicaAnalysis] 流式语义改写失败，退回机械替换: replicaId={}, reason={}",
                    job.getId(), e.getMessage());
            return null;
        }
    }

    /** 分隔「给用户的回复」与「改写 JSON」的标记。 */
    private static final String REPLY_JSON_DELIMITER = "<<<JSON>>>";

    /**
     * 从「还没写完的输出」里取出回复正文的当前值，供流式逐字展示。
     * <p>
     * 回复在分隔符 {@code <<<JSON>>>} 之前：分隔符出现前，累积文本就是不断变长的回复；
     * 分隔符出现后，取它之前的部分。模型偶发不按约定先吐 JSON 时返回 null，
     * 此时走最终 {@link #splitReplyAndJson} 的回退分支，保证流程不中断。
     */
    static String extractStreamReply(String text) {
        if (StrUtil.isBlank(text)) {
            return null;
        }
        int idx = text.indexOf(REPLY_JSON_DELIMITER);
        String reply = idx >= 0 ? text.substring(0, idx) : text;
        String trimmed = reply.trim();
        // 若文本已经出现 JSON 结构（模型没先写回复），说明这条不是回复正文，不下发
        if (trimmed.startsWith("{")) {
            return null;
        }
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** 完整输出拆出的回复正文与 JSON 片段。 */
    record Split(String reply, String json) {
    }

    /**
     * 把模型的完整输出拆成「回复正文」与「改写 JSON」。
     * <p>
     * 首选分隔符 {@code <<<JSON>>>}：之前是回复，之后是 JSON。模型没按分隔符输出时，
     * 回退到旧格式——整段当作 JSON，回复由 JSON 里的 {@code reply} 字段提供。
     */
    private static Split splitReplyAndJson(String raw) {
        if (StrUtil.isBlank(raw)) {
            return new Split(null, null);
        }
        int idx = raw.indexOf(REPLY_JSON_DELIMITER);
        if (idx >= 0) {
            String reply = raw.substring(0, idx).trim();
            String json = extractJsonObject(raw.substring(idx + REPLY_JSON_DELIMITER.length()));
            return new Split(reply.isEmpty() ? null : reply, json);
        }
        return new Split(null, extractJsonObject(raw));
    }

    private static String extractJsonObject(String raw) {
        if (StrUtil.isBlank(raw)) {
            return null;
        }
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        return raw.substring(start, end + 1);
    }

    private static BlueprintDraft sanitizeDraft(BlueprintDraft draft,
                                                List<ReverseVideoDtos.ReverseShot> shots) {
        if (draft == null) {
            return null;
        }
        Set<Integer> validIndexes = new LinkedHashSet<>();
        for (int i = 0; i < shots.size(); i++) {
            Integer index = shots.get(i).index();
            validIndexes.add(index == null ? i + 1 : index);
        }
        if (draft.getBeats() != null) {
            draft.getBeats().removeIf(java.util.Objects::isNull);
            for (Beat beat : draft.getBeats()) {
                if (beat.getShotIndexes() == null) {
                    beat.setShotIndexes(new ArrayList<>());
                }
                beat.getShotIndexes().removeIf(i -> i == null || !validIndexes.contains(i));
            }
        }
        if (draft.getElements() != null) {
            draft.getElements().removeIf(java.util.Objects::isNull);
            int seq = 0;
            for (ElementDraft element : draft.getElements()) {
                seq++;
                if (StrUtil.isBlank(element.getElementKey())) {
                    element.setElementKey("e" + seq);
                }
                element.setElementKey(StrUtil.sub(element.getElementKey(), 0, 60));
                if (!List.of("character", "scene", "prop").contains(element.getType())) {
                    // 兼容模型偶发输出中文类型
                    String type = StrUtil.trimToEmpty(element.getType());
                    if ("角色".equals(type) || "人物".equals(type)) {
                        element.setType("character");
                    } else if ("场景".equals(type) || "环境".equals(type)) {
                        element.setType("scene");
                    } else {
                        element.setType("prop");
                    }
                }
                if (StrUtil.isBlank(element.getName())) {
                    element.setName("要素" + seq);
                }
                element.setName(StrUtil.sub(element.getName(), 0, 120));
                if (StrUtil.isBlank(element.getImportance())) {
                    element.setImportance("medium");
                }
                element.setImportance(StrUtil.sub(element.getImportance(), 0, 16));
                if (element.getReplaceRecommended() == null) {
                    element.setReplaceRecommended(true);
                }
                if (element.getShotIndexes() == null) {
                    element.setShotIndexes(new ArrayList<>());
                }
                element.getShotIndexes().removeIf(i -> i == null || !validIndexes.contains(i));
            }
        }
        return draft;
    }

    private static BigDecimal resolveTotalDuration(ReverseVideoDtos.ReverseResult reverse) {
        if (reverse.totalDurationSec() != null && reverse.totalDurationSec().signum() > 0) {
            return reverse.totalDurationSec();
        }
        BigDecimal max = BigDecimal.ZERO;
        for (ReverseVideoDtos.ReverseShot shot : reverse.shots()) {
            if (shot.endSec() != null && shot.endSec().compareTo(max) > 0) {
                max = shot.endSec();
            }
        }
        return max;
    }

    private static List<Node> buildNodes(ReplicaJob job, List<ReverseVideoDtos.ReverseShot> shots,
                                         BlueprintDraft draft) {
        Map<Integer, String> roles = roleByShot(draft);
        List<Node> nodes = new ArrayList<>();
        BigDecimal cursor = BigDecimal.ZERO;
        for (int i = 0; i < shots.size(); i++) {
            ReverseVideoDtos.ReverseShot shot = shots.get(i);
            int index = shot.index() == null ? i + 1 : shot.index();
            BigDecimal start = shot.startSec() != null ? shot.startSec() : cursor;
            BigDecimal end = shot.endSec() != null ? shot.endSec()
                    : start.add(BigDecimal.valueOf(5));
            if (end.compareTo(start) <= 0) {
                end = start.add(BigDecimal.valueOf(1));
            }
            cursor = end;
            List<Dialogue> dialogue = new ArrayList<>();
            for (DialogueTextSupport.Line line : DialogueTextSupport.parse(shot.dialogue())) {
                dialogue.add(new Dialogue(line.speaker(), line.speech()));
            }
            String summary = firstNonBlank(shot.content(), shot.action(), shot.subject(), "镜头 " + index);
            nodes.add(Node.builder()
                    .nodeKey("s" + index)
                    .type("shot")
                    .order(i + 1)
                    .startSec(start)
                    .endSec(end)
                    .role(roles.getOrDefault(index, "主线"))
                    .summary(summary)
                    .shotLanguage(ShotLanguage.builder()
                            .shotType(shot.shotType())
                            .cameraAngle(shot.cameraAngle())
                            .cameraMovement(shot.cameraMovement())
                            .transition(shot.transition())
                            .build())
                    .dialogue(dialogue)
                    .elementRefs(new ArrayList<>())
                    .generation(Generation.builder()
                            .videoPrompt(shot.videoPrompt())
                            .negativePrompt(shot.negativePrompt())
                            .sound(shot.sound())
                            .build())
                    .build());
        }
        return nodes;
    }

    private static Map<Integer, String> roleByShot(BlueprintDraft draft) {
        Map<Integer, String> roles = new LinkedHashMap<>();
        if (draft == null || draft.getBeats() == null) {
            return roles;
        }
        for (Beat beat : draft.getBeats()) {
            String role = firstNonBlank(beat.getName(), beat.getRole(), "段落");
            for (Integer shotIndex : beat.getShotIndexes()) {
                roles.putIfAbsent(shotIndex, role);
            }
        }
        return roles;
    }

    private static List<Beat> buildBeats(BlueprintDraft draft, List<ReverseVideoDtos.ReverseShot> shots,
                                         List<Node> nodes) {
        List<Beat> beats = new ArrayList<>();
        if (draft != null && draft.getBeats() != null && !draft.getBeats().isEmpty()) {
            int seq = 0;
            for (Beat source : draft.getBeats()) {
                seq++;
                if (source.getShotIndexes().isEmpty()) {
                    continue;
                }
                List<String> nodeKeys = new ArrayList<>();
                for (Integer shotIndex : source.getShotIndexes()) {
                    nodeKeys.add("s" + shotIndex);
                }
                beats.add(Beat.builder()
                        .id(StrUtil.blankToDefault(source.getId(), "b" + seq))
                        .name(StrUtil.blankToDefault(source.getName(), "段落 " + seq))
                        .role(source.getRole())
                        .summary(source.getSummary())
                        .shotIndexes(new ArrayList<>(source.getShotIndexes()))
                        .nodeKeys(nodeKeys)
                        .build());
            }
            if (!beats.isEmpty()) {
                return beats;
            }
        }
        List<Integer> indexes = new ArrayList<>();
        List<String> nodeKeys = new ArrayList<>();
        for (int i = 0; i < shots.size(); i++) {
            ReverseVideoDtos.ReverseShot shot = shots.get(i);
            int index = shot.index() == null ? i + 1 : shot.index();
            indexes.add(index);
            nodeKeys.add("s" + index);
        }
        beats.add(Beat.builder()
                .id("b1").name("整片结构").role("whole")
                .summary("按原片镜头顺序完整复刻").shotIndexes(indexes).nodeKeys(nodeKeys).build());
        return beats;
    }

    private static List<ElementDraft> buildElements(BlueprintDraft draft,
                                                    List<ReverseVideoDtos.ReverseShot> shots) {
        if (draft != null && draft.getElements() != null && !draft.getElements().isEmpty()) {
            Set<String> used = new LinkedHashSet<>();
            for (ElementDraft element : draft.getElements()) {
                String base = StrUtil.sub(element.getElementKey(), 0, 56);
                String key = base;
                int suffix = 1;
                while (!used.add(key)) {
                    key = base + "-" + suffix++;
                }
                element.setElementKey(key);
            }
            return draft.getElements();
        }
        return deriveElements(shots);
    }

    /** 模型没给出要素时的兜底：从台词说话人、场景描述、画面主体里抽。 */
    private static List<ElementDraft> deriveElements(List<ReverseVideoDtos.ReverseShot> shots) {
        List<ElementDraft> elements = new ArrayList<>();
        Map<String, List<Integer>> characterShots = new LinkedHashMap<>();
        Map<String, List<Integer>> sceneShots = new LinkedHashMap<>();
        Map<String, List<Integer>> propShots = new LinkedHashMap<>();
        for (int shotIndex = 0; shotIndex < shots.size(); shotIndex++) {
            ReverseVideoDtos.ReverseShot shot = shots.get(shotIndex);
            int index = shot.index() == null ? shotIndex + 1 : shot.index();
            for (DialogueTextSupport.Line line : DialogueTextSupport.parse(shot.dialogue())) {
                if (StrUtil.isNotBlank(line.speaker())
                        && !line.speaker().contains("旁白")
                        && !line.speaker().contains("画外音")) {
                    characterShots.computeIfAbsent(line.speaker().trim(), k -> new ArrayList<>()).add(index);
                }
            }
            if (StrUtil.isNotBlank(shot.context())) {
                sceneShots.computeIfAbsent(shot.context().trim(), k -> new ArrayList<>()).add(index);
            }
            if (StrUtil.isNotBlank(shot.subject())) {
                propShots.computeIfAbsent(shot.subject().trim(), k -> new ArrayList<>()).add(index);
            }
        }
        int seq = 0;
        for (Map.Entry<String, List<Integer>> entry : characterShots.entrySet()) {
            seq++;
            elements.add(ElementDraft.builder()
                    .elementKey("char-" + seq).type("character")
                    .name(StrUtil.sub(entry.getKey(), 0, 120))
                    .description("原片台词中出现的角色，可按需替换为自有角色")
                    .importance(seq == 1 ? "high" : "medium")
                    .replaceRecommended(true).shotIndexes(entry.getValue()).build());
        }
        int sceneSeq = 0;
        for (Map.Entry<String, List<Integer>> entry : sceneShots.entrySet()) {
            sceneSeq++;
            if (sceneSeq > 3) {
                break;
            }
            // 用原片场景描述本身作为名称，替换后才能在摘要/提示词里命中并改写
            String sceneName = StrUtil.sub(entry.getKey(), 0, 120);
            elements.add(ElementDraft.builder()
                    .elementKey("scene-" + sceneSeq).type("scene").name(sceneName)
                    .description("原片场景：" + entry.getKey())
                    .importance(sceneSeq == 1 ? "high" : "medium")
                    .replaceRecommended(true).shotIndexes(entry.getValue()).build());
        }
        int propSeq = 0;
        for (Map.Entry<String, List<Integer>> entry : propShots.entrySet()) {
            propSeq++;
            if (propSeq > 5) {
                break;
            }
            elements.add(ElementDraft.builder()
                    .elementKey("prop-" + propSeq).type("prop")
                    .name(StrUtil.sub(entry.getKey(), 0, 120))
                    .description("原片画面主体，可按需替换为自有产品/道具")
                    .importance("medium").replaceRecommended(true)
                    .shotIndexes(entry.getValue()).build());
        }
        return elements;
    }

    private static void applyElementRefs(List<Node> nodes, List<ElementDraft> elements) {
        Map<Integer, List<String>> refsByShot = new LinkedHashMap<>();
        for (ElementDraft element : elements) {
            if (element.getShotIndexes().isEmpty() && StrUtil.isNotBlank(element.getName())) {
                // 模型偶尔会漏填 shotIndexes；按名称回扫描述，避免要素绑定后完全不影响提示词
                for (Node node : nodes) {
                    String text = StrUtil.nullToEmpty(node.getSummary()) + " "
                            + (node.getGeneration() == null ? ""
                            : StrUtil.nullToEmpty(node.getGeneration().getVideoPrompt()));
                    if (text.contains(element.getName())) {
                        Integer shotIndex = parseShotIndex(node.getNodeKey());
                        if (shotIndex != null) {
                            element.getShotIndexes().add(shotIndex);
                        }
                    }
                }
            }
            for (Integer shotIndex : element.getShotIndexes()) {
                refsByShot.computeIfAbsent(shotIndex, k -> new ArrayList<>()).add(element.getElementKey());
            }
        }
        for (Node node : nodes) {
            Integer shotIndex = parseShotIndex(node.getNodeKey());
            if (shotIndex != null) {
                node.getElementRefs().addAll(refsByShot.getOrDefault(shotIndex, List.of()));
            }
        }
    }

    private static Integer parseShotIndex(String nodeKey) {
        if (StrUtil.isBlank(nodeKey) || !nodeKey.startsWith("s")) {
            return null;
        }
        try {
            return Integer.parseInt(nodeKey.substring(1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 生成单元规划：逐镜头生成，一个镜头一个单元，支持「哪镜不行只重做哪镜」。
     * Seedance 单次直出上限 30 秒；单个长镜头超过 30 秒时按时间窗再切。
     */
    private static GenerationPlan buildPlan(List<Node> nodes) {
        List<GenerationUnit> units = new ArrayList<>();
        if (nodes == null || nodes.isEmpty()) {
            return GenerationPlan.builder()
                    .mode("per_shot")
                    .maxDurationSec(MAX_UNIT_SECONDS)
                    .resolution(DEFAULT_RESOLUTION)
                    .generateAudio(Boolean.TRUE)
                    .units(units)
                    .build();
        }
        BigDecimal maxUnit = BigDecimal.valueOf(MAX_UNIT_SECONDS);
        int seq = 1;
        for (Node node : nodes) {
            BigDecimal start = node.getStartSec();
            BigDecimal end = node.getEndSec();
            if (start == null || end == null || end.compareTo(start) <= 0) {
                start = start == null ? BigDecimal.ZERO : start;
                end = end == null ? start.add(BigDecimal.valueOf(5)) : end;
                if (end.compareTo(start) <= 0) {
                    end = start.add(BigDecimal.valueOf(5));
                }
            }
            if (end.subtract(start).compareTo(maxUnit) > 0) {
                // 单个长镜头超过单次生成上限，按时间窗再切，避免末段被截断丢失
                BigDecimal cursor = start;
                while (cursor.compareTo(end) < 0) {
                    BigDecimal chunkEnd = cursor.add(maxUnit);
                    if (chunkEnd.compareTo(end) > 0) {
                        chunkEnd = end;
                    }
                    units.add(unit("u" + seq++, List.of(node), "shot", cursor, chunkEnd));
                    cursor = chunkEnd;
                }
            } else {
                units.add(unit("u" + seq++, List.of(node), "shot", start, end));
            }
        }
        return GenerationPlan.builder()
                .mode("per_shot")
                .maxDurationSec(MAX_UNIT_SECONDS)
                .resolution(DEFAULT_RESOLUTION)
                .generateAudio(Boolean.TRUE)
                .units(units)
                .build();
    }

    private static GenerationUnit unit(String key, List<Node> nodes, String strategy) {
        return unit(key, nodes, strategy,
                nodes.get(0).getStartSec(), nodes.get(nodes.size() - 1).getEndSec());
    }

    private static GenerationUnit unit(String key, List<Node> nodes, String strategy,
                                       BigDecimal start, BigDecimal end) {
        // 时间区间必须与单次生成上限一致：中间有黑场/空隙时，end-start 可能超过累计镜头时长
        BigDecimal maxEnd = start.add(BigDecimal.valueOf(MAX_UNIT_SECONDS));
        if (end.compareTo(maxEnd) > 0) {
            end = maxEnd;
        }
        int duration = Math.max(1, end.subtract(start).setScale(0, RoundingMode.CEILING).intValue());
        List<String> nodeKeys = new ArrayList<>();
        List<String> elementRefs = new ArrayList<>();
        List<String> prompts = new ArrayList<>();
        List<String> summaries = new ArrayList<>();
        List<String> negatives = new ArrayList<>();
        List<String> sounds = new ArrayList<>();
        for (Node node : nodes) {
            nodeKeys.add(node.getNodeKey());
            for (String ref : node.getElementRefs()) {
                if (!elementRefs.contains(ref)) {
                    elementRefs.add(ref);
                }
            }
            Generation generation = node.getGeneration();
            if (StrUtil.isNotBlank(generation != null ? generation.getVideoPrompt() : null)) {
                prompts.add(generation.getVideoPrompt());
            }
            if (StrUtil.isNotBlank(generation != null ? generation.getNegativePrompt() : null)) {
                negatives.add(generation.getNegativePrompt());
            }
            if (StrUtil.isNotBlank(generation != null ? generation.getSound() : null)) {
                sounds.add(generation.getSound());
            }
            if (StrUtil.isNotBlank(node.getSummary())) {
                summaries.add(node.getSummary());
            }
        }
        return GenerationUnit.builder()
                .unitKey(key).nodeKeys(nodeKeys)
                .startSec(start).endSec(end)
                .durationSec(Math.min(duration, MAX_UNIT_SECONDS))
                .strategy(strategy).resolution(DEFAULT_RESOLUTION).generateAudio(Boolean.TRUE)
                .elementRefs(elementRefs)
                .summary(String.join("；", summaries))
                .videoPrompt(String.join("\n", prompts))
                .negativePrompt(joinDistinct(negatives, "，"))
                .sound(joinDistinct(sounds, "；"))
                .build();
    }

    private static String checksum(List<Node> nodes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Node node : nodes) {
                String shot = node.getShotLanguage() == null ? "" : String.join("|",
                        StrUtil.nullToEmpty(node.getShotLanguage().getShotType()),
                        StrUtil.nullToEmpty(node.getShotLanguage().getCameraAngle()),
                        StrUtil.nullToEmpty(node.getShotLanguage().getCameraMovement()),
                        StrUtil.nullToEmpty(node.getShotLanguage().getTransition()));
                String generation = node.getGeneration() == null ? ""
                        : StrUtil.nullToEmpty(node.getGeneration().getVideoPrompt());
                String payload = node.getNodeKey() + "|" + node.getStartSec() + "|" + node.getEndSec()
                        + "|" + shot + "|" + generation;
                digest.update(payload.getBytes(StandardCharsets.UTF_8));
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (StrUtil.isNotBlank(value)) {
                return value;
            }
        }
        return "";
    }

    /** 去重合并非空文本片段；空集合返回 null。 */
    private static String joinDistinct(List<String> values, String separator) {
        LinkedHashSet<String> distinct = new LinkedHashSet<>();
        for (String value : values) {
            if (StrUtil.isNotBlank(value)) {
                distinct.add(value.trim());
            }
        }
        return distinct.isEmpty() ? null : String.join(separator, distinct);
    }
}

