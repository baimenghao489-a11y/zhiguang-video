package com.stonewu.fusion.service.ai.reverse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.stonewu.fusion.service.ai.speech.VolcSpeechTranscribeService.Utterance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 对白时间轴对齐的单测。
 * <p>
 * 这一层替换的是「让模型自己决定台词属于哪个镜头」的自由发挥，因此断言要盯住三件事：
 * 一句台词只进一个镜头（现网就是同一句写进了相邻两镜）、重叠不足一半宁可丢弃、
 * 无声镜头必须返回空而不是留模型的臆造台词。
 */
class AsrDialogueAlignerTests {

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private static Utterance utterance(String speaker, long startMs, long endMs, String text) {
        return new Utterance(speaker, startMs, endMs, text);
    }

    private static AsrDialogueAligner.ShotRange shot(String startSec, String endSec) {
        return new AsrDialogueAligner.ShotRange(new BigDecimal(startSec), new BigDecimal(endSec));
    }

    @Test
    @DisplayName("整句落在镜头内时归属该镜")
    void assignsContainedUtterance() {
        var alignment = AsrDialogueAligner.align(
                List.of(utterance("1", 500, 1800, "这款真的绝了")),
                List.of(shot("0", "3"), shot("3", "6")));

        assertThat(alignment.assigned()).isEqualTo(1);
        assertThat(alignment.dropped()).isZero();
        assertThat(alignment.turnsOf(0)).extracting(AsrDialogueAligner.Turn::text)
                .containsExactly("这款真的绝了");
        assertThat(alignment.turnsOf(1)).isEmpty();
    }

    @Test
    @DisplayName("跨镜头的台词归重叠最大的那镜，不因单镜占比低而丢掉整句")
    void assignsCrossCutUtteranceToDominantShot() {
        // 1.0s-3.6s，镜头切点在 3.0s：前镜重叠 2.0s、后镜重叠 0.6s
        var alignment = AsrDialogueAligner.align(
                List.of(utterance("1", 1000, 3600, "我用了一个月")),
                List.of(shot("0", "3"), shot("3", "6")));

        assertThat(alignment.assigned()).isEqualTo(1);
        assertThat(alignment.turnsOf(0)).hasSize(1);
        assertThat(alignment.turnsOf(1)).isEmpty();
        int total = alignment.turnsOf(0).size() + alignment.turnsOf(1).size();
        assertThat(total).isEqualTo(1);
    }

    @Test
    @DisplayName("一句台词横跨 5 个快切镜头时仍归重叠最大的一镜，整句不丢")
    void keepsLongLineAcrossManyCuts() {
        // 每镜 1 秒，这句跨了 0-5 秒全程：单镜占比都只有 20%，按「过半」会整句丢失
        var shots = List.of(shot("0", "1"), shot("1", "2"), shot("2", "3"),
                shot("3", "4"), shot("4", "5"));
        var alignment = AsrDialogueAligner.align(
                List.of(utterance("3", 200, 4800, "赶上工厂破价活动，600克大罐，豆香奶香浓郁，冲调顺滑，平时很贵")),
                shots);

        assertThat(alignment.assigned()).isEqualTo(1);
        assertThat(alignment.dropped()).isZero();
        // 与 0-1s 镜重叠 800ms、其余各 1000ms：归第一个 1000ms 的镜头（镜2），重叠相等归先出现者
        int total = alignment.byShot().stream().mapToInt(List::size).sum();
        assertThat(total).isEqualTo(1);
    }

    @Test
    @DisplayName("恰好等长重叠时归先出现的镜头，阈值边界不抖动")
    void keepsExactHalfOverlap() {
        // 跨度 2.0s，正好一半在镜头内
        var alignment = AsrDialogueAligner.align(
                List.of(utterance("1", 2000, 4000, "半句")),
                List.of(shot("0", "3"), shot("3", "6")));
        // 与镜头一重叠 1.0s，与镜头二重叠 1.0s：严格大于比较下归先出现的镜头
        assertThat(alignment.assigned()).isEqualTo(1);
        assertThat(alignment.turnsOf(0)).hasSize(1);
        assertThat(alignment.turnsOf(1)).isEmpty();
    }

    @Test
    @DisplayName("完全落在镜头之外时丢弃")
    void dropsUtteranceOutsideAllShots() {
        var alignment = AsrDialogueAligner.align(
                List.of(utterance("1", 9000, 10000, "片尾彩蛋")),
                List.of(shot("0", "3"), shot("3", "6")));

        assertThat(alignment.assigned()).isZero();
        assertThat(alignment.dropped()).isEqualTo(1);
    }

