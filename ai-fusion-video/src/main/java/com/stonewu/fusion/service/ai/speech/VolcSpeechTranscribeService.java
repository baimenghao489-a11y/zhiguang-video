package com.stonewu.fusion.service.ai.speech;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 火山引擎 BigASR「录音文件识别-标准版」（volc.bigasr.auc）转写服务。
 * <p>
 * 背景：方舟的视频理解只抽帧、不处理音频轨（官方文档明确「暂不支持对视频文件中的
 * 音频信息进行理解」），反推链路拿不到口播/画外音。这里用 ffmpeg 抽出音轨，
 * 送 BigASR 转写成带说话人分离与毫秒级时间戳的文字稿，供反推提示词按镜头对齐台词。
 * <p>
 * 鉴权用 X-Api-Key（API Key，与豆包 TTS 同一把）；未配置时降级为 X-Api-App-Key + X-Api-Access-Key。
 * 实现参照 parse_video 项目的 asr_service.py（2026-10-28 已用同凭证直连实测通过）。
 * <p>
 * 失败语义：任何环节失败（ffmpeg 缺失、凭证未配、接口异常、超时）一律返回 Optional.empty()，
 * 由调用方降级为「无文字稿反推」，绝不阻塞主流程。
 */
@Slf4j
@Service
public class VolcSpeechTranscribeService {

    private static final String SUBMIT_URL = "https://openspeech.bytedance.com/api/v3/auc/bigmodel/submit";
    private static final String QUERY_URL = "https://openspeech.bytedance.com/api/v3/auc/bigmodel/query";
    private static final String RESOURCE_ID = "volc.bigasr.auc";
    /** 提交成功 */
    private static final String CODE_OK = "20000000";
    /** 处理中（轮询继续） */
    private static final String CODE_RUNNING_1 = "20000001";
    private static final String CODE_RUNNING_2 = "20000002";
    /** 单次转写的音频时长上限（秒），防超长视频拖垮反推节奏 */
    private static final long MAX_AUDIO_SECONDS = 600;
    /** 文字稿注入提示词的长度上限（字符），超出截断 */
    private static final int TRANSCRIPT_MAX_CHARS = 6000;
    /** ffmpeg 抽音轨的进程超时 */
    private static final Duration FFMPEG_TIMEOUT = Duration.ofMinutes(5);

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    @Value("${speech.bytedance.enabled:true}")
    private boolean enabled;
    @Value("${speech.bytedance.api-key:}")
    private String apiKey;
    @Value("${speech.bytedance.app-id:}")
    private String appId;
    @Value("${speech.bytedance.token:}")
    private String token;
    @Value("${speech.bytedance.ffmpeg-bin:ffmpeg}")
    private String ffmpegBin;
    @Value("${speech.bytedance.poll-seconds:180}")
    private int pollSeconds;

    /** 单句转写结果：说话人编号 + 毫秒时间戳 + 原文 */
    public record Utterance(String speaker, long startMs, long endMs, String text) {
    }

    public record TranscribeResult(List<Utterance> utterances, String fullText) {
    }

    /** 提交成功后拿到任务 ID 与链路 ID（轮询时要带上） */
    private record SubmitAck(String taskId, String logId) {
    }

    private record QueryAck(String code, String message, JsonNode data) {
    }

    /**
     * 转写一个视频 URL 的音轨。任何失败返回 empty，不抛异常。
     *
     * @param videoUrl 带签名的可访问视频地址（需能被 ffmpeg 直接读取）
     */
    public Optional<TranscribeResult> transcribeVideo(String videoUrl) {
        if (!enabled) {
            log.debug("[VolcAsr] 未启用（speech.bytedance.enabled=false），跳过转写");
            return Optional.empty();
        }
        if ((apiKey == null || apiKey.isBlank()) && (appId == null || appId.isBlank())) {
            log.warn("[VolcAsr] 未配置 speech.bytedance.api-key/app-id，跳过语音转写");
            return Optional.empty();
        }
        Path wav = null;
        try {
            wav = extractAudio(videoUrl);
            if (wav == null) {
                return Optional.empty();
            }
            return Optional.ofNullable(transcribeWav(wav));
        } catch (Throwable e) {
            log.warn("[VolcAsr] 语音转写失败，降级为无文字稿反推: {}", e.getMessage());
            return Optional.empty();
        } finally {
            if (wav != null) {
                try {
                    Files.deleteIfExists(wav);
                } catch (IOException ignored) {
                    // 临时文件清理失败不影响主流程
                }
            }
        }
    }

