package com.stonewu.fusion.service.storyboard;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.stonewu.fusion.common.BusinessException;
import com.stonewu.fusion.entity.project.Project;
import com.stonewu.fusion.entity.storyboard.Storyboard;
import com.stonewu.fusion.entity.storyboard.StoryboardItem;
import com.stonewu.fusion.service.project.ProjectService;
import com.stonewu.fusion.service.storage.MediaStorageService;
import com.stonewu.fusion.service.system.SystemConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 分镜镜头素材包服务
 * <p>
 * 背景：Seedance 2.0 的多模态参考支持「参考视频（可带音轨）」「参考音频」，但反推只产出文字分镜，
 * 没有可直接送给模型的素材。本服务按分镜镜头的时间区间，从项目原片裁出
 * <b>参考视频片段</b>、<b>音频片段</b>、<b>首帧截图</b>，上传存储并回写分镜 customData 缓存。
 * <p>
 * 关键约束（官方文档）：
 * <ul>
 *   <li>参考视频时长通常 4-15 秒（Seedance 2.5 可到 30 秒），过短/过长的镜头按上限裁切或跳过视频段</li>
 *   <li>模型只能访问公网地址，存储需能解析出公网 URL，否则该素材降级为空</li>
 * </ul>
 * 失败语义：任何一步失败都不抛异常，只返回已拿到的部分，绝不阻塞视频生成主流程。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StoryboardShotMaterialService {

    /** customData 中的素材缓存键 */
    public static final String KEY_VIDEO_URL = "materialVideoUrl";
    public static final String KEY_AUDIO_URL = "materialAudioUrl";
    public static final String KEY_FRAME_URL = "materialFrameUrl";
    /** 素材来源指纹：原片地址 + 时间区间，指纹不一致则重新裁切 */
    public static final String KEY_SIGNATURE = "materialSignature";

    private static final String SUB_DIR_PREFIX = "shot-materials/";

    /**
     * 素材产物版本号。改变切片编码/容器时递增，旧 customData 缓存自动失效。
     * v2：音频由 m4a(AAC) 改为 mp3（Seedance r2v 不接受 m4a）。
     */
    private static final String MATERIAL_VERSION = "v2";

    private final StoryboardService storyboardService;
    private final ProjectService projectService;
    private final MediaStorageService mediaStorageService;
    private final SystemConfigService systemConfigService;

    @Value("${shot-material.enabled:true}")
    private boolean enabled;
    @Value("${shot-material.ffmpeg-bin:ffmpeg}")
    private String ffmpegBin;
    /** 参考视频默认时长上限；复刻镜头可由 customData.maxClipSeconds 覆盖到 30 秒 */
    @Value("${shot-material.max-clip-seconds:15}")
    private int maxClipSeconds;
    /** 参考视频时长下限（低于此值不产出视频段） */
    @Value("${shot-material.min-clip-seconds:4}")
    private int minClipSeconds;
    /** 单个 ffmpeg 进程超时（秒） */
    @Value("${shot-material.ffmpeg-timeout-seconds:120}")
    private int ffmpegTimeoutSeconds;
    /** 生成时若无缓存，是否允许现场裁切（批量生成时会增加每镜几秒耗时） */
    @Value("${shot-material.auto-generate-on-demand:true}")
    private boolean autoGenerateOnDemand;

    /**
     * 素材包结果
     *
     * @param status  ready-已产出 / skipped-条件不满足 / failed-裁切失败
     * @param message 说明，便于排查与前端提示
     */
    public record ShotMaterial(Long storyboardItemId,
                               String videoUrl,
                               String audioUrl,
                               String firstFrameUrl,
                               BigDecimal startSec,
                               BigDecimal endSec,
                               String status,
                               String message) {

        public boolean hasAny() {
            return StrUtil.isNotBlank(videoUrl) || StrUtil.isNotBlank(audioUrl)
                    || StrUtil.isNotBlank(firstFrameUrl);
        }
    }

    /**
     * 为指定分镜镜头准备素材包（带缓存，重复调用不会重复裁切）。
     */
    public ShotMaterial ensureMaterials(Long storyboardItemId) {
        StoryboardItem item = storyboardService.getItemById(storyboardItemId);
        if (item == null) {
            throw new BusinessException("分镜条目不存在: " + storyboardItemId);
        }
        return ensureMaterials(item, false);
    }

    /**
     * 为分镜镜头准备素材包。
     *
     * @param force true 时忽略 customData 缓存强制重裁
     */
    public ShotMaterial ensureMaterials(StoryboardItem item, boolean force) {
        Long itemId = item.getId();
        if (!enabled) {
            return skipped(itemId, null, null, "素材包功能未启用（shot-material.enabled=false）");
        }

        JSONObject custom = parseCustom(item.getCustomData());
        BigDecimal startSec = getDecimal(custom, "startSec");
        BigDecimal endSec = getDecimal(custom, "endSec");
        if (startSec == null || endSec == null || endSec.compareTo(startSec) <= 0) {
            return skipped(itemId, startSec, endSec, "镜头缺少有效时间区间（customData.startSec/endSec），无法裁切素材");
        }

        String sourceVideoUrl = resolveSourceVideoUrl(item);
        if (StrUtil.isBlank(sourceVideoUrl)) {
            return skipped(itemId, startSec, endSec, "项目未记录反推来源视频（properties.sourceVideoUrl），无法裁切素材");
        }

        int clipLimit = resolveClipLimit(custom);
        String signature = buildSignature(sourceVideoUrl, startSec, endSec, clipLimit);
        boolean hasCached = StrUtil.isNotBlank(custom.getStr(KEY_VIDEO_URL))
                || StrUtil.isNotBlank(custom.getStr(KEY_AUDIO_URL))
                || StrUtil.isNotBlank(custom.getStr(KEY_FRAME_URL));
        // 注意：不能要求「视频片段存在」才算缓存命中——过短的镜头本来就没有视频段，
        // 否则每次调用都会重新裁切音频与首帧。
        if (!force && hasCached && signature.equals(custom.getStr(KEY_SIGNATURE))) {
            log.debug("[镜头素材] 命中缓存: itemId={}", itemId);
            return new ShotMaterial(itemId, custom.getStr(KEY_VIDEO_URL), custom.getStr(KEY_AUDIO_URL),
                    custom.getStr(KEY_FRAME_URL), startSec, endSec, "ready", "命中缓存");
        }

        String subDir = SUB_DIR_PREFIX + itemId;
        BigDecimal clipLen = endSec.subtract(startSec);
        List<String> notes = new ArrayList<>();

        // 1. 参考视频片段：参考视频有时长下限，过短的镜头只出音频与首帧
        String videoUrl = null;
        if (clipLen.compareTo(BigDecimal.valueOf(minClipSeconds)) < 0) {
            notes.add("镜头仅 " + clipLen.setScale(1, RoundingMode.HALF_UP).toPlainString()
                    + " 秒，短于参考视频下限 " + minClipSeconds + " 秒，未生成视频片段");
        } else {
            BigDecimal clipEnd = endSec;
            if (clipLen.compareTo(BigDecimal.valueOf(clipLimit)) > 0) {
                clipEnd = startSec.add(BigDecimal.valueOf(clipLimit));
                notes.add("镜头超过 " + clipLimit + " 秒，视频片段已截断到前 " + clipLimit + " 秒");
            }
            videoUrl = sliceVideo(sourceVideoUrl, startSec, clipEnd, subDir, itemId);
        }

        // 2. 音频片段：完整覆盖镜头区间（音频不截断）
        String audioUrl = sliceAudio(sourceVideoUrl, startSec, endSec, subDir, itemId);

        // 3. 首帧截图：用于首帧图参考，取镜头起点后 0.1 秒避免黑场/转场帧
        String frameUrl = snapshotFrame(sourceVideoUrl, startSec, subDir, itemId);

        if (StrUtil.isBlank(videoUrl) && StrUtil.isBlank(audioUrl) && StrUtil.isBlank(frameUrl)) {
            return new ShotMaterial(itemId, null, null, null, startSec, endSec, "failed",
                    "素材裁切全部失败，请检查 ffmpeg 是否可用与原片是否可访问");
        }

        // 回写缓存（成功项写入，失败项清掉旧值，避免下次误用已失效的地址）
        custom.set(KEY_SIGNATURE, signature);
        putOrRemove(custom, KEY_VIDEO_URL, videoUrl);
        putOrRemove(custom, KEY_AUDIO_URL, audioUrl);
        putOrRemove(custom, KEY_FRAME_URL, frameUrl);
        saveCustom(item, custom);

        String message = notes.isEmpty() ? "素材已生成" : String.join("；", notes);
        log.info("[镜头素材] 生成完成: itemId={}, video={}, audio={}, frame={}, 备注={}",
                itemId, StrUtil.isNotBlank(videoUrl), StrUtil.isNotBlank(audioUrl),
                StrUtil.isNotBlank(frameUrl), message);
        return new ShotMaterial(itemId, videoUrl, audioUrl, frameUrl, startSec, endSec, "ready", message);
    }

    /**
     * 生成链路取用入口：优先用「新鲜」的缓存；缓存缺失或已过期则重新裁切。任何失败返回 null（调用方降级）。
     * <p>
     * 注意必须校验签名：素材版本升级（如音频 m4a→mp3）后旧缓存仍存在，
     * 若不比对签名会继续把不合规格式送给模型。
     */
    public ShotMaterial prepareForGeneration(StoryboardItem item) {
        if (item == null) {
            return null;
        }
        ShotMaterial cached = freshCachedMaterials(item);
        if (cached != null) {
            return cached;
        }
        if (!enabled || !autoGenerateOnDemand) {
            return null;
        }
        try {
            return ensureMaterials(item, false);
        } catch (Exception e) {
            log.warn("[镜头素材] 生成前准备素材失败，降级为无素材生成: itemId={}, error={}",
                    item.getId(), e.getMessage());
            return null;
        }
    }

    /** 仅当缓存签名与当前「原片 + 时间区间 + 素材版本」一致时才返回，否则视为过期。 */
    private ShotMaterial freshCachedMaterials(StoryboardItem item) {
        JSONObject custom = parseCustom(item.getCustomData());
        String signature = custom.getStr(KEY_SIGNATURE);
        if (StrUtil.isBlank(signature)) {
            return null;
        }
        BigDecimal startSec = getDecimal(custom, "startSec");
        BigDecimal endSec = getDecimal(custom, "endSec");
        String sourceVideoUrl = resolveSourceVideoUrl(item);
        if (startSec == null || endSec == null || StrUtil.isBlank(sourceVideoUrl)) {
            return null;
        }
        if (!buildSignature(sourceVideoUrl, startSec, endSec, resolveClipLimit(custom)).equals(signature)) {
            log.info("[镜头素材] 缓存已过期（素材版本或时间区间变更），将重新裁切: itemId={}", item.getId());
            return null;
        }
        return cachedMaterials(item);
    }

    /** 读取 customData 里已缓存的素材（不触发裁切），用于生成链路快速取用。 */
    public ShotMaterial cachedMaterials(StoryboardItem item) {
        if (item == null) {
            return null;
        }
        JSONObject custom = parseCustom(item.getCustomData());
        String videoUrl = custom.getStr(KEY_VIDEO_URL);
        String audioUrl = custom.getStr(KEY_AUDIO_URL);
        String frameUrl = custom.getStr(KEY_FRAME_URL);
        if (StrUtil.isBlank(videoUrl) && StrUtil.isBlank(audioUrl) && StrUtil.isBlank(frameUrl)) {
            return null;
        }
        return new ShotMaterial(item.getId(), videoUrl, audioUrl, frameUrl,
                getDecimal(custom, "startSec"), getDecimal(custom, "endSec"), "ready", "缓存");
    }

    // ========== 裁切实现 ==========

    private String sliceVideo(String sourceVideoUrl, BigDecimal startSec, BigDecimal endSec,
                              String subDir, Long itemId) {
        Path out = newTempFile("shot-video-", ".mp4");
        try {
            List<String> cmd = new ArrayList<>(List.of(
                    ffmpegBin, "-y", "-v", "error",
                    "-ss", seconds(startSec), "-to", seconds(endSec),
                    "-i", sourceVideoUrl,
                    "-c:v", "libx264", "-preset", "veryfast", "-crf", "23",
                    "-c:a", "aac", "-b:a", "128k",
                    "-movflags", "+faststart",
                    out.toAbsolutePath().toString()));
            if (!runFfmpeg(cmd, out)) {
                return null;
            }
            return storeAndResolvePublicUrl(out, subDir, "mp4", "item" + itemId + "-ref");
        } finally {
            deleteQuietly(out);
        }
    }

    private String sliceAudio(String sourceVideoUrl, BigDecimal startSec, BigDecimal endSec,
                              String subDir, Long itemId) {
        // 实测：Seedance 2.0 的 r2v 模式不接受 m4a(AAC) 参考音频，报 content[n] audio format not valid，
        // 因此统一输出 mp3（libmp3lame，单声道 44.1k）。
        Path out = newTempFile("shot-audio-", ".mp3");
        try {
            List<String> cmd = new ArrayList<>(List.of(
                    ffmpegBin, "-y", "-v", "error",
                    "-ss", seconds(startSec), "-to", seconds(endSec),
                    "-i", sourceVideoUrl,
                    "-vn", "-ac", "1", "-ar", "44100", "-c:a", "libmp3lame", "-b:a", "128k",
                    out.toAbsolutePath().toString()));
            if (!runFfmpeg(cmd, out)) {
                return null;
            }
            return storeAndResolvePublicUrl(out, subDir, "mp3", "item" + itemId + "-audio");
        } finally {
            deleteQuietly(out);
        }
    }

    private String snapshotFrame(String sourceVideoUrl, BigDecimal startSec, String subDir, Long itemId) {
        Path out = newTempFile("shot-frame-", ".jpg");
        try {
            // 起点后 0.1 秒取帧，避开首帧黑场与转场过渡帧
            String seek = seconds(startSec.add(new BigDecimal("0.1")));
            List<String> cmd = new ArrayList<>(List.of(
                    ffmpegBin, "-y", "-v", "error",
                    "-ss", seek, "-i", sourceVideoUrl,
                    "-frames:v", "1", "-q:v", "2",
                    out.toAbsolutePath().toString()));
            if (!runFfmpeg(cmd, out)) {
                return null;
            }
            return storeAndResolvePublicUrl(out, subDir, "jpg", "item" + itemId + "-frame");
        } finally {
            deleteQuietly(out);
        }
    }

    /** 执行 ffmpeg，成功（退出码 0 且产物非空）返回 true。 */
    private boolean runFfmpeg(List<String> cmd, Path out) {
        try {
            Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            byte[] output = proc.getInputStream().readAllBytes();
            boolean finished = proc.waitFor(ffmpegTimeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                log.warn("[镜头素材] ffmpeg 超时（{}s）: {}", ffmpegTimeoutSeconds, StrUtil.sub(cmd.toString(), 0, 300));
                return false;
            }
            if (proc.exitValue() != 0 || !Files.exists(out) || Files.size(out) == 0) {
                log.warn("[镜头素材] ffmpeg 失败: exit={}, output={}, cmd={}",
                        proc.exitValue(), new String(output).substring(0, Math.min(400, output.length)),
                        StrUtil.sub(cmd.toString(), 0, 300));
                return false;
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            log.warn("[镜头素材] ffmpeg 调用异常: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 上传并解析公网地址。多模态模型只能访问公网 URL，解析不到时降级为空（不返回相对路径，
     * 否则会以不可访问地址提交给模型，报错更难排查）。
     */
    private String storeAndResolvePublicUrl(Path file, String subDir, String ext, String namePrefix) {
        try {
            String stored = mediaStorageService.storeFile(file, subDir, ext);
            String publicUrl = systemConfigService.resolvePublicUrl(stored);
            if (StrUtil.isBlank(publicUrl)) {
                log.warn("[镜头素材] 存储未配置公网地址，素材 {} 不可被模型访问，已降级跳过", stored);
                return null;
            }
            return publicUrl;
        } catch (Exception e) {
            log.warn("[镜头素材] 上传失败({}): {}", namePrefix, e.getMessage());
            return null;
        }
    }

    // ========== 辅助 ==========

    private String resolveSourceVideoUrl(StoryboardItem item) {
        if (item.getStoryboardId() == null) {
            return null;
        }
        try {
            Storyboard storyboard = storyboardService.getById(item.getStoryboardId());
            if (storyboard == null || storyboard.getProjectId() == null) {
                return null;
            }
            Project project = projectService.getById(storyboard.getProjectId());
            if (project == null || StrUtil.isBlank(project.getProperties())) {
                return null;
            }
            return JSONUtil.parseObj(project.getProperties()).getStr("sourceVideoUrl");
        } catch (Exception e) {
            log.debug("[镜头素材] 解析原片地址失败: {}", e.getMessage());
            return null;
        }
    }

    private String buildSignature(String sourceVideoUrl, BigDecimal startSec, BigDecimal endSec,
                                  int clipLimit) {
        // 带上素材格式版本号与本次生效的截断上限：产物格式/上限变更时旧缓存自动失效
        return MATERIAL_VERSION + "#" + sourceVideoUrl + "#" + seconds(startSec) + "-" + seconds(endSec)
                + "#" + clipLimit;
    }

    /**
     * 单个镜头的视频片段上限。
     * <p>
     * 复刻工作台单次直出可到 30 秒，因此物化时会在 customData 写入 maxClipSeconds；
     * 普通反推分镜没有该字段，沿用全局配置（兼容只支持 15 秒参考视频的模型）。
     */
    private int resolveClipLimit(JSONObject custom) {
        Integer override = custom == null ? null : custom.getInt("maxClipSeconds");
        if (override == null || override <= 0) {
            return maxClipSeconds;
        }
        return Math.max(minClipSeconds, override);
    }

    private String seconds(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private Path newTempFile(String prefix, String suffix) {
        try {
            return Files.createTempFile(prefix, suffix);
        } catch (IOException e) {
            throw new BusinessException("创建临时文件失败: " + e.getMessage());
        }
    }

    private void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // 清理失败不影响主流程
        }
    }

    private JSONObject parseCustom(String customData) {
        if (StrUtil.isBlank(customData) || !JSONUtil.isTypeJSONObject(customData)) {
            return new JSONObject();
        }
        try {
            return JSONUtil.parseObj(customData);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private void saveCustom(StoryboardItem item, JSONObject custom) {
        try {
            item.setCustomData(custom.toString());
            storyboardService.updateItem(item);
        } catch (Exception e) {
            log.warn("[镜头素材] 回写 customData 失败（素材仍可用）: itemId={}, error={}",
                    item.getId(), e.getMessage());
        }
    }

    private BigDecimal getDecimal(JSONObject json, String key) {
        Object value = json.get(key);
        if (value == null || value instanceof cn.hutool.json.JSONNull) {
            return null;
        }
        try {
            return new BigDecimal(String.valueOf(value));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 有值则写入，空值则删除该键（避免 customData 里留下 null 键） */
    private void putOrRemove(JSONObject json, String key, String value) {
        if (StrUtil.isBlank(value)) {
            json.remove(key);
        } else {
            json.set(key, value);
        }
    }

    private ShotMaterial skipped(Long itemId, BigDecimal startSec, BigDecimal endSec, String message) {
        log.info("[镜头素材] 跳过: itemId={}, 原因={}", itemId, message);
        return new ShotMaterial(itemId, null, null, null, startSec, endSec, "skipped", message);
    }
}
