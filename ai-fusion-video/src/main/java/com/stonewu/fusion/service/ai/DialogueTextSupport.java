package com.stonewu.fusion.service.ai;

import cn.hutool.core.util.StrUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 台词文本工具
 * <p>
 * 职责：解析分镜的 dialogue 字段、判断台词是否已写进视频提示词、找出漏写的台词。
 * 与完整性检查器（StoryboardCompletenessChecker）保持同一判定口径：去标点去空白后做子串包含，
 * 因为提示词里的台词常被 {} 「」 包裹或在句中用逗号断开。
 */
public final class DialogueTextSupport {

    /** 多句台词的分隔符：中文分号、英文分号、换行 */
    private static final Pattern SEGMENT_SPLIT = Pattern.compile("[；;\\n]+");

    /**
     * 归一化时剔除的字符：空白、ASCII 标点、中文全角标点与包裹符号。
     * <p>
     * 注意：Java 的 {@code \p{Punct}} 只覆盖 ASCII 标点，中文逗号句号冒号必须显式列出，
     * 否则「这款，我用了，一个月」会被误判为未写入台词。
     */
    private static final Pattern NOISE = Pattern.compile(
            "[\\s\\p{Punct}，。、：；！？～“”‘’「」『』【】（）《》〈〉…—·]");

    /**
     * 夹在台词正文里的分轨标记，如「说话人3：」。
     * <p>
     * 反推产出的 dialogue 常见「说话人2：A。说话人3：B。」，两人之间用句号而非分号，
     * 解析时切不开，标记就残留在第一句正文里，导致与提示词整段比对失败、被误判成漏写台词。
     * 这类标记不属于台词内容，归一化时统一剔除。
     */
    private static final Pattern SPEAKER_LABEL = Pattern.compile("说话人\\s*\\d+\\s*[：:]");

    private DialogueTextSupport() {
    }

    /**
     * 一句台词
     *
     * @param speaker 说话人；为空表示未标注（旁白/整段即台词）
     * @param speech  台词正文
     */
    public record Line(String speaker, String speech) {

        /** 还原成「说话人：台词」；无说话人时只返回台词 */
        public String text() {
            return StrUtil.isBlank(speaker) ? speech : speaker + "：" + speech;
        }
    }

    /**
     * 解析 dialogue，支持「角色A：台词1；角色B：台词2」这类多句写法。
     */
    public static List<Line> parse(String dialogue) {
        List<Line> lines = new ArrayList<>();
        if (StrUtil.isBlank(dialogue)) {
            return lines;
        }
        for (String raw : SEGMENT_SPLIT.split(dialogue)) {
            String segment = StrUtil.trimToEmpty(raw);
            if (StrUtil.isBlank(segment)) {
                continue;
            }
            int colon = indexOfColon(segment);
            if (colon > 0 && colon < segment.length() - 1) {
                String speaker = StrUtil.trimToEmpty(segment.substring(0, colon));
                String speech = StrUtil.trimToEmpty(segment.substring(colon + 1));
                if (StrUtil.isNotBlank(speech)) {
                    lines.add(new Line(speaker, speech));
                }
            } else {
                lines.add(new Line(null, segment));
            }
        }
        return lines;
    }

    /**
     * 归一化：去掉空白与各类标点，用于宽松比对。
     */
    public static String normalize(String text) {
        if (text == null) {
            return "";
        }
        // 先剔除夹在正文里的分轨标记，再统一去标点；顺序反了会把标记的冒号先删掉、标记就认不出来了
        String withoutLabel = SPEAKER_LABEL.matcher(text).replaceAll("");
        return NOISE.matcher(withoutLabel).replaceAll("");
    }

    /**
     * 提示词是否已经包含某句台词（宽松匹配）。
     */
    public static boolean containsSpeech(String prompt, String speech) {
        if (StrUtil.isBlank(prompt) || StrUtil.isBlank(speech)) {
            return false;
        }
        String normalizedSpeech = normalize(speech);
        if (StrUtil.isBlank(normalizedSpeech)) {
            return false;
        }
        return normalize(prompt).contains(normalizedSpeech);
    }

    /**
     * 找出 dialogue 中尚未写进提示词的台词。
     */
    public static List<Line> missingFrom(String prompt, String dialogue) {
        List<Line> missing = new ArrayList<>();
        for (Line line : parse(dialogue)) {
            if (!containsSpeech(prompt, line.speech())) {
                missing.add(line);
            }
        }
        return missing;
    }

    private static int indexOfColon(String text) {
        int zh = text.indexOf('：');
        int en = text.indexOf(':');
        if (zh < 0) {
            return en;
        }
        if (en < 0) {
            return zh;
        }
        return Math.min(zh, en);
    }
}