    /** 把转写结果格式化成注入用户消息的文字稿小节。 */
    public String buildTranscriptSection(TranscribeResult result) {
        if (result == null || result.utterances() == null || result.utterances().isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder("【语音转写文字稿】以下是参考视频音轨的语音识别结果，"
                + "每行格式为 [开始秒-结束秒] 说话人编号：台词原文：\n");
        for (Utterance u : result.utterances()) {
            sb.append(String.format("[%.1f-%.1fs] 说话人%s：%s%n",
                    u.startMs() / 1000.0, u.endMs() / 1000.0,
                    u.speaker() == null ? "?" : u.speaker(), u.text()));
        }
        String section = sb.toString();
        if (section.length() > TRANSCRIPT_MAX_CHARS) {
            section = section.substring(0, TRANSCRIPT_MAX_CHARS) + "\n（文字稿过长已截断）";
        }
        return section;
    }

    /** ffmpeg 从视频 URL 抽取 16k 单声道 wav；失败返回 null。 */
    private Path extractAudio(String videoUrl) throws IOException, InterruptedException {
        Path wav = Files.createTempFile("reverse-asr-", ".wav");
        List<String> cmd = List.of(
                ffmpegBin, "-y", "-v", "error",
                "-i", videoUrl,
                "-vn", "-ac", "1", "-ar", "16000", "-acodec", "pcm_s16le",
                "-t", String.valueOf(MAX_AUDIO_SECONDS),
                wav.toAbsolutePath().toString());
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        byte[] output = proc.getInputStream().readAllBytes();
        boolean finished = proc.waitFor(FFMPEG_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        if (!finished || proc.exitValue() != 0 || Files.size(wav) == 0) {
            log.warn("[VolcAsr] ffmpeg 抽取音轨失败: exit={}, output={}",
                    finished ? proc.exitValue() : -1,
                    new String(output).substring(0, Math.min(500, output.length)));
            Files.deleteIfExists(wav);
            return null;
        }
        return wav;
    }

    /** 提交 + 轮询，返回转写结果；失败返回 null。 */
    private TranscribeResult transcribeWav(Path wav) throws IOException, InterruptedException {
        SubmitAck ack = submit(wav);
        if (ack == null) {
            return null;
        }
        long deadline = System.currentTimeMillis() + pollSeconds * 1000L;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(2000);
            QueryAck ack2 = query(ack.taskId(), ack.logId());
            if (ack2 == null) {
                return null;
            }
            if (CODE_OK.equals(ack2.code())) {
                return parseResult(ack2.data());
            }
            if (!CODE_RUNNING_1.equals(ack2.code()) && !CODE_RUNNING_2.equals(ack2.code())) {
                log.warn("[VolcAsr] 转写任务失败: code={}, message={}", ack2.code(), ack2.message());
                return null;
            }
        }
        log.warn("[VolcAsr] 转写轮询超时（{}s），降级为无文字稿反推", pollSeconds);
        return null;
    }

    private SubmitAck submit(Path wav) throws IOException, InterruptedException {
        String taskId = UUID.randomUUID().toString();
        String audioBase64 = Base64.getEncoder().encodeToString(Files.readAllBytes(wav));
        var request = mapper.createObjectNode();
        request.putObject("user").put("uid", "fusion_reverse");
        var audio = request.putObject("audio");
        audio.put("data", audioBase64);
        audio.put("format", "wav");
        audio.put("rate", 16000);
        audio.put("bits", 16);
        audio.put("channel", 1);
        var req = request.putObject("request");
        req.put("model_name", "bigmodel");
        req.put("enable_channel_split", true);
        req.put("enable_ddc", true);
        req.put("enable_speaker_info", true);
        req.put("enable_punc", true);
        req.put("enable_itn", true);
        req.putObject("corpus").put("correct_table_name", "").put("context", "");

        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(SUBMIT_URL))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .header("X-Api-Resource-Id", RESOURCE_ID)
                .header("X-Api-Request-Id", taskId)
                .header("X-Api-Sequence", "-1")
                .headers(authHeaders())
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(request)))
                .build();
        HttpResponse<String> resp = http.send(httpRequest, HttpResponse.BodyHandlers.ofString());
        String code = header(resp, "X-Api-Status-Code");
        if (!CODE_OK.equals(code)) {
            log.warn("[VolcAsr] 提交转写任务失败: code={}, message={}",
                    code, header(resp, "X-Api-Message"));
            return null;
        }
        return new SubmitAck(taskId, header(resp, "X-Tt-Logid"));
    }

    private QueryAck query(String taskId, String logId) throws IOException, InterruptedException {
        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(QUERY_URL))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("X-Api-Resource-Id", RESOURCE_ID)
                .header("X-Api-Request-Id", taskId)
                .header("X-Api-Sequence", "-1")
                .header("X-Tt-Logid", logId == null ? "" : logId)
                .headers(authHeaders())
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        HttpResponse<String> resp = http.send(httpRequest, HttpResponse.BodyHandlers.ofString());
        String code = header(resp, "X-Api-Status-Code");
        if (code.isBlank()) {
            log.warn("[VolcAsr] 查询转写任务无状态码返回");
            return null;
        }
        JsonNode data = CODE_OK.equals(code) ? mapper.readTree(resp.body()) : null;
        return new QueryAck(code, header(resp, "X-Api-Message"), data);
    }

    private String header(HttpResponse<String> resp, String name) {
        return resp.headers().firstValue(name).orElse("");
    }

    /** 新版 X-Api-Key 鉴权优先；未配置时回退旧版 AppKey + AccessToken 成对鉴权。 */
    private String[] authHeaders() {
        if (apiKey != null && !apiKey.isBlank()) {
            return new String[]{"X-Api-Key", apiKey};
        }
        return new String[]{"X-Api-App-Key", appId, "X-Api-Access-Key", token};
    }

    private TranscribeResult parseResult(JsonNode data) {
        JsonNode result = data.path("result");
        List<Utterance> list = new ArrayList<>();
        for (JsonNode item : result.path("utterances")) {
            String text = item.path("text").asText("");
            if (text.isBlank()) {
                continue;
            }
            list.add(new Utterance(
                    item.path("additions").path("speaker").asText(null),
                    item.path("start_time").asLong(0),
                    item.path("end_time").asLong(0),
                    text.trim()));
        }
        if (list.isEmpty()) {
            log.info("[VolcAsr] 转写完成但没有有效语句（可能视频无人声）");
        } else {
            log.info("[VolcAsr] 转写完成: utterances={}", list.size());
        }
        return new TranscribeResult(list, result.path("text").asText(""));
    }
}
