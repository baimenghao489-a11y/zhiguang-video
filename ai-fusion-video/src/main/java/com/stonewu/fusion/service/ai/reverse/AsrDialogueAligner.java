package com.stonewu.fusion.service.ai.reverse;

import cn.hutool.core.util.StrUtil;
import com.stonewu.fusion.service.ai.DialogueTextSupport;
import com.stonewu.fusion.service.ai.speech.VolcSpeechTranscribeService.Utterance;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把 ASR 转写结果按时间轴对齐到镜头，产出每镜的对白轮次。
 * <p>
 * 为什么不让模型自己归属说话人：实测模型会把 ASR 的编号原样当角色名（"说话人2"），
 * 还会把同一句台词写进相邻两个镜头（现网数据里 137/138 两行完全相同）。
 * 时间轴是确定信息，用规则对齐可以让这两类错误从"偶发"变成"零发生"，
 * 模型只负责一件事——给编号起个像人的名字。
 * <p>
 * 归属规则（确定性，可单测）：
 * <ol>
 *   <li>一句台词只归一个镜头：取与它重叠时长最大的那个，重叠相等时归先出现的镜头。</li>
 *   <li>只要沾到某个镜头就归它，不要求过半。一句台词跨多个快切镜头时，任何单镜的占比都可能很低
 *       （实测一句话被切成 5 镜、每镜约 20%），用「过半」阈值会把整句丢掉；而丢掉之后，
 *       模型按镜头写的那几个碎片就失去了去重依据，剧本里只剩「600克大罐，」「冲调顺滑，」这样的残片。
 *       归到最大重叠的一镜，至少剧本里能读到完整一句。</li>
 *   <li>完全落在镜头之外（重叠为 0）才丢弃——那才是真的不在任何镜头里。</li>
 *   <li>同镜多句按开始时间升序，保证剧本行顺序与画面时序一致。</li>
 * </ol>
 */
final class AsrDialogueAligner {

    /**
     * 做子串包含判断的最短长度。
     * <p>
     * 低于这个长度的句子只做全等比较：「好的」「嗯」这类短语与任何长句都可能撞子串，
     * 用包含判断会把真台词误删。
     */
    private static final int MIN_FRAGMENT_CHARS = 4;

    private AsrDialogueAligner() {
    }

    /**
     * 一句已归属的对白。
     *
     * @param speakerId ASR 说话人编号（"1"/"2"…），可能为 null
     * @param text      台词原文
     */
    record Turn(String speakerId, String text, long startMs, long endMs) {
    }

    /**
     * 对齐结果。
     *
     * @param byShot   与入参 shots 顺序一一对应；每项是该镜的对白，已按时间排序，可为空列表
     * @param assigned 成功归属的句数
     * @param dropped  未能归属（重叠不足一半或落在镜头之外）的句数
     */
    record Alignment(List<List<Turn>> byShot, int assigned, int dropped) {

        /** 有台词的镜头数。 */
        int coveredShots() {
            int count = 0;
            for (List<Turn> turns : byShot) {
                if (!turns.isEmpty()) {
                    count++;
                }
            }
            return count;
        }

        List<Turn> turnsOf(int shotIndex) {
            if (shotIndex < 0 || shotIndex >= byShot.size()) {
                return List.of();
            }
            return byShot.get(shotIndex);
        }
    }

    /**
     * 镜头时间区间。用 {@link BigDecimal} 是为了直接对接镜头卡里的秒值，避免二次精度损失。
     */
    record ShotRange(BigDecimal startSec, BigDecimal endSec) {
        long startMs() {
            return startSec == null ? 0L : startSec.multiply(BigDecimal.valueOf(1000)).longValue();
        }

        long endMs() {
            return endSec == null ? 0L : endSec.multiply(BigDecimal.valueOf(1000)).longValue();
        }
    }

