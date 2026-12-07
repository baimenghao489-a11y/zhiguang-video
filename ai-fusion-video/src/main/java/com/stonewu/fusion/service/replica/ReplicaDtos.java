package com.stonewu.fusion.service.replica;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/** 复刻工作台传输结构。 */
public final class ReplicaDtos {

    private ReplicaDtos() {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class JobSummary {
        private Long id;
        private Long userId;
        private Long groupId;
        private Long projectId;
        private Long modelId;
        private String sourceVideoUrl;
        private String sourceVideoName;
        private Long sourceVideoSize;
        private BigDecimal sourceVideoDuration;
        private String sourceVideoCoverUrl;
        private String projectName;
        private String category;
        private String platform;
        private String extraRequirement;
        private String projectType;
        private String aspectRatio;
        private String artStyle;
        private String status;
        private String stage;
        private Integer progress;
        private String errorMessage;
        private Long currentBlueprintId;
        private String resultVideoUrl;
        private String resultCoverUrl;
        private List<GeneratedSegment> generatedSegments;
        private LocalDateTime createTime;
        private LocalDateTime updateTime;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class JobDetail {
        private JobSummary job;
        private String videoUrl;
        private Blueprint originalBlueprint;
        private Blueprint adaptedBlueprint;
        /** 待确认的新剧本草稿（生成后先落草稿，用户点「采纳」才覆盖正式蓝图）。 */
        private Blueprint draftBlueprint;
        /** 草稿相对原片的变更摘要，供预览区快速判断改了什么。 */
        private String draftSummary;
        private List<ElementView> elements;
        private List<BlueprintVersion> versions;
        private List<ChatMessage> conversation;
    }

    /** 工作台对话消息，刷新页面后按此恢复聊天记录。 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ChatMessage {
        private String role;
        private String text;
        private String at;
        private String tone;
        /** 消息附带的替换参考图（用户消息用），刷新后据此恢复缩略图。 */
        private List<String> images;
        /** 助手消息的思考过程，刷新后据此恢复可折叠的「思考过程」块。 */
        private String thinking;
    }

    /** 覆盖保存整段对话。 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SaveConversationRequest {
        private List<ChatMessage> messages;
    }

    /** 重命名复刻任务。 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RenameRequest {
        private String projectName;
    }

    /** 单个段落的生成结果。 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GeneratedSegment {
        private String unitKey;
        private String videoUrl;
        private Integer durationSec;
        private String status;
        private String errorMessage;
    }

    /** 直接生成动作的结果（接口立即返回，后续由轮询跟踪）。 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GenerateResult {
        private Long replicaId;
        private String status;
        private String stage;
        private Integer progress;
        private String message;
    }

    /** 解析/生成过程 SSE 推送的进度快照。 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ProgressStream {
        private String status;
        private String stage;
        private Integer progress;
        private String message;
        /** 解析中模型正在输出的剧本片段（当前正在写的镜头，已截断）。 */
        private String preview;
        /** 解析中已识别出的镜头数。 */
        private Integer draftShots;
    }

