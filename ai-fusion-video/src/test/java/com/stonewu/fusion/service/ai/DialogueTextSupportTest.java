package com.stonewu.fusion.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DialogueTextSupport} 单测：台词解析与漏写判定
 */
class DialogueTextSupportTest {

    @Test
    @DisplayName("解析「角色名：台词」")
    void parseSingleLine() {
        List<DialogueTextSupport.Line> lines = DialogueTextSupport.parse("男主：这款我用了一个月");
        assertEquals(1, lines.size());
        assertEquals("男主", lines.get(0).speaker());
        assertEquals("这款我用了一个月", lines.get(0).speech());
    }

    @Test
    @DisplayName("解析多人多句（分号分隔）")
    void parseMultiSpeaker() {
        List<DialogueTextSupport.Line> lines = DialogueTextSupport.parse("男主：我终于找到你了；女孩：别再丢下我");
        assertEquals(2, lines.size());
        assertEquals("男主", lines.get(0).speaker());
        assertEquals("女孩", lines.get(1).speaker());
        assertEquals("女孩：别再丢下我", lines.get(1).text());
    }

    @Test
    @DisplayName("无冒号时整段视为台词，说话人为空")
    void parseWithoutSpeaker() {
        List<DialogueTextSupport.Line> lines = DialogueTextSupport.parse("插上手机就能存");
        assertEquals(1, lines.size());
        assertEquals(null, lines.get(0).speaker());
        assertEquals("插上手机就能存", lines.get(0).text());
    }

    @Test
    @DisplayName("台词被花括号/标点包裹、或句子被逗号断开时仍判定为已写入")
    void containsSpeechLenient() {
        assertTrue(DialogueTextSupport.containsSpeech("人物开口说{这款我用了一个月}，表情自然。", "这款我用了一个月"));
        assertTrue(DialogueTextSupport.containsSpeech("对白：男主：这款，我用了，一个月。", "这款我用了一个月"));
        assertFalse(DialogueTextSupport.containsSpeech("人物开口说台词。", "这款我用了一个月"));
    }

    @Test
    @DisplayName("只返回漏写的台词，已写入的不重复补")
    void missingFromOnlyReturnsMissing() {
        String prompt = "男主推门而入，开口说{我终于找到你了}，镜头缓慢推近。";
        String dialogue = "男主：我终于找到你了；女孩：别再丢下我";
        List<DialogueTextSupport.Line> missing = DialogueTextSupport.missingFrom(prompt, dialogue);
        assertEquals(1, missing.size());
        assertEquals("女孩：别再丢下我", missing.get(0).text());
    }

    @Test
    @DisplayName("台词正文里夹着「说话人N：」分轨标记时仍判定为已写入")
    void containsSpeechToleratesInlineSpeakerLabel() {
        // 反推产出的真实写法：两个说话人之间用句号而非分号，标记会残留在第一句正文里
        String dialogue = "说话人2：孩子从出生到现在的照片视频。说话人3：占了100多个G，删哪张都舍不得。";
        String prompt = "手机屏幕填满画面。画外音：{孩子从出生到现在的照片视频，占了100多个G，删哪张都舍不得。}";

        assertTrue(DialogueTextSupport.missingFrom(prompt, dialogue).isEmpty(),
                "同一句台词只是分轨标记写法不同，不应判为漏写，实际漏写："
                        + DialogueTextSupport.missingFrom(prompt, dialogue));

        // 逗号连接的分轨标记同样要能容忍
        assertTrue(DialogueTextSupport.containsSpeech(
                "画外音：{平时孩子私密视频存里，也不怕被人看见。}",
                "平时孩子私密视频存里，说话人3：也不怕被人看见。"));
    }

    @Test
    @DisplayName("真的没写进提示词时仍然报漏写")
    void realMissingStillDetected() {
        assertTrue(DialogueTextSupport.missingFrom(
                "手机屏幕填满画面，照片匀速放大至满屏。", "说话人5：画质无压缩。").size() == 1);
    }

    @Test
    @DisplayName("空台词/空提示词的边界")
    void handleBlank() {
        assertTrue(DialogueTextSupport.missingFrom("任意提示词", "").isEmpty());
        assertTrue(DialogueTextSupport.missingFrom("任意提示词", null).isEmpty());
        assertFalse(DialogueTextSupport.containsSpeech(null, "台词"));
        assertFalse(DialogueTextSupport.containsSpeech("提示词", ""));
    }
}
