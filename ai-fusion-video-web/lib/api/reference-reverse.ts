import { http } from "./client";

// ========== 类型定义 ==========

/** 反推得到的单个镜头卡 */
export interface ReverseShot {
  index: number | null;
  startSec: number | null;
  endSec: number | null;
  shotType: string | null;
  cameraAngle: string | null;
  cameraMovement: string | null;
  transition: string | null;
  content: string;
  subject: string | null;
  action: string | null;
  context: string | null;
  mood: string | null;
  dialogue: string | null;
  onScreenText: string | null;
  sellingPoint: string | null;
  videoPrompt: string | null;
  negativePrompt: string | null;
  /** 声音描述：人声音色语气 + 环境音；有台词时必填 */
  sound: string | null;
  /** 焦距，如 35mm / 50mm；看不出透视关系时为空 */
  focalLength: string | null;
  /** 机位器材：三脚架 / 手持 / 滑轨 / 稳定器 / 摇臂 */
  cameraEquipment: string | null;
}

/** 反推结果 */
export interface ReverseResult {
  projectName: string | null;
  category: string | null;
  totalDurationSec: number | null;
  videoSummary: string | null;
  shots: ReverseShot[];
}

/** 反推请求 */
export interface ReverseRequest {
  modelId: number;
  videoUrl: string;
  /** 项目名；任务成功后按此名建项目，留空则由模型命名 */
  projectName?: string;
  category?: string;
  platform?: string;
  extraRequirement?: string;
  expectedShotCount?: number;
  /** 反推成功后新建项目落入的分组；不传或 null 表示未分组 */
  groupId?: number | null;
  /** 新建项目的类型，如 宣传片 / 短剧；不传由后端取默认值 */
  projectType?: string;
  /** 新建项目的画面比例，如 9:16；不传由后端取默认值 */
  aspectRatio?: string;
  /** 新建项目的画风预设 key；不传表示不设置画风 */
  artStyle?: string | null;
}

/** 提示词改写请求 */
export interface RefineRequest {
  modelId: number;
  instruction: string;
  shots: ReverseShot[];
}

/** 提示词改写结果 */
export interface RefineResult {
  shots: ReverseShot[];
  notes: string | null;
}

/** 写入请求 */
export interface ApplyRequest {
  projectId?: number;
  projectName: string;
  category?: string;
  sourceVideoUrl?: string;
  sceneHeading?: string;
  /** 归入的项目分组；不传或 null 表示未分组 */
  groupId?: number | null;
  /** 整片梗概，写入剧本故事梗概 */
  videoSummary?: string | null;
  /** 新建项目的类型；已有 projectId 时忽略 */
  projectType?: string;
  /** 新建项目的画面比例；已有 projectId 时忽略 */
  aspectRatio?: string;
  /** 新建项目的画风 key；已有 projectId 时忽略 */
  artStyle?: string | null;
  shots: ReverseShot[];
}

/** 写入结果 */
export interface ApplyResult {
  projectId: number;
  storyboardId: number;
  storyboardEpisodeId: number;
  storyboardSceneId: number;
  itemCount: number;
  report?: CheckReport | null;
}

// ========== 完整性检查 ==========

/** 问题严重级别 */
export type CheckSeverity = "error" | "warn" | "info";

/** 单条检查问题 */
export interface CheckIssue {
  field: string;
  label: string;
  severity: CheckSeverity;
  message: string;
  suggestion: string;
}

/** 单个镜头的检查结果 */
export interface ShotCheck {
  itemId: number | null;
  shotNumber: string;
  summary: string;
  issues: CheckIssue[];
}

/** 完整性检查报告 */
export interface CheckReport {
  storyboardId: number | null;
  totalShots: number;
  passShots: number;
  errorCount: number;
  warnCount: number;
  infoCount: number;
  readyForGeneration: boolean;
  shots: ShotCheck[];
  globalIssues: CheckIssue[];
}

/** 自动补全结果 */
export interface AutofixResult {
  shots: ReverseShot[];
  report: CheckReport;
  notes: string | null;
}

// ========== 检查任务 ==========

/** 任务类型：检查 / 补全 / 参考视频反推 */
export type StoryboardTaskKind = "check" | "autofix" | "reverse";

/** 任务状态机：pending → running → succeeded | failed */
export type StoryboardTaskStatus =
  | "pending"
  | "running"
  | "succeeded"
  | "failed";

/** 任务状态快照，轮询时每次返回最新值 */
export interface StoryboardTaskState {
  taskId: string;
  kind: StoryboardTaskKind;
  storyboardId: number | null;
  status: StoryboardTaskStatus;
  /** 当前阶段的中文说明，如「规则检查」「调用模型补全」 */
  stage: string | null;
  /** 粗粒度进度 0-100，用于给用户时间预期，不代表精确完成比例 */
  progress: number;
  /** 模型最近输出的片段（截断）；仅反推任务运行中有值 */
  preview: string | null;
  /** 已从模型输出里识别出的镜头数；仅反推任务有值 */
  draftShotCount: number | null;
  report: CheckReport | null;
  autofix: AutofixResult | null;
  /** 反推结果；reverse 任务成功后一定有值 */
  reverse: ReverseResult | null;
  /** 反推结果的落库结果（项目/场次/镜头数/检查报告）；reverse 任务成功后一定有值 */
  apply: ApplyResult | null;
  error: string | null;
  createdAt: number;
  updatedAt: number;
}

/** 提交任务后的返回值 */
export interface StoryboardTaskSubmit {
  taskId: string;
}

/** 检查任务请求：storyboardId 与 shots 二选一 */
export interface CheckTaskRequest {
  storyboardId?: number;
  shots?: ReverseShot[];
}

/** 补全任务请求：storyboardId 与 shots 二选一 */
export interface AutofixTaskRequest {
  modelId?: number;
  storyboardId?: number;
  shots?: ReverseShot[];
}

// ========== API ==========

export const reverseVideoApi = {
  /** 反推参考视频，生成镜头卡（耗时较长，不设请求超时） */
  reverse: (data: ReverseRequest) =>
    http.post<never, ReverseResult>("/api/ai/reverse/storyboard", data, {
      timeout: 0,
    }),

  /** 按自然语言要求改写镜头提示词 */
  refine: (data: RefineRequest) =>
    http.post<never, RefineResult>("/api/ai/reverse/refine", data, {
      timeout: 0,
    }),

  /** 把镜头卡写入项目与分镜 */
  apply: (data: ApplyRequest) =>
    http.post<never, ApplyResult>("/api/ai/reverse/apply", data),

  /** 提交完整性检查任务；storyboardId 检查已落库分镜，shots 检查编辑中的镜头卡 */
  submitCheckTask: (data: CheckTaskRequest) =>
    http.post<never, StoryboardTaskSubmit>("/api/ai/reverse/check/tasks", data),

  /** 提交自动补全任务（会调用模型，可能数分钟） */
  submitAutofixTask: (data: AutofixTaskRequest) =>
    http.post<never, StoryboardTaskSubmit>("/api/ai/reverse/autofix/tasks", data),

  /** 提交参考视频反推任务（会调用多模态模型，可能数分钟），返回 taskId 供轮询进度 */
  submitReverseTask: (data: ReverseRequest) =>
    http.post<never, StoryboardTaskSubmit>("/api/ai/reverse/storyboard/tasks", data),

  /** 查询任务状态；任务保留 30 分钟，过期返回 404 */
  getTask: (taskId: string) =>
    http.get<never, StoryboardTaskState>(`/api/ai/reverse/tasks/${taskId}`),
};
