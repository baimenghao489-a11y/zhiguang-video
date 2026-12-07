package com.stonewu.fusion.service.ai.reverse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.stonewu.fusion.service.ai.reverse.ReverseVideoDtos.ReverseShot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 镜头卡台词 → 剧本行的单测。
 * <p>
 * 现网缺陷：反推写入的剧本里每一句台词都是 {@code type=3}（画外音），
 * 前端说话人列显示「画外音」，有台词的镜头读起来像旁白。
 * 根因是这里无条件写 {@code type("3")}，与台词本身有没有角色无关。
 * 下面几条断言把「有角色名必须是对白」钉死，防止回退。
 */
class ReferenceVideoReverseDialogueTests {

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private ReferenceVideoReverseService service;

    @BeforeEach
    void setUp() {
        service = new ReferenceVideoReverseService(
                null, null, null, null, null, null, null, null, null);
        ReflectionTestUtils.setField(service, "videoFps", 5.0);
        ReflectionTestUtils.setField(service, "maxTokens", 393216);
    }

    /** 只填台词相关字段的镜头卡，其余留空。 */
    private static ReverseShot shot(String dialogue, String action, String onScreenText) {
        return new ReverseShot(1, null, null, null, null, null, null,
                "画面描述", null, action, null, null, dialogue, onScreenText,
                null, null, null, null, null, null);
    }

    private static List<JsonNode> elements(ReferenceVideoReverseService service, ReverseShot shot)
            throws Exception {
        String json = service.dialoguesJson(shot);
        assertThat(json).isNotNull();
        List<JsonNode> result = new ArrayList<>();
        JSON.readTree(json).forEach(result::add);
        return result;
    }

    @Test
    @DisplayName("有角色名的台词记对白（type=1），不再一律记画外音")
    void realCharacterIsDialogue() throws Exception {
        var elements = elements(service, shot("女主：这款我用了一个月", null, null));

        assertThat(elements).hasSize(1);
        assertThat(elements.get(0).path("type").asText()).isEqualTo("1");
        assertThat(elements.get(0).path("character").asText()).isEqualTo("女主");
        assertThat(elements.get(0).path("content").asText()).isEqualTo("这款我用了一个月");
    }

    @Test
    @DisplayName("多行台词逐行拆成独立剧本行，各自保留说话人")
    void splitsMultiLineDialogue() throws Exception {
        var elements = elements(service, shot("女主：真的有用吗\n店员：您试一周就知道", null, null));

        assertThat(elements).hasSize(2);
        assertThat(elements.get(0).path("type").asText()).isEqualTo("1");
        assertThat(elements.get(0).path("character").asText()).isEqualTo("女主");
        assertThat(elements.get(0).path("content").asText()).isEqualTo("真的有用吗");
        assertThat(elements.get(1).path("character").asText()).isEqualTo("店员");
        assertThat(elements.get(1).path("content").asText()).isEqualTo("您试一周就知道");
        assertThat(elements).extracting(node -> node.path("sortOrder").asInt())
                .containsExactly(0, 1);
    }

    @Test
    @DisplayName("ASR 编号角色名也记对白：它代表画面里某个具体的人")
    void indexedSpeakerIsDialogue() throws Exception {
        var elements = elements(service, shot("说话人2：这个多少钱", null, null));

        assertThat(elements.get(0).path("type").asText()).isEqualTo("1");
        assertThat(elements.get(0).path("character").asText()).isEqualTo("说话人2");
    }

    @Test
    @DisplayName("无名声源记画外音（type=3）")
    void narratorStaysVoiceOver() throws Exception {
        var elements = elements(service, shot("画外音：别再交智商税了", null, null));

        assertThat(elements.get(0).path("type").asText()).isEqualTo("3");
        assertThat(elements.get(0).path("character").asText()).isEqualTo("画外音");
    }

    @Test
    @DisplayName("拆不出角色名的整句同样按画外音处理，不硬编角色")
    void unsplittableLineIsVoiceOver() throws Exception {
        var elements = elements(service, shot("别再交智商税了", null, null));

        assertThat(elements.get(0).path("type").asText()).isEqualTo("3");
        assertThat(elements.get(0).path("character").asText()).isEqualTo("画外音");
        assertThat(elements.get(0).path("content").asText()).isEqualTo("别再交智商税了");
    }

    @Test
    @DisplayName("V.O. 标记视为画外音")
    void voMarkerIsVoiceOver() throws Exception {
        var elements = elements(service, shot("V.O.：三天见效", null, null));

        assertThat(elements.get(0).path("type").asText()).isEqualTo("3");
    }

    @Test
    @DisplayName("台词正文里的全角冒号不会被当成角色分隔符")
    void keepsColonInsideLineBody() throws Exception {
        var elements = elements(service, shot("女主：客服说：随时可退", null, null));

        assertThat(elements.get(0).path("character").asText()).isEqualTo("女主");
        assertThat(elements.get(0).path("content").asText()).isEqualTo("客服说：随时可退");
    }

    @Test
    @DisplayName("剧本行顺序为 动作 → 对白 → 字幕，sortOrder 连续")
    void ordersActionDialogueSubtitle() throws Exception {
        var elements = elements(service, shot("女主：好用", "抬手把瓶身转向镜头", "限时 5 折"));

        assertThat(elements).hasSize(3);
        assertThat(elements).extracting(node -> node.path("type").asText())
                .containsExactly("2", "1", "4");
        assertThat(elements).extracting(node -> node.path("sortOrder").asInt())
                .containsExactly(0, 1, 2);
        assertThat(elements.get(2).path("content").asText()).isEqualTo("字幕：限时 5 折");
    }

