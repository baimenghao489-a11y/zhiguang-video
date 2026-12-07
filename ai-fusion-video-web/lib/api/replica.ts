import { API_BASE_URL, http } from "./client";
import { authenticatedFetch } from "./ai-assistant";
import { readApiResponseError } from "./api-error";

// ========== 类型定义 ==========

export interface ReplicaJobSummary {
  id: number;
  userId: number;
  groupId: number | null;
  projectId: number | null;
  modelId: number | null;
  sourceVideoUrl: string;
  sourceVideoName: string | null;
  sourceVideoSize: number | null;
  sourceVideoDuration: number | null;
  sourceVideoCoverUrl: string | null;
  projectName: string | null;
  category: string | null;
  platform: string | null;
  extraRequirement: string | null;
  projectType: string | null;
  aspectRatio: string | null;
  artStyle: string | null;
  status: ReplicaStatus;
  stage: string | null;
  progress: number | null;
  errorMessage: string | null;
  currentBlueprintId: number | null;
  resultVideoUrl: string | null;
  resultCoverUrl: string | null;
  generatedSegments: GeneratedSegment[] | null;
  createTime: string;
  updateTime: string;
}

export interface GeneratedSegment {
  unitKey: string;
  videoUrl: string | null;
  durationSec: number | null;
  status: "success" | "failed";
  errorMessage: string | null;
}

export type ReplicaStatus =
  | "draft"
  | "parsing"
  | "parsed"
  | "adapting"
  | "draft_ready"
  | "ready"
  | "generating"
  | "generated"
  | "materializing"
  | "materialized"
  | "failed";

export interface ReplicaBlueprintVersion {
  id: number;
  version: number;
  stage: "original" | "adapted" | "draft";
  summary: string | null;
  totalDurationSec: number | null;
  nodeCount: number | null;
  createTime: string;
}

export interface ReplicaElement {
  id: number;
  replicaId: number;
  blueprintId: number | null;
  elementKey: string;
  type: "character" | "scene" | "prop";
  name: string;
  description: string | null;
  visualSpecJson: string | null;
  importance: string | null;
  replaceRecommended: boolean | null;
  occurrences: number[];
  status: string | null;
  assetId: number | null;
  assetItemId: number | null;
  assetName: string | null;
  assetCoverUrl: string | null;
  assetItemImageUrl: string | null;
  bindingSource: string | null;
  bindingNote: string | null;
}

export interface ReplicaShotLanguage {
  shotType: string | null;
  cameraAngle: string | null;
  cameraMovement: string | null;
  transition: string | null;
}

export interface ReplicaDialogue {
  speaker: string | null;
  text: string;
}

export interface ReplicaNode {
  nodeKey: string;
  parentKey: string | null;
  type: string;
  order: number;
  startSec: number;
  endSec: number;
  role: string | null;
  summary: string | null;
  shotLanguage: ReplicaShotLanguage | null;
  dialogue: ReplicaDialogue[] | null;
  elementRefs: string[];
  generation: {
    videoPrompt: string | null;
    negativePrompt: string | null;
    sound: string | null;
  } | null;
  frameUrl?: string | null;
}

export interface ReplicaBeat {
  id: string;
  name: string;
  role: string | null;
  summary: string | null;
  shotIndexes: number[];
  nodeKeys: string[];
}

export interface ReplicaGenerationUnit {
  unitKey: string;
  nodeKeys: string[];
  startSec: number;
  endSec: number;
  durationSec: number;
  strategy: "whole_film" | "segment" | "shot";
  resolution: string;
  generateAudio: boolean;
  elementRefs: string[];
  summary: string | null;
  videoPrompt: string | null;
  negativePrompt: string | null;
  sound: string | null;
}