    /**
     * 按时间轴归属。
     *
     * @param utterances ASR 结果，允许为 null/空
     * @param shots      镜头区间，顺序即镜头顺序
     */
    static Alignment align(List<Utterance> utterances, List<ShotRange> shots) {
        int shotCount = shots == null ? 0 : shots.size();
        List<List<Turn>> byShot = new ArrayList<>(shotCount);
        for (int i = 0; i < shotCount; i++) {
            byShot.add(new ArrayList<>());
        }
        if (utterances == null || utterances.isEmpty() || shotCount == 0) {
            int dropped = utterances == null ? 0 : utterances.size();
            return new Alignment(byShot, 0, dropped);
        }

        int assigned = 0;
        int dropped = 0;
        for (Utterance utterance : utterances) {
            if (utterance == null || StrUtil.isBlank(utterance.text())) {
                continue;
            }
            int bestShot = -1;
            long bestOverlap = 0L;
            for (int i = 0; i < shotCount; i++) {
                long overlap = overlapMs(utterance, shots.get(i));
                // 严格大于：时间轴相同时归先出现的镜头，避免同一句在两个镜头间摇摆
                if (overlap > bestOverlap) {
                    bestOverlap = overlap;
                    bestShot = i;
                }
            }
            if (bestShot < 0) {
                // 与任何镜头都没有交集：不在画面里的一句话，丢弃
                dropped++;
                continue;
            }
            byShot.get(bestShot).add(new Turn(
                    utterance.speaker(), cleanText(utterance.text()),
                    utterance.startMs(), utterance.endMs()));
            assigned++;
        }
        for (List<Turn> turns : byShot) {
            turns.sort(Comparator.comparingLong(Turn::startMs));
        }
        return new Alignment(byShot, assigned, dropped);
    }

    /**
     * 生成写进镜头卡 {@code dialogue} 的多行文本，每行一句 {@code 角色名：台词}。
     * <p>
     * 用换行而不是顿号/分号分隔：下游 {@code dialoguesJson} 按行拆成多条剧本行，
     * 分隔符一旦和台词里的标点混用，就会把一句台词劈成两条。
     *
     * @param speakerNames ASR 编号 → 角色名；缺失时回落「说话人N」
     */
    static String toDialogueText(List<Turn> turns, Map<String, String> speakerNames) {
        if (turns == null || turns.isEmpty()) {
            return null;
        }
        Map<String, String> names = speakerNames == null ? Map.of() : speakerNames;
        List<String> lines = new ArrayList<>(turns.size());
        for (Turn turn : turns) {
            String name = resolveName(turn.speakerId(), names);
            lines.add(name + "：" + turn.text());
        }
        return String.join("\n", lines);
    }

    /** 编号 → 角色名；没有映射或映射为空时用「说话人N」，比兜底成「画外音」更接近事实。 */
    static String resolveName(String speakerId, Map<String, String> speakerNames) {
        if (StrUtil.isBlank(speakerId)) {
            return "画外音";
        }
        String id = speakerId.trim();
        String mapped = speakerNames.get(id);
        if (StrUtil.isNotBlank(mapped)) {
            return mapped.trim();
        }
        return id.startsWith("说话人") ? id : "说话人" + id;
    }

    /**
     * 解析提示词要求模型额外输出的 {@code speakers} 数组，得到「编号 → 角色名」。
     * <p>
     * 用宽松解析而不是加 DTO 字段：这份映射只在反推阶段内部使用，
     * 加进 {@code ReverseResult} 反而会让前端多一层透传负担，丢字段就静默退化。
     */
    static Map<String, String> parseSpeakerNames(com.fasterxml.jackson.databind.JsonNode root) {
        Map<String, String> names = new LinkedHashMap<>();
        if (root == null) {
            return names;
        }
        com.fasterxml.jackson.databind.JsonNode speakers = root.get("speakers");
        if (speakers == null || !speakers.isArray()) {
            return names;
        }
        for (com.fasterxml.jackson.databind.JsonNode node : speakers) {
            String id = node.path("id").asText("").trim();
            String name = node.path("name").asText("").trim();
            if (StrUtil.isNotBlank(id) && StrUtil.isNotBlank(name)) {
                names.put(id, name);
            }
        }
        return names;
    }