    @Test
    @DisplayName("同镜多句按开始时间升序，保证剧本行顺序与画面时序一致")
    void sortsTurnsWithinShot() {
        var alignment = AsrDialogueAligner.align(
                List.of(
                        utterance("2", 2000, 2800, "第二句"),
                        utterance("1", 200, 900, "第一句"),
                        utterance("1", 1200, 1800, "第三句")),
                List.of(shot("0", "3")));

        assertThat(alignment.turnsOf(0)).extracting(AsrDialogueAligner.Turn::text)
                .containsExactly("第一句", "第三句", "第二句");
        assertThat(alignment.turnsOf(0)).extracting(AsrDialogueAligner.Turn::speakerId)
                .containsExactly("1", "1", "2");
    }

    @Test
    @DisplayName("空白转写文本被跳过，不计入归属也不计入丢弃")
    void skipsBlankText() {
        var alignment = AsrDialogueAligner.align(
                List.of(utterance("1", 200, 900, "   ")),
                List.of(shot("0", "3")));

        assertThat(alignment.assigned()).isZero();
        assertThat(alignment.dropped()).isZero();
    }

    @Test
    @DisplayName("没有转写结果或没有镜头时返回空结果而不抛异常")
    void handlesEmptyInputs() {
        assertThat(AsrDialogueAligner.align(null, List.of(shot("0", "3"))).assigned()).isZero();
        assertThat(AsrDialogueAligner.align(List.of(), List.of(shot("0", "3"))).assigned()).isZero();
        assertThat(AsrDialogueAligner.align(
                List.of(utterance("1", 0, 1000, "hi")), List.of()).assigned()).isZero();
        assertThat(AsrDialogueAligner.align(
                List.of(utterance("1", 0, 1000, "hi")), null).dropped()).isEqualTo(1);
    }

    @Test
    @DisplayName("coveredShots 统计有台词的镜头数")
    void countsCoveredShots() {
        var alignment = AsrDialogueAligner.align(
                List.of(utterance("1", 200, 900, "第一镜"), utterance("1", 4200, 5000, "第三镜")),
                List.of(shot("0", "3"), shot("3", "4"), shot("4", "6")));

        assertThat(alignment.coveredShots()).isEqualTo(2);
    }

    @Test
    @DisplayName("多句台词按行拼接，用换行而不是顿号分隔")
    void joinsTurnsByNewline() {
        var turns = List.of(
                new AsrDialogueAligner.Turn("1", "这款我用了一个月", 200, 900),
                new AsrDialogueAligner.Turn("2", "真的有用吗", 1200, 1800));

        String text = AsrDialogueAligner.toDialogueText(turns, Map.of("1", "女主", "2", "店员"));

        assertThat(text).isEqualTo("女主：这款我用了一个月\n店员：真的有用吗");
    }

    @Test
    @DisplayName("没有台词时返回 null，下游据此清空模型臆造的 dialogue")
    void returnsNullForEmptyTurns() {
        assertThat(AsrDialogueAligner.toDialogueText(List.of(), Map.of())).isNull();
        assertThat(AsrDialogueAligner.toDialogueText(null, null)).isNull();
    }

    @Test
    @DisplayName("角色名缺失时回落成「说话人N」，比兜底成画外音更接近事实")
    void fallsBackToIndexedSpeakerName() {
        assertThat(AsrDialogueAligner.resolveName("2", Map.of())).isEqualTo("说话人2");
        assertThat(AsrDialogueAligner.resolveName("2", Map.of("1", "女主"))).isEqualTo("说话人2");
        assertThat(AsrDialogueAligner.resolveName("说话人2", Map.of())).isEqualTo("说话人2");
        assertThat(AsrDialogueAligner.resolveName("2", Map.of("2", " "))).isEqualTo("说话人2");
        // 无编号说明音源不明，只能记为画外音
        assertThat(AsrDialogueAligner.resolveName(null, Map.of())).isEqualTo("画外音");
        assertThat(AsrDialogueAligner.resolveName("  ", Map.of())).isEqualTo("画外音");
    }

    @Test
    @DisplayName("角色映射优先用模型给出的称谓")
    void resolvesMappedName() {
        assertThat(AsrDialogueAligner.resolveName("1", Map.of("1", " 女主 "))).isEqualTo("女主");
    }

    @Test
    @DisplayName("模型台词的角色前缀能映射成 ASR 推断出的人名")
    void localizesModelSpeaker() {
        Map<String, String> names = Map.of("1", "女主", "2", "店员");

        assertThat(AsrDialogueAligner.normalizeSpeaker("说话人1", names)).isEqualTo("女主");
        assertThat(AsrDialogueAligner.normalizeSpeaker("1", names)).isEqualTo("女主");
        assertThat(AsrDialogueAligner.normalizeSpeaker(" 说话人2 ", names)).isEqualTo("店员");
    }