export interface ReplicaBlueprint {
  schemaVersion: number;
  meta: {
    title: string | null;
    summary: string | null;
    structurePattern: string | null;
    category: string | null;
    sourceVideoUrl: string | null;
    totalDurationSec: number | null;
    adaptationNotes: string | null;
  } | null;
  beats: ReplicaBeat[];
  nodes: ReplicaNode[];
  generationPlan: {
    mode: "whole_film" | "segmented" | "per_shot";
    modelId: number | null;
    modelName: string | null;
    maxDurationSec: number;
    resolution: string;
    generateAudio: boolean;
    units: ReplicaGenerationUnit[];
  } | null;
}

export interface ReplicaJobDetail {
  job: ReplicaJobSummary;
  videoUrl: string;
  originalBlueprint: ReplicaBlueprint | null;
  adaptedBlueprint: ReplicaBlueprint | null;
  /** 待确认的新剧本草稿（采纳后才覆盖正式剧本）。 */
  draftBlueprint: ReplicaBlueprint | null;
  /** 草稿相对原片的变更摘要。 */
  draftSummary: string | null;
  elements: ReplicaElement[];
  versions: ReplicaBlueprintVersion[];
  conversation: ReplicaChatMessage[] | null;
}

export interface ReplicaChatMessage {
  role: "user" | "assistant" | "system";
  text: string;
  at: string;
  tone?: "info" | "warn" | "error";
  images?: string[] | null;
  thinking?: string | null;
}

/** 对话式改编 SSE 事件：thinking / reply / draft / progress / done / error。 */
export interface ReplicaChatStreamEvent {
  type: "thinking" | "reply" | "draft" | "progress" | "done" | "error";
  delta?: string | null;
  message?: string | null;
  /** progress：当前进度百分比（0-100）。 */
  progress?: number | null;
  /** draft：本次生成的新剧本草稿。 */
  draft?: ReplicaBlueprint | null;
  /** draft：草稿相对原片的变更摘要。 */
  summary?: string | null;
  detail?: ReplicaJobDetail | null;
}

export interface ReplicaChatStreamCallbacks {
  onEvent: (event: ReplicaChatStreamEvent) => void;
  onError?: (error: Error) => void;
  onComplete?: () => void;
}

export interface ReplicaCreateRequest {
  modelId: number;
  sourceVideoUrl: string;
  sourceVideoName?: string;
  sourceVideoSize?: number;
  projectName?: string;
  category?: string;
  platform?: string;
  extraRequirement?: string;
  groupId?: number | null;
  projectType?: string;
  aspectRatio?: string;
  artStyle?: string | null;
}

export interface ReplicaBindRequest {
  status?: string;
  assetId?: number | null;
  assetItemId?: number | null;
  name?: string;
  description?: string;
  bindingNote?: string;
}

export interface ReplicaGenerateResult {
  replicaId: number;
  status: string;
  stage: string;
  progress: number;
  message: string;
}

/** 旧版工作台：物化为项目分镜的结果，保留兼容。 */
export interface ReplicaMaterializeResult {
  projectId: number;
  storyboardId: number;
  storyboardEpisodeId: number;
  storyboardSceneId: number;
  itemCount: number;
  message: string;
}

// ========== SSE 流式解析 ==========

function parseChatSseEventBlock(
  eventBlock: string,
  onEvent: (event: ReplicaChatStreamEvent) => void,
) {
  const dataLines: string[] = [];
  for (const rawLine of eventBlock.split("\n")) {
    const line = rawLine.trimEnd();
    if (!line || line.startsWith(":")) continue;
    if (line.startsWith("data:")) dataLines.push(line.slice(5).trimStart());
  }
  const jsonStr = dataLines.join("\n").trim();
  if (!jsonStr) return;
  try {
    onEvent(JSON.parse(jsonStr) as ReplicaChatStreamEvent);
  } catch {
    // 忽略解析失败的片段，等下一个事件块
  }
}

function consumeChatSseBuffer(
  buffer: string,
  onEvent: (event: ReplicaChatStreamEvent) => void,
) {
  const normalized = buffer.replace(/\r\n/g, "\n");
  const blocks = normalized.split("\n\n");
  const remaining = blocks.pop() || "";
  for (const block of blocks) {
    parseChatSseEventBlock(block, onEvent);
  }
  return remaining;
}

