package com.stonewu.fusion.service.ai.reverse;

import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.stonewu.fusion.common.BusinessException;
import com.stonewu.fusion.entity.storyboard.Storyboard;
import com.stonewu.fusion.entity.storyboard.StoryboardItem;
import com.stonewu.fusion.service.ai.DialogueTextSupport;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.CheckReport;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.Issue;
import com.stonewu.fusion.service.ai.reverse.StoryboardCheckDtos.ShotCheck;
import com.stonewu.fusion.service.ai.reverse.ReverseVideoDtos.ReverseShot;
import com.stonewu.fusion.service.storyboard.StoryboardService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 分镜完整性检查器。
 * <p>
 * 纯规则计算，不调用模型，因此可以在任意环节零成本执行：
 * 反推结果落库前、助手生成分镜后、批量生成视频前。
 * <p>
 * 设计意图是把「必须靠人发现的遗漏」变成机器可判定的断言。最典型的是台词丢失：
 * 分镜里 {@code dialogue} 有内容、但 {@code videoPrompt} 里没写台词原文时，
 * 视频模型只会动画嘴型而不发声，此前只能靠人工听成品才发现。
 * <p>
 * 规则分三级：error 阻塞生成，warn 影响质量，info 属于完善度。
 * 其中时长与台词的匹配判断是基于中文口播语速的启发式估算，非精确计算。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class StoryboardCompletenessChecker {

    /** 允许的景别取值，与前端下拉选项保持一致。 */
    private static final Set<String> SHOT_TYPES = Set.of("远景", "全景", "中景", "近景", "特写");
    /** 允许的机位角度。 */
    private static final Set<String> CAMERA_ANGLES = Set.of("平视", "俯视", "仰视", "斜侧");
    /** 允许的转场方式。 */
    private static final Set<String> TRANSITIONS = Set.of("硬切", "淡入", "淡出", "溶解", "划像");

    /** 触发「人物应当说话」的提示词关键词。 */
    private static final List<String> SPEAK_HINTS = List.of(
            "说台词", "开口说话", "开口说", "嘴唇开合", "张嘴说", "念白", "口播", "对白", "说道");
    /**
     * 提示词中应避免的空泛形容，命中只作提醒不作阻断。
     * <p>
     * 列表顺序即匹配优先级，长词必须排在短词之前：
     * 先命中「高级感」并就地移除，才不会再把其中的「高级」重复报一次。
     */
    private static final List<String> VAGUE_WORDS = List.of(
            "有质感", "高级感", "氛围感", "大片感", "很好看", "好看", "很酷", "高级");

    /**
     * 运镜同义词归并表：同一运镜的多种写法算一类。
     * <p>
     * sd2-pe 的避坑清单明确「一镜多运镜＝信息过载」，但判定不能按字面数词——
     * 「缓慢推近」与「推镜」是同一个运镜，按字面数会误报。
     */
    private static final List<MoveTerm> CAMERA_MOVE_TERMS = createMoveTerms();

    /**
     * 极易崩坏的动作。sd2-pe 把「复杂多人互动、打架跑跳、大幅度舞蹈」列为禁用项，
     * 这些动作在当前视频模型上出片率低，命中后应提醒改写。
     */
    private static final List<String> CRASH_PRONE_ACTIONS = List.of(
            "打架", "斗殴", "搏斗", "撕扯", "奔跑", "狂奔", "快速跑", "追逐",
            "跳跃", "翻滚", "空翻", "后空翻", "劈叉", "下腰", "舞蹈", "跳舞");

    /**
     * 色温归组。sd2-pe 要求「5 秒内不切换光影风格」，
     * 同一镜头里暖调与冷调同时出现属于直接冲突。
     */
    private static final Map<String, List<String>> COLOR_TEMP_GROUPS = createColorTempGroups();

    /**
     * 「从参考图里取某个东西」的指代写法，只有这种才需要编号。
     * <p>
     * 不能见到「参考图」就要求编号：真实提示词里大量出现的是
     * 「产品外形与参考图一致」这种整体还原度约束，此时哪张图并不重要，
     * 按字面检查会在同一分镜里连报七八条，把真正的问题淹掉。
     */
    private static final Pattern REFERENCE_IMAGE_POINTER = Pattern.compile(
            "参考(图|图片|素材)(中|里|内)的");
    /** 合规的参考图指代：本项目用「图片N」，sd2-pe 原版用「@xxx」。 */
    private static final Pattern IMAGE_INDEX = Pattern.compile("图片\\s*\\d");
    /**
     * 「把某张图当首帧」这类**约束性**表述。
     * <p>
     * 不能只匹配「首帧」二字：素材说明里常有「图片1：原片本镜头首帧」，
     * 那是在描述素材来源，不是首帧约束，按字面匹配会大面积误报。
     */
    private static final Pattern FIRST_FRAME_CONSTRAINT = Pattern.compile(
            "(以|作为|用作|采用)[^。；，！？]{0,12}首帧|首帧(为|是|取自|使用)");

    /** 能判定画面里有人物的词，用于检查主体四层是否写了颜色。 */
    private static final List<String> PERSON_HINTS = List.of(
            "女性", "男性", "女主", "男主", "女孩", "男孩", "女子", "男子",
            "模特", "主播", "博主", "店员", "顾客", "老人", "母亲", "父亲", "人物");
    /** 颜色词表。sd2-pe 的主体层要求「服装（颜色具体）」，无颜色等于让模型自由发挥。 */
    private static final List<String> COLOR_WORDS = List.of(
            "红", "橙", "黄", "绿", "青", "蓝", "紫", "黑", "白", "灰",
            "米", "杏", "咖", "棕", "驼", "金", "银", "粉", "藏青", "酒红", "奶白", "卡其");

    /**
     * 中文口播语速上限，用于判断时长是否够说完台词。
     * 带货口播偏快，取 5.5 字/秒作为「已经明显过快」的警戒线。
     */
    private static final double MAX_CHARS_PER_SECOND = 5.5;
    /**
     * 单条提示词的字数上限，取自 sd2-pe（seedance-ecom-prompt）硬约束「单镜头 ≤200 字」。
     * 超长提示词的典型症状是模型只执行前半段，后半段被稀释。
     */
    private static final int MAX_PROMPT_LENGTH = 200;

    private static final ObjectMapper JSON = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    private final StoryboardService storyboardService;

    /**
     * 按分镜 ID 检查全部镜头。
     *
     * @param storyboardId 分镜 ID
     * @return 检查报告
     */
    public CheckReport checkStoryboard(Long storyboardId) {
        Storyboard storyboard = storyboardService.getById(storyboardId);
        if (storyboard == null) {
            throw new BusinessException(404, "分镜不存在: " + storyboardId);
        }
        List<StoryboardItem> items = storyboardService.listItems(storyboardId);
        List<ShotView> views = new ArrayList<>();
        if (items != null) {
            for (StoryboardItem item : items) {
                views.add(StoryboardCompletenessChecker.toView(item));
            }
        }
        return buildReport(storyboardId, views);
    }

    /**
     * 按镜头卡检查，用于反推结果尚未写入分镜时预览完整性。
     *
     * @param shots 镜头卡
     * @return 检查报告
     */
    public CheckReport checkShots(List<ReverseShot> shots) {
        List<ShotView> views = new ArrayList<>();
        if (shots != null) {
            for (int i = 0; i < shots.size(); i++) {
                views.add(StoryboardCompletenessChecker.toView(shots.get(i), i));
            }
        }
        return buildReport(null, views);
    }

    private CheckReport buildReport(Long storyboardId, List<ShotView> views) {
        List<ShotCheck> shotChecks = new ArrayList<>();
        List<Issue> globalIssues = new ArrayList<>();
        int errorCount = 0;
        int warnCount = 0;
        int infoCount = 0;
        int passShots = 0;

        for (ShotView view : views) {
            List<Issue> issues = checkShot(view);
            issues.sort(Comparator.comparingInt(issue -> severityRank(issue.severity())));
            int shotErrors = 0;
            for (Issue issue : issues) {
                switch (issue.severity()) {
                    case StoryboardCheckDtos.SEVERITY_ERROR -> {
                        errorCount++;
                        shotErrors++;
                    }
                    case StoryboardCheckDtos.SEVERITY_WARN -> warnCount++;
                    default -> infoCount++;
                }
            }
            if (shotErrors == 0) {
                passShots++;
            }
            shotChecks.add(new ShotCheck(view.itemId(), view.shotNumber(), view.summary(), issues));
        }

        if (views.isEmpty()) {
            globalIssues.add(new Issue("shots", "镜头", StoryboardCheckDtos.SEVERITY_ERROR,
                    "分镜里没有任何镜头", "先反推或手动添加镜头，再进行完整性检查"));
        } else {
            collectGlobalIssues(views, globalIssues);
        }
        // 统计必须放在分支之外，否则空分镜的阻塞项不会被计入，导致误判为「可生成」
        for (Issue issue : globalIssues) {
            switch (issue.severity()) {
                case StoryboardCheckDtos.SEVERITY_ERROR -> errorCount++;
                case StoryboardCheckDtos.SEVERITY_WARN -> warnCount++;
                default -> infoCount++;
            }
        }

        return new CheckReport(
                storyboardId,
                views.size(),
                passShots,
                errorCount,
                warnCount,
                infoCount,
                errorCount == 0 && !views.isEmpty(),
                shotChecks,
                globalIssues);
    }

    private void collectGlobalIssues(List<ShotView> views, List<Issue> globalIssues) {
        int dialogueCount = 0;
        BigDecimal totalDuration = BigDecimal.ZERO;
        boolean hasDuration = true;
        for (ShotView view : views) {
            if (StrUtil.isNotBlank(view.dialogue())) {
                dialogueCount++;
            }
            if (view.duration() == null) {
                hasDuration = false;
            } else {
                totalDuration = totalDuration.add(view.duration());
            }
        }
        if (dialogueCount == 0) {
            globalIssues.add(new Issue("dialogue", "台词", StoryboardCheckDtos.SEVERITY_WARN,
                    "全部镜头都没有台词，成片将只有环境音",
                    "确认这是纯画面向视频；若原片有口播，需逐镜补回台词"));
        }
        if (hasDuration) {
            if (totalDuration.compareTo(BigDecimal.valueOf(3)) < 0) {
                globalIssues.add(new Issue("duration", "总时长", StoryboardCheckDtos.SEVERITY_WARN,
                        "总时长 " + totalDuration.stripTrailingZeros().toPlainString() + " 秒，过短",
                        "短视频建议 15 秒以上，否则难以承载完整卖点结构"));
            } else if (totalDuration.compareTo(BigDecimal.valueOf(300)) > 0) {
                globalIssues.add(new Issue("duration", "总时长", StoryboardCheckDtos.SEVERITY_INFO,
                        "总时长超过 5 分钟，单次生成成本较高",
                        "考虑拆分为多集或多场次生成"));
            }
        }
    }

    /**
     * 检查单个镜头的全部细节项。
     *
     * @param view 归一化后的镜头视图
     * @return 问题清单，可能为空表示全部通过
     */
    private List<Issue> checkShot(ShotView view) {
        List<Issue> issues = new ArrayList<>();

        // ---- 阻塞项：缺了就无法得到正确成片 ----
        if (StrUtil.isBlank(view.content())) {
            issues.add(error("content", "画面描述",
                    "缺少画面描述",
                    "用客观语言写清谁、在哪、做什么、光线如何"));
        }
        if (StrUtil.isBlank(view.videoPrompt())) {
            issues.add(error("videoPrompt", "视频提示词",
                    "缺少视频提示词，无法生成",
                    "按视频生成提示词规范补齐主体、动作、场景、镜头、色调"));
        }
        if (view.duration() == null || view.duration().signum() <= 0) {
            issues.add(error("duration", "镜头时长",
                    "缺少有效时长",
                    "按时长估算填写秒数，数值必须大于 0"));
        }
        checkDialogueConsistency(view, issues);

        // ---- 警告项：不阻塞，但直接影响成片质量 ----
        checkCameraFields(view, issues);
        checkDialogueDuration(view, issues);
        if (StrUtil.isNotBlank(view.dialogue()) && StrUtil.isBlank(view.sound())) {
            issues.add(warn("sound", "声音描述",
                    "有台词但缺少声音描述",
                    "补充人声音色、语气与环境音，例如「同期人声，男中音，压低嗓音，环境空旷回声」"));
        }
        if (StrUtil.isBlank(view.negativePrompt())) {
            issues.add(warn("negativePrompt", "负面提示词",
                    "缺少负面提示词",
                    "至少包含：人脸五官对称自然、人体结构比例正常、产品无穿模无变形、画面无抖动"));
        }
        if (StrUtil.isNotBlank(view.videoPrompt()) && view.videoPrompt().length() > MAX_PROMPT_LENGTH) {
            issues.add(warn("videoPrompt", "视频提示词",
                    "提示词长度 " + view.videoPrompt().length() + " 字，超过建议上限 " + MAX_PROMPT_LENGTH + " 字",
                    "一条提示词只保留一个重点、一种主运镜，删掉次要细节"));
        }
        List<String> hits = matchVagueWords(view.videoPrompt());
        if (!hits.isEmpty()) {
            issues.add(warn("videoPrompt", "视频提示词",
                    "含空泛形容：" + String.join("、", hits),
                    "换成可执行的物理属性，例如用「浅景深、暖调 3200K」替代「氛围感」"));
        }
        checkPromptDiscipline(view, issues);

        // ---- 建议项：补充后更完整 ----
        if (StrUtil.isBlank(view.sellingPoint())) {
            issues.add(info("sellingPoint", "卖点功能",
                    "未标注该镜头的传播功能",
                    "用短语标注，例如「黄金 3 秒钩子」「痛点提问」「价格锚点」；若确实无功能可忽略"));
        }
        if (StrUtil.isBlank(view.focalLength())) {
            issues.add(info("focalLength", "焦距",
                    "未标注焦距",
                    "填写如 35mm / 50mm，可提升多镜头间画面一致性"));
        }
        if (StrUtil.isBlank(view.cameraEquipment())) {
            issues.add(info("cameraEquipment", "机位器材",
                    "未标注机位器材",
                    "填写如 手持 / 三脚架 / 滑轨 / 稳定器"));
        }
        return issues;
    }

    /**
     * 台词与提示词的一致性检查，这是「人物不说话」的根因校验。
     * <p>
     * 两种失败模式都必须拦：
     * 一是分镜有台词但提示词没写台词正文，模型看不到要说什么；
     * 二是提示词要求说话但分镜没有台词，模型可能随机发挥或干脆不说话。
     */
    private void checkDialogueConsistency(ShotView view, List<Issue> issues) {
        String dialogue = StrUtil.trimToEmpty(view.dialogue());
        String prompt = StrUtil.trimToEmpty(view.videoPrompt());

        if (StrUtil.isNotBlank(dialogue)) {
            // 逐句比对：多人台词「A：台词1；B：台词2」必须每句都在提示词里，整段比对会漏判
            List<DialogueTextSupport.Line> lines = DialogueTextSupport.parse(dialogue);
            if (lines.isEmpty()) {
                issues.add(error("dialogue", "台词",
                        "台词只写了「" + dialogue + "」，没有实际语句",
                        "补上角色要说的具体内容，格式「角色名：台词原文」"));
                return;
            }
            for (DialogueTextSupport.Line line : lines) {
                if (!DialogueTextSupport.containsSpeech(prompt, line.speech())) {
                    issues.add(error("videoPrompt", "视频提示词",
                            "台词未写入视频提示词：「" + StrUtil.maxLength(line.speech(), 40) + "」",
                            "在提示词中写明「对白：" + StrUtil.maxLength(line.text(), 40)
                                    + "」，只写「说台词」模型不会发声"));
                }
            }
            return;
        }

        for (String hint : SPEAK_HINTS) {
            if (prompt.contains(hint)) {
                issues.add(error("dialogue", "台词",
                        "提示词要求说话（命中「" + hint + "」），但分镜台词为空",
                        "补上台词原文，或删除提示词中的说话描述，避免模型随机发挥"));
                return;
            }
        }
    }

    private void checkCameraFields(ShotView view, List<Issue> issues) {
        checkEnum(view.shotType(), "shotType", "景别", SHOT_TYPES, issues);
        checkEnum(view.cameraAngle(), "cameraAngle", "机位角度", CAMERA_ANGLES, issues);
        checkEnum(view.transition(), "transition", "转场", TRANSITIONS, issues);
        if (StrUtil.isBlank(view.cameraMovement())) {
            issues.add(warn("cameraMovement", "运镜",
                    "缺少运镜描述",
                    "填写如 固定 / 缓慢推镜 / 横移 / 跟拍 / 摇镜"));
        }
    }

    private void checkEnum(String value, String field, String label, Set<String> allowed, List<Issue> issues) {
        if (StrUtil.isBlank(value)) {
            issues.add(warn(field, label, "缺少" + label,
                    "可选值：" + String.join(" / ", allowed)));
            return;
        }
        if (!allowed.contains(value.trim())) {
            issues.add(warn(field, label,
                    label + "「" + value.trim() + "」不是标准取值",
                    "改用标准值：" + String.join(" / ", allowed)));
        }
    }

    /**
     * 按时长估算台词能否说完。
     * <p>
     * 这是启发式判断：以 5.5 字/秒为上限，超过即提示会「被压得过快」，
     * 并不代表物理上无法生成。
     */
    private void checkDialogueDuration(ShotView view, List<Issue> issues) {
        if (StrUtil.isBlank(view.dialogue()) || view.duration() == null || view.duration().signum() <= 0) {
            return;
        }
        // 多人台词要按句累加字数，否则「A：台词1；B：台词2」会把说话人标签也算进字数
        int chars = 0;
        for (DialogueTextSupport.Line line : DialogueTextSupport.parse(view.dialogue())) {
            chars += countVisibleChars(line.speech());
        }
        if (chars == 0) {
            return;
        }
        double seconds = view.duration().doubleValue();
        double charsPerSecond = chars / seconds;
        if (charsPerSecond > MAX_CHARS_PER_SECOND) {
            BigDecimal suggested = BigDecimal.valueOf(chars / MAX_CHARS_PER_SECOND)
                    .setScale(1, RoundingMode.HALF_UP);
            issues.add(warn("duration", "镜头时长",
                    "台词 " + chars + " 字配 " + trim(seconds) + " 秒，语速约 "
                            + BigDecimal.valueOf(charsPerSecond).setScale(1, RoundingMode.HALF_UP)
                            + " 字/秒，会被压得过快",
                    "建议时长延长到 " + suggested.toPlainString() + " 秒以上，或删减台词"));
        }
    }

    /**
     * 可见字数统计（剔除空白与各类标点、包裹符号）。
     * <p>
     * `\p{Punct}` 只覆盖 ASCII 标点，中文全角标点需显式列出，否则字数会被高估。
     */
    private int countVisibleChars(String text) {
        if (StrUtil.isBlank(text)) {
            return 0;
        }
        return text.replaceAll("[\\s\\p{Punct}，。、：；！？～“”‘’「」『』【】（）《》]", "").length();
    }

    /**
     * sd2-pe 规范自检：把「写出来就一定翻车」的几类提示词错误做成机检项。
     * <p>
     * 只挑可判定的硬规则，凡是需要理解画面意图的一律不做，避免把检查器变成噪音源。
     * 规则出处：seedance-ecom-prompt/references/seedance-knowledge.md 第五、七节与 SKILL.md 硬约束。
     */
    private void checkPromptDiscipline(ShotView view, List<Issue> issues) {
        String prompt = StrUtil.trimToEmpty(view.videoPrompt());
        if (StrUtil.isBlank(prompt)) {
            return;
        }
        checkCameraMoveSingle(view, prompt, issues);
        checkCrashProneAction(prompt, issues);
        checkColorTempConflict(prompt, issues);
        checkReferenceImageSyntax(view, prompt, issues);
        checkSubjectColor(view, prompt, issues);
        checkReplicateFirstFrameConflict(view, prompt, issues);
    }

    /**
     * 一镜多运镜检查：规范要求「一条视频只用一种主运镜」，单镜内多种运镜并存会互相抵消。
     * <p>
     * 同时比对运镜字段与提示词正文，两者不一致时成片会随机取一个，属于更难排查的隐性冲突。
     */
    private void checkCameraMoveSingle(ShotView view, String prompt, List<Issue> issues) {
        List<String> groups = detectCameraMoves(prompt);
        if (groups.size() > 1) {
            issues.add(warn("videoPrompt", "视频提示词",
                    "同一镜头出现了 " + groups.size() + " 种运镜：" + String.join("、", groups),
                    "只保留一种主运镜（" + groups.get(0) + "），其余改成固定或删除；"
                            + "一镜多运镜会让模型来回摆动，画面不稳"));
            return;
        }
        // 字段与正文矛盾：字段写「固定」正文却写「推近」，模型只会选一个，成片与预期不符
        String field = StrUtil.trimToEmpty(view.cameraMovement());
        if (StrUtil.isBlank(field) || groups.isEmpty()) {
            return;
        }
        List<String> fieldGroups = detectCameraMoves(field);
        if (!fieldGroups.isEmpty() && !fieldGroups.contains(groups.get(0))) {
            issues.add(warn("cameraMovement", "运镜",
                    "运镜字段写「" + field + "」，但提示词正文要求「" + groups.get(0) + "」",
                    "把两处统一成同一种运镜，否则模型按提示词执行、分镜表与实际不符"));
        }
    }

    /**
     * 崩坏动作检查。命中不禁用生成，只做提示——
     * 反推侧的原则是「忠实还原优先于生成友好」，原片的复杂动作必须如实拆解，
     * 所以这里的建议是二选一，而不是要求一律改小。
     */
    private void checkCrashProneAction(String prompt, List<Issue> issues) {
        List<String> hits = new ArrayList<>();
        for (String action : CRASH_PRONE_ACTIONS) {
            if (prompt.contains(action)) {
                hits.add(action);
            }
        }
        if (hits.isEmpty()) {
            return;
        }
        issues.add(warn("videoPrompt", "视频提示词",
                "含易崩坏动作：" + String.join("、", hits),
                "忠实复刻可保留原动作，但需预期较高废片率；"
                        + "若追求出片率，改为小幅慢速动作（如「缓慢转身」「轻轻抬手」）"));
    }

    /**
     * 光影风格冲突检查：规范要求「5 秒内不切换光影风格」，暖调与冷调并存属直接矛盾。
     */
    private void checkColorTempConflict(String prompt, List<Issue> issues) {
        Set<String> hitGroups = new LinkedHashSet<>();
        for (Map.Entry<String, List<String>> entry : COLOR_TEMP_GROUPS.entrySet()) {
            for (String word : entry.getValue()) {
                if (prompt.contains(word)) {
                    hitGroups.add(entry.getKey());
                    break;
                }
            }
        }
        if (hitGroups.size() > 1) {
            issues.add(warn("videoPrompt", "视频提示词",
                    "同一镜头同时出现" + String.join("与", hitGroups) + "两套光影",
                    "一个镜头只定一套色温，跨镜头再换风格；"
                            + "若原片确实如此，请确认这是有意的复刻取舍，否则画面会中途跳色"));
        }
    }

    /**
     * 参考图指代语法检查：规范原文是「素材要 @，不 @ 等于白传」。
     * <p>
     * 本项目由系统自动注入参考图并回填「图片N」编号，所以这里判的是
     * 「提到了参考图却没给编号」——这种写法模型无法确定指哪张，等于没指。
     */
    private void checkReferenceImageSyntax(ShotView view, String prompt, List<Issue> issues) {
        if (!REFERENCE_IMAGE_POINTER.matcher(prompt).find()) {
            return;
        }
        if (IMAGE_INDEX.matcher(prompt).find() || prompt.contains("@")) {
            return;
        }
        issues.add(info("videoPrompt", "视频提示词",
                "从参考图里取用具体元素，但没写图号，模型无法确定指哪一张",
                "写成「图片1」「图片2」或「@参考图1」；系统注入资产图后会自动回填编号"));
    }

    /**
     * 主体颜色检查：sd2-pe 的 Subject 层要求服装颜色具体，缺颜色时模型会自行配色，
     * 多镜头之间就会出现同一角色换衣服。
     */
    private void checkSubjectColor(ShotView view, String prompt, List<Issue> issues) {
        // 复刻模式下主体外观由参考视频/首帧锁定，颜色描述不再必需，跳过以免误报
        if (view.hasShotMaterial()) {
            return;
        }
        boolean hasPerson = false;
        for (String hint : PERSON_HINTS) {
            if (prompt.contains(hint)) {
                hasPerson = true;
                break;
            }
        }
        if (!hasPerson) {
            return;
        }
        for (String color : COLOR_WORDS) {
            if (prompt.contains(color)) {
                return;
            }
        }
        issues.add(info("videoPrompt", "视频提示词",
                "画面有人物但没有任何颜色描述",
                "补上服装与环境的具体颜色（如「米杏色针织衫」「深灰沙发」），"
                        + "否则同一角色在不同镜头里会换色"));
    }

    /**
     * 复刻互斥提示：已经裁出参考素材的镜头会走多模态参考复刻，
     * 而 Seedance 2.0 的首帧与多模态参考互斥，复刻模式下系统会清空首帧。
     * 提示词若仍写着「以图片1为首帧」，实际提交时该约束已失效。
     */
    private void checkReplicateFirstFrameConflict(ShotView view, String prompt, List<Issue> issues) {
        if (!view.hasShotMaterial()) {
            return;
        }
        if (!FIRST_FRAME_CONSTRAINT.matcher(prompt).find()) {
            return;
        }
        issues.add(info("videoPrompt", "视频提示词",
                "该镜头已有参考素材可走复刻，但提示词写了首帧约束",
                "复刻模式下首帧与多模态参考互斥，系统会清空首帧；"
                        + "若不需要复刻请把 shot-material.replicate-mode 设为 off"));
    }

    /**
     * 识别提示词里出现的运镜类别。
     * <p>
     * 按词长从长到短匹配，命中即从文本中挖掉，避免「推拉镜头」里的「推」「拉」被拆成两种运镜。
     *
     * @return 命中的运镜类别，按首次出现顺序
     */
    private List<String> detectCameraMoves(String text) {
        Set<String> groups = new LinkedHashSet<>();
        if (StrUtil.isBlank(text)) {
            return new ArrayList<>(groups);
        }
        String remaining = text;
        for (MoveTerm term : CAMERA_MOVE_TERMS) {
            if (remaining.contains(term.synonym())) {
                groups.add(term.group());
                remaining = remaining.replace(term.synonym(), "#");
            }
        }
        return new ArrayList<>(groups);
    }

    private static List<MoveTerm> createMoveTerms() {
        Map<String, List<String>> raw = new LinkedHashMap<>();
        raw.put("固定", List.of("镜头固定", "画面固定", "固定镜头", "静止不动", "画面静止", "固定"));
        raw.put("推", List.of("缓慢推近", "缓缓推近", "推镜头", "推近", "推镜", "推拉"));
        raw.put("拉", List.of("缓慢拉远", "缓缓拉远", "拉镜头", "拉远", "拉镜"));
        raw.put("摇", List.of("摇镜头", "横摇", "摇摄", "摇镜"));
        raw.put("移", List.of("横移", "平移", "移镜头", "移镜"));
        raw.put("跟", List.of("跟镜头", "跟拍", "跟随", "跟镜"));
        raw.put("环绕", List.of("环绕拍摄", "环绕", "环拍", "绕拍"));
        raw.put("升降", List.of("升降镜头", "升镜", "降镜", "升降"));
        raw.put("变焦", List.of("希区柯克变焦", "变焦", "推焦", "拉焦"));
        raw.put("甩", List.of("甩镜", "甩拍"));
        List<MoveTerm> terms = new ArrayList<>();
        raw.forEach((group, synonyms) -> synonyms.forEach(s -> terms.add(new MoveTerm(s, group))));
        // 词长降序：保证「缓慢推近」先于「推近」被匹配到，避免同义重复计数
        terms.sort(Comparator.comparingInt((MoveTerm t) -> t.synonym().length()).reversed());
        return List.copyOf(terms);
    }

    private static Map<String, List<String>> createColorTempGroups() {
        Map<String, List<String>> groups = new LinkedHashMap<>();
        groups.put("暖调", List.of("暖调", "暖光", "暖色", "暖黄", "黄金时刻", "夕阳", "烛光", "钨丝灯"));
        groups.put("冷调", List.of("冷调", "冷光", "冷色", "冷蓝", "青橙", "蓝调", "月光", "冷白"));
        // 用 unmodifiableMap 而非 Map.copyOf：后者不保证迭代顺序，提示语里的组名会随机换位
        return Collections.unmodifiableMap(groups);
    }

    /** 运镜同义词及其所属类别。 */
    private record MoveTerm(String synonym, String group) {
    }

    private List<String> matchVagueWords(String prompt) {
        List<String> hits = new ArrayList<>();
        if (StrUtil.isBlank(prompt)) {
            return hits;
        }
        // 命中后从文本中移除，防止「高级感」连带把「高级」再报一次
        String remaining = prompt;
        for (String word : VAGUE_WORDS) {
            if (remaining.contains(word)) {
                hits.add(word);
                remaining = remaining.replace(word, "");
            }
        }
        return hits;
    }

    private String trim(double value) {
        return BigDecimal.valueOf(value).setScale(1, RoundingMode.HALF_UP)
                .stripTrailingZeros().toPlainString();
    }

    private int severityRank(String severity) {
        return switch (severity) {
            case StoryboardCheckDtos.SEVERITY_ERROR -> 0;
            case StoryboardCheckDtos.SEVERITY_WARN -> 1;
            default -> 2;
        };
    }

    private Issue error(String field, String label, String message, String suggestion) {
        return new Issue(field, label, StoryboardCheckDtos.SEVERITY_ERROR, message, suggestion);
    }

    private Issue warn(String field, String label, String message, String suggestion) {
        return new Issue(field, label, StoryboardCheckDtos.SEVERITY_WARN, message, suggestion);
    }

    private Issue info(String field, String label, String message, String suggestion) {
        return new Issue(field, label, StoryboardCheckDtos.SEVERITY_INFO, message, suggestion);
    }

    // ========== 归一化 ==========

    /**
     * 镜头视图：把分镜实体与反推镜头卡两种来源压平成同一结构，
     * 使检查规则只需实现一次。
     */
    private record ShotView(
            Long itemId,
            String shotNumber,
            String summary,
            String content,
            String videoPrompt,
            String shotType,
            String cameraAngle,
            String cameraMovement,
            String transition,
            String dialogue,
            String sound,
            String sellingPoint,
            String negativePrompt,
            String focalLength,
            String cameraEquipment,
            BigDecimal duration,
            /** 该镜头是否已裁出参考素材（即可走多模态参考复刻）。 */
            boolean hasShotMaterial) {
    }

    private static ShotView toView(StoryboardItem item) {
        JsonNode custom = readCustomData(item.getCustomData());
        String summary = StrUtil.maxLength(StrUtil.blankToDefault(item.getContent(), ""), 30);
        return new ShotView(
                item.getId(),
                StrUtil.blankToDefault(item.getShotNumber(), String.valueOf(item.getSortOrder() + 1)),
                summary,
                item.getContent(),
                StrUtil.isNotBlank(item.getVideoPrompt()) ? item.getVideoPrompt() : item.getSceneExpectation(),
                item.getShotType(),
                item.getCameraAngle(),
                item.getCameraMovement(),
                item.getTransition(),
                item.getDialogue(),
                item.getSound(),
                textOf(custom, "sellingPoint"),
                textOf(custom, "negativePrompt"),
                item.getFocalLength(),
                item.getCameraEquipment(),
                item.getDuration(),
                StrUtil.isNotBlank(textOf(custom, "materialVideoUrl")));
    }

    private static ShotView toView(ReverseShot shot, int index) {
        if (shot == null) {
            return new ShotView(null, String.valueOf(index + 1), "", null, null, null, null,
                    null, null, null, null, null, null, null, null, null, false);
        }
        BigDecimal duration = null;
        if (shot.startSec() != null && shot.endSec() != null
                && shot.endSec().compareTo(shot.startSec()) > 0) {
            duration = shot.endSec().subtract(shot.startSec());
        }
        String summary = StrUtil.maxLength(StrUtil.blankToDefault(shot.content(), ""), 30);
        return new ShotView(
                null,
                shot.index() != null ? String.valueOf(shot.index()) : String.valueOf(index + 1),
                summary,
                shot.content(),
                shot.videoPrompt(),
                shot.shotType(),
                shot.cameraAngle(),
                shot.cameraMovement(),
                shot.transition(),
                shot.dialogue(),
                shot.sound(),
                shot.sellingPoint(),
                shot.negativePrompt(),
                shot.focalLength(),
                shot.cameraEquipment(),
                duration,
                // 反推镜头卡尚未裁素材，一律按「无素材」处理
                false);
    }

    private static JsonNode readCustomData(String customData) {
        if (StrUtil.isBlank(customData)) {
            return null;
        }
        try {
            return JSON.readTree(customData);
        } catch (Exception e) {
            return null;
        }
    }

    private static String textOf(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        return node.get(field).asText();
    }
}