    @Test
    @DisplayName("映射不到时保留模型写的角色名，不硬改成编号")
    void keepsUnmappedModelSpeaker() {
        assertThat(AsrDialogueAligner.normalizeSpeaker("说话人9", Map.of("1", "女主")))
                .isEqualTo("说话人9");
        assertThat(AsrDialogueAligner.normalizeSpeaker("店长", Map.of()))
                .isEqualTo("店长");
        // 无前缀说明整句就是台词，由调用方按画外音处理
        assertThat(AsrDialogueAligner.normalizeSpeaker(null, Map.of())).isNull();
        assertThat(AsrDialogueAligner.normalizeSpeaker("  ", Map.of())).isNull();
    }

    @Test
    @DisplayName("模型台词与 ASR 已归属台词重复时判为冗余")
    void detectsDuplicateModelLine() {
        var asr = List.of("家人们，就今天，宁愿被扣工资，今天就要让厂长赔哭！");

        assertThat(AsrDialogueAligner.isRedundantByAsr("家人们就今天宁愿被扣工资今天就要让厂长赔哭", asr))
                .isTrue();
    }

    @Test
    @DisplayName("模型把一句台词按镜头切成的碎片，也判为冗余，避免断句残片进剧本")
    void detectsFragmentOfAsrLine() {
        var asr = List.of("家人们，就今天，宁愿被扣工资，今天就要让厂长赔哭！");

        assertThat(AsrDialogueAligner.isRedundantByAsr("家人们，就今天，", asr)).isTrue();
        assertThat(AsrDialogueAligner.isRedundantByAsr("宁愿被扣工资，", asr)).isTrue();
        assertThat(AsrDialogueAligner.isRedundantByAsr("今天就要让厂长赔哭！", asr)).isTrue();
    }

    @Test
    @DisplayName("ASR 只截到半句、模型写得更完整时同样判为冗余，保留 ASR 版本")
    void detectsLongerModelLine() {
        var asr = List.of("家人们，就今天");

        assertThat(AsrDialogueAligner.isRedundantByAsr(
                "家人们，就今天，宁愿被扣工资，今天就要让厂长赔哭！", asr)).isTrue();
    }

    @Test
    @DisplayName("ASR 没转写到的真台词必须保留，不能被误删")
    void keepsGenuineModelLine() {
        var asr = List.of("家人们，就今天，宁愿被扣工资");

        assertThat(AsrDialogueAligner.isRedundantByAsr("这个真的有用", asr)).isFalse();
        assertThat(AsrDialogueAligner.isRedundantByAsr("赶上工厂破价活动", asr)).isFalse();
    }

    @Test
    @DisplayName("过短台词只做全等比较，避免「好的」这类短语撞子串被误删")
    void shortLineUsesExactMatchOnly() {
        var asr = List.of("这个真的好用，你试试就知道");

        assertThat(AsrDialogueAligner.isRedundantByAsr("好用", asr)).isFalse();
        assertThat(AsrDialogueAligner.isRedundantByAsr("这个真的好用", asr)).isTrue();
    }

    @Test
    @DisplayName("ASR 为空时任何模型台词都不算冗余")
    void noAsrKeepsEverything() {
        assertThat(AsrDialogueAligner.isRedundantByAsr("随便一句", List.of())).isFalse();
        assertThat(AsrDialogueAligner.isRedundantByAsr("随便一句", null)).isFalse();
    }

    @Test
    @DisplayName("解析 speakers 数组得到编号到角色名的映射")
    void parsesSpeakerNames() throws Exception {
        var root = JSON.readTree("""
                {"speakers":[{"id":"1","name":"女主"},{"id":"2","name":"店员"}]}
                """);

        assertThat(AsrDialogueAligner.parseSpeakerNames(root))
                .containsExactly(Map.entry("1", "女主"), Map.entry("2", "店员"));
    }

    @Test
    @DisplayName("speakers 缺失/为空/字段不全时静默退化为空映射")
    void toleratesBrokenSpeakers() throws Exception {
        assertThat(AsrDialogueAligner.parseSpeakerNames(null)).isEmpty();
        assertThat(AsrDialogueAligner.parseSpeakerNames(JSON.readTree("{\"shots\":[]}"))).isEmpty();
        assertThat(AsrDialogueAligner.parseSpeakerNames(JSON.readTree("{\"speakers\":[]}"))).isEmpty();
        assertThat(AsrDialogueAligner.parseSpeakerNames(JSON.readTree("{\"speakers\":\"x\"}"))).isEmpty();
        assertThat(AsrDialogueAligner.parseSpeakerNames(
                JSON.readTree("{\"speakers\":[{\"id\":\"1\"},{\"name\":\"店员\"}]}"))).isEmpty();
    }
}