// ========== API ==========

export const replicaApi = {
  create: (data: ReplicaCreateRequest) =>
    http.post<never, ReplicaJobSummary>("/api/replica/jobs", data),

  list: () => http.get<never, ReplicaJobSummary[]>("/api/replica/jobs"),

  get: (id: number) =>
    http.get<never, ReplicaJobDetail>(`/api/replica/jobs/${id}`),

  parse: (id: number) =>
    http.post<never, ReplicaJobSummary>(`/api/replica/jobs/${id}/parse`),

  bindElement: (id: number, elementId: number, data: ReplicaBindRequest) =>
    http.put<never, ReplicaElement>(
      `/api/replica/jobs/${id}/elements/${elementId}`,
      data,
    ),

  adapt: (
    id: number,
    data?: { modelId?: number; instruction?: string; imageUrls?: string[] },
  ) => http.post<never, ReplicaJobDetail>(`/api/replica/jobs/${id}/adapt`, data ?? {}),

  /** 对话式改编 SSE 流：返回 AbortController，可随时中断。 */
  chatStream: (
    id: number,
    data: { instruction?: string; imageUrls?: string[] },
    callbacks: ReplicaChatStreamCallbacks,
  ): AbortController => {
    const controller = new AbortController();
    (async () => {
      try {
        const response = await authenticatedFetch(
          `${API_BASE_URL}/api/replica/jobs/${id}/chat/stream`,
          {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify(data),
            signal: controller.signal,
          },
        );
        if (!response.ok) {
          throw new Error(await readApiResponseError(response));
        }
        const reader = response.body?.getReader();
        if (!reader) throw new Error("无法获取响应流");

        const decoder = new TextDecoder();
        let buffer = "";
        while (true) {
          const { done, value } = await reader.read();
          if (done) break;
          buffer += decoder.decode(value, { stream: true });
          buffer = consumeChatSseBuffer(buffer, callbacks.onEvent);
        }
        if (buffer.trim()) parseChatSseEventBlock(buffer, callbacks.onEvent);
        callbacks.onComplete?.();
      } catch (err) {
        if (err instanceof DOMException && err.name === "AbortError") return;
        callbacks.onError?.(err instanceof Error ? err : new Error(String(err)));
      }
    })();
    return controller;
  },

  generate: (id: number) =>
    http.post<never, ReplicaGenerateResult>(`/api/replica/jobs/${id}/generate`),

  /** 采纳新剧本草稿，应用为正式剧本。 */
  applyDraft: (id: number) =>
    http.post<never, ReplicaJobDetail>(`/api/replica/jobs/${id}/draft/apply`),

  /** 放弃新剧本草稿。 */
  discardDraft: (id: number) =>
    http.post<never, ReplicaJobDetail>(`/api/replica/jobs/${id}/draft/discard`),

  saveConversation: (id: number, messages: ReplicaChatMessage[]) =>
    http.put<never, ReplicaChatMessage[]>(
      `/api/replica/jobs/${id}/conversation`,
      { messages },
    ),

  rename: (id: number, projectName: string) =>
    http.put<never, ReplicaJobSummary>(`/api/replica/jobs/${id}/rename`, { projectName }),

  /** 移动复刻任务到分组；groupId 为 null 表示移出到未分组。 */
  moveToGroup: (id: number, groupId: number | null) =>
    http.put<never, ReplicaJobSummary>(`/api/replica/jobs/${id}/group`, null, {
      params: { groupId: groupId ?? undefined },
    }),

  remove: (id: number) =>
    http.delete<never, void>(`/api/replica/jobs/${id}`),

  /** 旧版工作台保留：物化为项目分镜。 */
  materialize: (id: number) =>
    http.post<never, ReplicaMaterializeResult>(
      `/api/replica/jobs/${id}/materialize`,
    ),
};