    /**
     * 规范化模型自己写的角色前缀：能映射到人名就换成人名，映射不到就保留原样。
     * <p>
     * 用于「ASR 没覆盖、沿用模型台词」的镜头——模型的台词常常是对的，但说话人仍写着
     * ASR 的编号（「说话人2」）。同一个编号在 ASR 里已经推断出「店主」，这里就该复用，
     * 否则同一角色在剧本里会有两个名字。
     *
     * @return 角色名；入参为空时返回 null，表示这句没有角色前缀（整句即台词）
     */
    static String normalizeSpeaker(String speaker, Map<String, String> speakerNames) {
        if (StrUtil.isBlank(speaker)) {
            return null;
        }
        String trimmed = speaker.trim();
        Map<String, String> names = speakerNames == null ? Map.of() : speakerNames;
        String mapped = names.get(trimmed);
        if (StrUtil.isNotBlank(mapped)) {
            return mapped.trim();
        }
        // 模型可能写「说话人2」，而映射表的键是裸编号「2」
        if (trimmed.startsWith("说话人")) {
            String id = trimmed.substring("说话人".length()).trim();
            mapped = names.get(id);
            if (StrUtil.isNotBlank(mapped)) {
                return mapped.trim();
            }
        }
        return trimmed;
    }

    /**
     * 模型台词是否已被 ASR 覆盖（同一句，或只是它的一截碎片）。
     * <p>
     * 为什么需要碎片判断：镜头切得细时（实测一次 24 镜），模型会把一句长台词按镜头切成
     * 「家人们，就今天，」「宁愿被扣工资，」「今天就要让厂长赔哭！」三段分写三镜。
     * 只做全等比较看不出重复，这三段会同时留在剧本里，读起来像断句错误；
     * 而 ASR 已经把整句归到唯一一镜，这些碎片就是冗余。
     * <p>
     * 过短的串（&lt; {@link #MIN_FRAGMENT_CHARS} 字）只做全等判断：
     * 「好的」「嗯」这类短语和任何长句都可能撞子串，用包含判断会误删真台词。
     *
     * @param speech      模型写的一句台词正文
     * @param asrSpeeches ASR 已归属的台词正文（原文，内部会归一化）
     */
    static boolean isRedundantByAsr(String speech, Collection<String> asrSpeeches) {
        // 归一化口径必须与完整性检查器完全一致，否则会出现「这里判重复删掉、那里判漏写」的矛盾
        String target = DialogueTextSupport.normalize(speech);
        if (target.isEmpty()) {
            return true;
        }
        if (asrSpeeches == null || asrSpeeches.isEmpty()) {
            return false;
        }
        for (String asr : asrSpeeches) {
            String reference = DialogueTextSupport.normalize(asr);
            if (reference.isEmpty()) {
                continue;
            }
            if (reference.equals(target)) {
                return true;
            }
            if (target.length() < MIN_FRAGMENT_CHARS) {
                // 「好的」「嗯」这类短语与任何长句都会撞子串，只认全等
                continue;
            }
            if (reference.contains(target)) {
                // 模型这句是 ASR 某句的一截碎片
                return true;
            }
            if (reference.length() >= MIN_FRAGMENT_CHARS && target.contains(reference)) {
                // 反过来：ASR 只截到半句，模型写得更全
                return true;
            }
        }
        return false;
    }

    private static long overlapMs(Utterance utterance, ShotRange shot) {
        long start = Math.max(utterance.startMs(), shot.startMs());
        long end = Math.min(utterance.endMs(), shot.endMs());
        return Math.max(0L, end - start);
    }

    /** ASR 原始文本可能带首尾空白与合并空格，进剧本前压平。 */
    private static String cleanText(String text) {
        return text.replaceAll("\\s+", " ").trim();
    }
}