    @Test
    @DisplayName("空台词的行被跳过，不产生空剧本行")
    void skipsBlankLines() throws Exception {
        var elements = elements(service, shot("女主：好用\n\n   \n店员：确实", null, null));

        assertThat(elements).hasSize(2);
    }

    @Test
    @DisplayName("完全没有内容的镜头不产生剧本行")
    void returnsNullWhenNothingToWrite() {
        assertThat(service.dialoguesJson(shot(null, null, null))).isNull();
        assertThat(service.dialoguesJson(shot("  ", "  ", "  "))).isNull();
    }

    // ===== 提示词台词同步：ASR 定权后，提示词里的半句要换成整句 =====

    @Test
    @DisplayName("提示词里的半句被替换成 ASR 定权后的整句")
    void syncsPromptSpeechWithAsrLine() {
        String prompt = "厂长近景，身体前倾，眉头紧锁；开口说{马上改回去，}";

        String synced = service.syncPromptSpeech(prompt, List.of("马上改回去，不改直接走人！"));

        assertThat(synced).contains("{马上改回去，不改直接走人！}");
        assertThat(synced).doesNotContain("{马上改回去，}");
        assertThat(synced).contains("厂长近景");
    }

    @Test
    @DisplayName("提示词没有花括号时追加台词，保证生成时人物发声")
    void appendsSpeechWhenNoBlock() {
        String synced = service.syncPromptSpeech("员工面向镜头，嘴唇微张。", List.of("这个真的有用"));

        assertThat(synced).isEqualTo("员工面向镜头，嘴唇微张。开口说{这个真的有用}");
    }

    @Test
    @DisplayName("同镜两句台词按顺序填入两个花括号")
    void fillsMultipleBlocks() {
        String prompt = "两人对话，开口说{第一句}，随后另一人开口说{第二句}";

        String synced = service.syncPromptSpeech(prompt, List.of("完整第一句内容", "完整第二句内容"));

        assertThat(synced).contains("{完整第一句内容}");
        assertThat(synced).contains("{完整第二句内容}");
    }

    @Test
    @DisplayName("花括号比台词多时，多余的块被摘掉，避免同一句念两遍")
    void removesExtraBlocks() {
        String prompt = "开口说{半句}，随后又说{重复的半句}";

        String synced = service.syncPromptSpeech(prompt, List.of("完整的一句台词"));

        assertThat(synced).contains("{完整的一句台词}");
        assertThat(synced).doesNotContain("重复的半句");
    }

    @Test
    @DisplayName("台词比花括号多时补写剩余台词，否则第二句只存在于剧本里")
    void appendsRemainingSpeeches() {
        String prompt = "员工特写，面对镜头，开口说{想要的}";

        String synced = service.syncPromptSpeech(prompt,
                List.of("想要的抓紧抢，手慢无！", "今天下单还送小样"));

        assertThat(synced).contains("{想要的抓紧抢，手慢无！}");
        assertThat(synced).contains("{今天下单还送小样}");
    }

    @Test
    @DisplayName("没有台词时提示词原样返回，交给冗余清理处理")
    void leavesPromptWhenNoSpeech() {
        String prompt = "员工面向镜头微笑。";

        assertThat(service.syncPromptSpeech(prompt, List.of())).isEqualTo(prompt);
        assertThat(service.syncPromptSpeech(prompt, null)).isEqualTo(prompt);
    }

    @Test
    @DisplayName("提示词为空时至少产出可发声的指令")
    void buildsPromptFromScratch() {
        assertThat(service.syncPromptSpeech(null, List.of("这款很好用")))
                .isEqualTo("人物开口说{这款很好用}");
        assertThat(service.syncPromptSpeech("  ", List.of("这款很好用")))
                .isEqualTo("人物开口说{这款很好用}");
    }

    // ===== 提示词清理：台词被去重删掉后，残留的花括号必须一起摘掉 =====

    @Test
    @DisplayName("删掉冗余台词时同步摘除提示词里的花括号与「开口说」")
    void stripsRedundantSpeechFromPrompt() {
        String prompt = "年轻员工面向镜头，眉头蹙起，开口说{家人们，就今天，宁愿被扣工资}，神情转为坚定。";

        String cleaned = service.stripRedundantSpeech(prompt,
                List.of("家人们，就今天，"));

        assertThat(cleaned).doesNotContain("{");
        assertThat(cleaned).doesNotContain("开口说");
        assertThat(cleaned).contains("神情转为坚定");
    }

    @Test
    @DisplayName("花括号内容与冗余句完全一致时也被摘除")
    void stripsExactMatchBlock() {
        String cleaned = service.stripRedundantSpeech(
                "中年女性双手各托一罐产品，开口说{赶上工厂破价活动}", List.of("赶上工厂破价活动"));

        assertThat(cleaned).doesNotContain("赶上工厂破价活动");
        assertThat(cleaned).contains("双手各托一罐产品");
    }

    @Test
    @DisplayName("对不上号的花括号原样保留，不误删别镜台词")
    void keepsUnrelatedSpeechBlock() {
        String prompt = "员工面向镜头，开口说{这个真的有用}，随即转身。";

        String cleaned = service.stripRedundantSpeech(prompt, List.of("家人们，就今天，"));

        assertThat(cleaned).isEqualTo(prompt);
    }

    @Test
    @DisplayName("没有冗余台词时提示词原样返回")
    void leavesPromptWhenNoRedundant() {
        String prompt = "员工面向镜头，开口说{这个真的有用}。";

        assertThat(service.stripRedundantSpeech(prompt, List.of())).isEqualTo(prompt);
        assertThat(service.stripRedundantSpeech(prompt, null)).isEqualTo(prompt);
        assertThat(service.stripRedundantSpeech(null, List.of("x"))).isNull();
    }
}