    /** 对话式改编的 SSE 事件：思考/正文增量 + 工作进度 + 草稿 + 结束后的详情。 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ChatStreamEvent {
        /** thinking | reply | draft | progress | done | error */
        private String type;
        /** thinking：思考内容尾巴；reply：当前累积的回复正文（前端整段替换）。 */
        private String delta;
        /** error / progress 的文案。 */
        private String message;
        /** progress：当前进度百分比（0-100）。 */
        private Integer progress;
        /** draft：本次生成的新剧本草稿。 */
        private Blueprint draft;
        /** draft：草稿相对原片的变更摘要。 */
        private String summary;
        /** done 时携带的最新任务详情（服务端权威对话记录）。 */
        private JobDetail detail;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BlueprintVersion {
        private Long id;
        private Integer version;
        private String stage;
        private String summary;
        private BigDecimal totalDurationSec;
        private Integer nodeCount;
        private LocalDateTime createTime;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ElementView {
        private Long id;
        private Long replicaId;
        private Long blueprintId;
        private String elementKey;
        private String type;
        private String name;
        private String description;
        private String visualSpecJson;
        private String importance;
        private Boolean replaceRecommended;
        private List<Integer> occurrences;
        private String status;
        private Long assetId;
        private Long assetItemId;
        private String assetName;
        private String assetCoverUrl;
        private String assetItemImageUrl;
        private String bindingSource;
        private String bindingNote;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Blueprint {
        private Integer schemaVersion;
        private Meta meta;
        private List<Beat> beats;
        private List<Node> nodes;
        private GenerationPlan generationPlan;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Meta {
        private String title;
        private String summary;
        private String structurePattern;
        private String category;
        private String sourceVideoUrl;
        private BigDecimal totalDurationSec;
        private String adaptationNotes;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Beat {
        private String id;
        private String name;
        private String role;
        private String summary;
        private List<Integer> shotIndexes;
        private List<String> nodeKeys;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Node {
        private String nodeKey;
        private String parentKey;
        private String type;
        private Integer order;
        private BigDecimal startSec;
        private BigDecimal endSec;
        private String role;
        private String summary;
        private ShotLanguage shotLanguage;
        private List<Dialogue> dialogue;
        private List<String> elementRefs;
        private Generation generation;
        /** 该镜在原片起始帧的缩略图地址（解析后抽帧生成，供前端直观挑选）。 */
        private String frameUrl;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ShotLanguage {
        private String shotType;
        private String cameraAngle;
        private String cameraMovement;
        private String transition;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Dialogue {
        private String speaker;
        private String text;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Generation {
        private String videoPrompt;
        private String negativePrompt;
        private String sound;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GenerationPlan {
        private String mode;
        private Long modelId;
        private String modelName;
        private Integer maxDurationSec;
        private String resolution;
        private Boolean generateAudio;
        private List<GenerationUnit> units;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GenerationUnit {
        private String unitKey;
        private List<String> nodeKeys;
        private BigDecimal startSec;
        private BigDecimal endSec;
        private Integer durationSec;
        private String strategy;
        private String resolution;
        private Boolean generateAudio;
        private List<String> elementRefs;
        private String summary;
        private String videoPrompt;
        private String negativePrompt;
        private String sound;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CreateJobRequest {
        private Long modelId;
        private String sourceVideoUrl;
        private String sourceVideoName;
        private Long sourceVideoSize;
        private String projectName;
        private String category;
        private String platform;
        private String extraRequirement;
        private Long groupId;
        private String projectType;
        private String aspectRatio;
        private String artStyle;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BindElementRequest {
        private String status;
        private Long assetId;
        private Long assetItemId;
        private String name;
        private String description;
        private String bindingNote;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AdaptRequest {
        private Long modelId;
        private String instruction;
        /** 用户在对话框上传的替换参考图地址，模型会据此理解替换目标。 */
        private List<String> imageUrls;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class MaterializeResult {
        private Long projectId;
        private Long storyboardId;
        private Long storyboardEpisodeId;
        private Long storyboardSceneId;
        private Integer itemCount;
        private String message;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BlueprintDraft {
        private Meta meta;
        private List<Beat> beats;
        private List<ElementDraft> elements;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ElementDraft {
        private String elementKey;
        private String type;
        private String name;
        private String description;
        private String importance;
        private Boolean replaceRecommended;
        private List<Integer> shotIndexes;
    }

    /**
     * 模型语义改写后的文字字段（按 nodeKey/unitKey/beat.id 回填，不携带结构字段）。
     * 结构由调用方保持与原始蓝图一致，模型只负责文字。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TextRewrite {
        private Meta meta;
        private List<Beat> beats;
        private List<Node> nodes;
        private GenerationPlan generationPlan;
        /** 给用户的对话式回复（豆包式：确认改了什么 + 追问下一步）。 */
        private String reply;
    }
}
