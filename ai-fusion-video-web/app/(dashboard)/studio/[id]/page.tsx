"use client";

import { useEffect, useRef, useState } from "react";
import { useParams, useRouter } from "next/navigation";
import {
  AlertCircle,
  ArrowLeft,
  Bot,
  CheckCircle2,
  ChevronDown,
  Clapperboard,
  Clock,
  Download,
  FolderOpen,
  ImagePlus,
  Loader2,
  Play,
  Send,
  Sparkles,
  UserRound,
  Wand2,
  X,
} from "lucide-react";
import { toast } from "sonner";
import { cn } from "@/lib/utils";
import { Button } from "@/components/ui/button";
import { Textarea } from "@/components/ui/textarea";
import { SafeImage } from "@/components/ui/safe-image";
import { resolveMediaUrl } from "@/lib/api/client";
import { getApiBaseUrl } from "@/lib/runtime-config";
import { getApiErrorMessage } from "@/lib/api/api-error";
import { uploadFile } from "@/lib/api/storage";
import { useAuthStore } from "@/lib/store/auth-store";
import {
  useReplicaStudioStore,
  type StudioChatMessage,
} from "@/lib/store/replica-studio-store";
import {
  replicaApi,
  type ReplicaBlueprint,
  type ReplicaStatus,
} from "@/lib/api/replica";
import { ReplicaBlueprintPanel } from "@/components/dashboard/replica/replica-blueprint-panel";

const statusMeta: Record<
  ReplicaStatus,
  { label: string; className: string; icon: typeof CheckCircle2 }
> = {
  draft: { label: "待解析", className: "text-amber-500 bg-amber-500/10", icon: Clapperboard },
  parsing: { label: "解析中", className: "text-blue-500 bg-blue-500/10", icon: Loader2 },
  parsed: { label: "待确认要素", className: "text-violet-500 bg-violet-500/10", icon: Sparkles },
  adapting: { label: "生成新剧本", className: "text-blue-500 bg-blue-500/10", icon: Loader2 },
  draft_ready: { label: "新剧本待确认", className: "text-amber-500 bg-amber-500/10", icon: Wand2 },
  ready: { label: "可生成", className: "text-emerald-500 bg-emerald-500/10", icon: CheckCircle2 },
  generating: { label: "生成中", className: "text-blue-500 bg-blue-500/10", icon: Loader2 },
  generated: { label: "已生成", className: "text-emerald-500 bg-emerald-500/10", icon: CheckCircle2 },
  materializing: { label: "导入分镜", className: "text-blue-500 bg-blue-500/10", icon: Loader2 },
  materialized: { label: "已进入分镜", className: "text-emerald-500 bg-emerald-500/10", icon: CheckCircle2 },
  failed: { label: "失败", className: "text-destructive bg-destructive/10", icon: AlertCircle },
};

function formatSeconds(value: number | null | undefined) {
  if (value == null) return "--";
  if (value < 60) return `${value.toFixed(1)}s`;
  const m = Math.floor(value / 60);
  const s = Math.round(value % 60);
  return `${m}m${s.toString().padStart(2, "0")}s`;
}

function formatBytes(value: number | null | undefined) {
  if (value == null) return "";
  if (value < 1024) return `${value}B`;
  if (value < 1024 * 1024) return `${(value / 1024).toFixed(0)}KB`;
  return `${(value / 1024 / 1024).toFixed(1)}MB`;
}

function AssistantCard({ children }: { children: React.ReactNode }) {
  return (
    <div className="flex justify-start">
      <div className="flex max-w-[80%] items-end gap-2">
        <span className="grid size-7 shrink-0 place-items-center rounded-full bg-muted text-muted-foreground">
          <Bot className="size-3.5" />
        </span>
        <div className="min-w-0 flex-1">{children}</div>
      </div>
    </div>
  );
}

function DraftCard({
  summary,
  blueprint,
  busy,
  onApply,
  onDiscard,
}: {
  summary: string | null;
  blueprint: ReplicaBlueprint | null;
  busy: boolean;
  onApply: () => void;
  onDiscard: () => void;
}) {
  const [showShots, setShowShots] = useState(false);
  const nodes = blueprint?.nodes ?? [];
  return (
    <div className="rounded-2xl border border-amber-500/40 bg-amber-500/5 p-3">
      <div className="flex items-center gap-1.5 text-xs font-semibold text-amber-600 dark:text-amber-400">
        <Wand2 className="h-3.5 w-3.5" />
        新剧本草稿已生成
        {nodes.length > 0 && (
          <span className="ml-auto rounded-full bg-amber-500/10 px-2 py-0.5 text-[10px] font-normal tabular-nums">
            {nodes.length} 个镜头
          </span>
        )}
      </div>
      {summary && (
        <p className="mt-1.5 whitespace-pre-wrap text-xs leading-relaxed text-muted-foreground">
          {summary}
        </p>
      )}
      {nodes.length > 0 && (
        <>
          <button
            type="button"
            onClick={() => setShowShots((v) => !v)}
            className="mt-2 inline-flex items-center gap-1 text-[11px] font-medium text-amber-600/90 hover:text-amber-600 dark:text-amber-400/90 dark:hover:text-amber-400"
          >
            <ChevronDown className={cn("h-3.5 w-3.5 transition-transform", showShots && "rotate-180")} />
            {showShots ? "收起镜头" : "查看镜头明细"}
          </button>
          {showShots && (
            <div className="mt-2 max-h-64 space-y-1.5 overflow-y-auto rounded-lg bg-background/40 p-2">
              {nodes.map((node) => (
                <div key={node.nodeKey} className="flex items-start gap-2 text-xs">
                  <span className="mt-0.5 shrink-0 rounded bg-muted px-1.5 py-0.5 text-[10px] tabular-nums text-muted-foreground">
                    {node.order}
                  </span>
                  <div className="min-w-0 flex-1">
                    {node.role && (
                      <span className="mr-1.5 rounded-full bg-primary/10 px-1.5 py-0.5 text-[10px] text-primary">
                        {node.role}
                      </span>
                    )}
                    <span className="text-muted-foreground">{node.summary || "未填写画面描述"}</span>
                  </div>
                </div>
              ))}
            </div>
          )}
        </>
      )}
      <div className="mt-3 flex flex-wrap gap-2">
        <Button size="sm" onClick={onApply} disabled={busy}>
          <CheckCircle2 className="mr-1 h-3.5 w-3.5" />
          采纳并应用
        </Button>
        <Button size="sm" variant="ghost" onClick={onDiscard} disabled={busy}>
          <X className="mr-1 h-3.5 w-3.5" />
          放弃
        </Button>
      </div>
      <p className="mt-2 text-[11px] text-muted-foreground/70">
        采纳后即可生成视频；也可以继续告诉我怎么改。
      </p>
    </div>
  );
}

function ResultCard({
  videoUrl,
  coverUrl,
  projectId,
  onPreview,
  onMaterialize,
}: {
  videoUrl: string;
  coverUrl: string | null;
  projectId: number | null;
  onPreview: () => void;
  onMaterialize: () => void;
}) {
  return (
    <div className="rounded-2xl border border-emerald-500/30 bg-emerald-500/5 p-3">
      <div className="flex items-center gap-1.5 text-xs font-semibold text-emerald-600 dark:text-emerald-400">
        <CheckCircle2 className="h-3.5 w-3.5" />
        新视频已生成
      </div>
      <button
        type="button"
        onClick={onPreview}
        className="group relative mt-2 block w-full overflow-hidden rounded-xl border border-border/40 bg-black"
        aria-label="预览新视频"
      >
        {coverUrl ? (
          <SafeImage
            src={resolveMediaUrl(coverUrl) ?? undefined}
            alt="新视频封面"
            className="aspect-video w-full object-cover"
          />
        ) : (
          <div className="aspect-video" />
        )}
        <span className="absolute inset-0 grid place-items-center">
          <span className="grid size-12 place-items-center rounded-full bg-black/50 text-white transition-transform group-hover:scale-110">
            <Play className="ml-0.5 h-5 w-5 fill-current" />
          </span>
        </span>
      </button>
      <div className="mt-2 flex flex-wrap items-center gap-2">
        <Button size="sm" onClick={onPreview}>
          <Play className="mr-1 h-3.5 w-3.5" />
          预览
        </Button>
        <a
          href={resolveMediaUrl(videoUrl) ?? "#"}
          download
          className="inline-flex items-center gap-1.5 rounded-lg border border-border bg-background px-2.5 py-1.5 text-[11px] font-medium hover:bg-foreground/5"
        >
          <Download className="h-3.5 w-3.5" />
          下载
        </a>
        {!projectId && (
          <Button size="sm" variant="ghost" onClick={onMaterialize}>
            <FolderOpen className="mr-1 h-3.5 w-3.5" />
            导入分镜
          </Button>
        )}
      </div>
    </div>
  );
}

function TypingDots() {
  return (
    <span className="inline-flex items-center gap-0.5" aria-label="思考中">
      <span className="size-1 animate-bounce rounded-full bg-current [animation-delay:-0.3s]" />
      <span className="size-1 animate-bounce rounded-full bg-current [animation-delay:-0.15s]" />
      <span className="size-1 animate-bounce rounded-full bg-current" />
    </span>
  );
}

function MessageRow({ message }: { message: StudioChatMessage }) {
  const [thinkingOpen, setThinkingOpen] = useState(false);
  if (message.role === "system") {
    const toneClass =
      message.tone === "error"
        ? "text-destructive"
        : message.tone === "warn"
          ? "text-amber-600 dark:text-amber-400"
          : "text-muted-foreground";
    return (
      <div className="flex justify-center">
        <span className={cn("max-w-[80%] rounded-full bg-muted/40 px-3 py-1 text-center text-[11px]", toneClass)}>
          {message.text}
        </span>
      </div>
    );
  }
  const isUser = message.role === "user";
  return (
    <div className={cn("flex", isUser ? "justify-end" : "justify-start")}>
      <div className={cn("flex max-w-[80%] items-end gap-2", isUser && "flex-row-reverse")}>
        <span
          className={cn(
            "grid size-7 shrink-0 place-items-center rounded-full",
            isUser ? "bg-primary text-primary-foreground" : "bg-muted text-muted-foreground",
          )}
        >
          {isUser ? <UserRound className="size-3.5" /> : <Bot className="size-3.5" />}
        </span>
        <div
          className={cn(
            "rounded-2xl px-3.5 py-2.5 text-sm leading-relaxed",
            isUser
              ? "rounded-br-sm bg-primary text-primary-foreground"
              : "rounded-bl-sm border border-border/50 bg-card",
          )}
        >
          {message.images && message.images.length > 0 && (
            <div className="mb-2 flex flex-wrap gap-1.5">
              {message.images.map((image, i) => (
                <SafeImage
                  key={i}
                  src={resolveMediaUrl(image) ?? undefined}
                  alt={`参考图 ${i + 1}`}
                  className="h-16 w-16 rounded-lg object-cover"
                />
              ))}
            </div>
          )}
          {!isUser && (message.thinking || message.streaming) && (
            <div className="mb-2 rounded-lg bg-muted/40 px-2.5 py-1.5 text-[11px] leading-relaxed text-muted-foreground">
              <button
                type="button"
                onClick={() => setThinkingOpen((v) => !v)}
                className="flex w-full items-center gap-1 font-medium text-muted-foreground/80 transition-colors hover:text-foreground"
              >
                <ChevronDown
                  className={cn(
                    "h-3 w-3 shrink-0 transition-transform",
                    (message.streaming || thinkingOpen) && "rotate-180",
                  )}
                />
                <span>{message.streaming ? "思考中…" : "思考过程"}</span>
              </button>
              {(message.streaming || thinkingOpen) && (
                <div className="mt-1 max-h-40 overflow-y-auto whitespace-pre-wrap break-words">
                  {message.thinking || "正在理解你的需求…"}
                </div>
              )}
            </div>
          )}
          {!isUser && message.working && !message.text && (
            <div className="mb-2 rounded-lg bg-primary/5 px-2.5 py-1.5 text-[11px] leading-relaxed text-primary">
              <span className="flex items-center gap-1.5">
                <Loader2 className="h-3 w-3 shrink-0 animate-spin" />
                <span className="whitespace-pre-wrap break-words">{message.working}</span>
                {typeof message.progress === "number" && (
                  <span className="ml-auto shrink-0 tabular-nums text-muted-foreground">
                    {message.progress}%
                  </span>
                )}
              </span>
              {typeof message.progress === "number" && (
                <div className="mt-1 h-1 overflow-hidden rounded-full bg-muted">
                  <div
                    className="h-full rounded-full bg-primary transition-all duration-500"
                    style={{ width: `${Math.max(0, Math.min(100, message.progress))}%` }}
                  />
                </div>
              )}
            </div>
          )}
          {message.text ? (
            <p className="whitespace-pre-wrap">
              {message.text}
              {!isUser && message.streaming && (
                <span className="ml-0.5 inline-block h-3.5 w-1.5 animate-pulse rounded-sm bg-current align-text-bottom" />
              )}
            </p>
          ) : message.streaming ? (
            <span className="inline-flex items-center gap-1.5 text-muted-foreground">
              <TypingDots />
              <span className="text-xs">思考中</span>
            </span>
          ) : null}
          <span className={cn("mt-1 block text-[10px]", isUser ? "text-primary-foreground/60" : "text-muted-foreground/70")}>
            {message.at}
          </span>
        </div>
      </div>
    </div>
  );
}

function isProcessing(status?: string) {
  return (
    status === "parsing" ||
    status === "adapting" ||
    status === "generating" ||
    status === "materializing"
  );
}

function ProgressBar({ stage, progress }: { stage?: string | null; progress?: number | null }) {
  const percent = Math.max(0, Math.min(100, progress ?? 0));
  return (
    <div className="rounded-xl border border-border bg-card p-3">
      <div className="mb-2 flex items-center justify-between gap-2 text-xs">
        <span className="flex items-center gap-1.5 font-medium">
          <Loader2 className="h-3.5 w-3.5 animate-spin text-primary" />
          {stage || "处理中"}
        </span>
        <span className="text-muted-foreground">{percent}%</span>
      </div>
      <div className="h-2 overflow-hidden rounded-full bg-muted">
        <div
          className="h-full rounded-full bg-primary transition-all duration-500"
          style={{ width: `${percent}%` }}
        />
      </div>
    </div>
  );
}

/** 解析中实时回显模型正在写出的剧本片段，让等待阶段能看到剧本逐镜头成形。 */
function ScriptStreamCard({ preview, draftShots }: { preview: string; draftShots: number | null }) {
  return (
    <div className="rounded-xl border border-blue-500/20 bg-blue-500/5 p-3">
      <div className="mb-2 flex items-center justify-between gap-2 text-xs">
        <span className="flex items-center gap-1.5 font-medium text-blue-600 dark:text-blue-400">
          <Sparkles className="h-3.5 w-3.5" />
          剧本生成中
        </span>
        {draftShots != null && (
          <span className="shrink-0 rounded-full bg-blue-500/10 px-2 py-0.5 text-[10px] tabular-nums text-blue-600 dark:text-blue-400">
            已识别 {draftShots} 个镜头
          </span>
        )}
      </div>
      <p className="max-h-40 overflow-y-auto whitespace-pre-wrap break-words font-mono text-[11px] leading-relaxed text-muted-foreground">
        {preview}
        <span className="ml-0.5 inline-block h-3 w-1.5 animate-pulse rounded-sm bg-blue-500/70 align-text-bottom" />
      </p>
    </div>
  );
}

interface ProgressSnapshot {
  status?: string;
  stage?: string;
  progress?: number;
  message?: string;
  preview?: string | null;
  draftShots?: number | null;
}

function useReplicaProgress(id: number, enabled: boolean): ProgressSnapshot {
  const [snapshot, setSnapshot] = useState<ProgressSnapshot>({});
  useEffect(() => {
    if (!enabled || Number.isNaN(id)) {
      setSnapshot({});
      return;
    }
    const token = useAuthStore.getState().token;
    if (!token) return;
    const base = getApiBaseUrl();
    const url = `${base}/api/replica/jobs/${id}/stream?access_token=${encodeURIComponent(token)}`;
    const source = new EventSource(url);
    source.onmessage = (event) => {
      try {
        const data = JSON.parse(event.data);
        setSnapshot({
          status: data.status,
          stage: data.stage,
          progress: data.progress,
          message: data.message,
          preview: data.preview,
          draftShots: data.draftShots,
        });
      } catch {
        // 忽略无法解析的心跳/注释帧
      }
    };
    return () => source.close();
  }, [id, enabled]);
  return snapshot;
}

interface Attachment {
  id: string;
  name: string;
  url: string;
  uploading: boolean;
}

let attachmentSeq = 0;
const nextAttachmentId = () => `att-${Date.now()}-${++attachmentSeq}`;

export default function StudioDetailPage() {
  const params = useParams<{ id: string }>();
  const router = useRouter();
  const id = Number(params.id);

  const detail = useReplicaStudioStore((s) => s.detail);
  const loading = useReplicaStudioStore((s) => s.loading);
  const busy = useReplicaStudioStore((s) => s.busy);
  const messages = useReplicaStudioStore((s) => s.messages);
  const error = useReplicaStudioStore((s) => s.error);
  const load = useReplicaStudioStore((s) => s.load);
  const reset = useReplicaStudioStore((s) => s.reset);
  const parse = useReplicaStudioStore((s) => s.parse);
  const send = useReplicaStudioStore((s) => s.send);
  const generate = useReplicaStudioStore((s) => s.generate);
  const applyDraft = useReplicaStudioStore((s) => s.applyDraft);
  const discardDraft = useReplicaStudioStore((s) => s.discardDraft);

  const [draft, setDraft] = useState("");
  const [attachments, setAttachments] = useState<Attachment[]>([]);
  const [previewing, setPreviewing] = useState(false);
  const fileInputRef = useRef<HTMLInputElement>(null);
  const chatScrollRef = useRef<HTMLDivElement>(null);
  const uploading = attachments.some((a) => a.uploading);

  const job = detail?.job;
  const jobStatus = job?.status;
  const processing = isProcessing(jobStatus);
  const live = useReplicaProgress(id, processing);

  useEffect(() => {
    reset();
    if (!Number.isNaN(id)) void load(id);
  }, [id, load, reset]);

  // SSE 报告终态时立即拉一次详情，把解析/生成的蓝图、要素、成品刷新出来
  const liveStatus = live.status;
  const prevLiveStatus = useRef(liveStatus);
  useEffect(() => {
    if (liveStatus && liveStatus !== prevLiveStatus.current) {
      prevLiveStatus.current = liveStatus;
      if (!isProcessing(liveStatus)) void load(id);
    }
  }, [liveStatus, load, id]);

  // 新消息自动滚到底部
  useEffect(() => {
    const el = chatScrollRef.current;
    if (el) el.scrollTop = el.scrollHeight;
  }, [messages]);

  const canParse = !busy && (
    jobStatus === "draft" || jobStatus === "failed"
    || jobStatus === "parsed" || jobStatus === "ready"
  );
  const canAdapt = !busy && Boolean(detail?.originalBlueprint)
    && (jobStatus === "parsed" || jobStatus === "ready" || jobStatus === "failed"
      || jobStatus === "draft_ready");
  const hasBoundElements = (detail?.elements ?? []).some((el) => el.status === "bound");
  const pendingDraft = Boolean(detail?.draftBlueprint);
  const canGenerate = !busy && (
    (jobStatus === "ready" && Boolean(detail?.adaptedBlueprint))
    || ((jobStatus === "parsed" || jobStatus === "ready" || jobStatus === "failed" || jobStatus === "generated")
      && !hasBoundElements && Boolean(detail?.originalBlueprint))
  );

  const handlePickFiles = async (files: FileList | null) => {
    if (!files || !files.length) return;
    const list = Array.from(files).filter((f) => f.type.startsWith("image/"));
    if (!list.length) {
      toast.warning("仅支持上传图片");
      return;
    }
    const pending = list.map((file) => ({
      id: nextAttachmentId(),
      name: file.name,
      url: "",
      uploading: true,
    }));
    setAttachments((prev) => [...prev, ...pending]);
    for (let i = 0; i < list.length; i++) {
      const file = list[i];
      const att = pending[i];
      try {
        const url = await uploadFile(file, "replica/attachments");
        setAttachments((prev) =>
          prev.map((a) => (a.id === att.id ? { ...a, url, uploading: false } : a)),
        );
      } catch (err) {
        setAttachments((prev) => prev.filter((a) => a.id !== att.id));
        toast.error(getApiErrorMessage(err));
      }
    }
  };

  const removeAttachment = (id: string) =>
    setAttachments((prev) => prev.filter((a) => a.id !== id));

  const handleSend = async () => {
    if (busy) return;
    if (uploading) {
      toast.warning("图片上传中，请稍候");
      return;
    }
    const images = attachments.filter((a) => a.url).map((a) => a.url);
    if (!draft.trim() && !images.length) return;
    const text = draft.trim();
    setDraft("");
    setAttachments([]);
    await send(id, text, images.length ? images : undefined);
  };

  const handleGenerate = async () => {
    const result = await generate(id);
    if (result) {
      toast.success(result.message || "已开始生成视频");
    }
  };

  const handleApplyDraft = async () => {
    await applyDraft(id);
    toast.success("已采纳新剧本，可生成视频");
  };

  const handleDiscardDraft = async () => {
    await discardDraft(id);
    toast.success("已放弃本次新剧本草稿");
  };

  const handleMaterialize = async () => {
    try {
      const result = await replicaApi.materialize(id);
      toast.success(result.message || "已导入分镜");
      await load(id);
      if (result.projectId) {
        router.push(`/projects/${result.projectId}/storyboards`);
      }
    } catch (err) {
      toast.error(getApiErrorMessage(err));
    }
  };

  const status = job ? statusMeta[job.status] ?? statusMeta.draft : null;
  const StatusIcon = status?.icon ?? Clapperboard;
  const stageText = live.stage || job?.stage;
  const progressValue = live.progress ?? job?.progress;

  if (loading) {
    return (
      <div className="flex h-[calc(100vh-6rem)] items-center justify-center">
        <Loader2 className="mr-2 h-5 w-5 animate-spin text-muted-foreground" />
        <span className="text-sm text-muted-foreground">加载复刻任务…</span>
      </div>
    );
  }

  if (error || !detail || !job) {
    return (
      <div className="flex h-[calc(100vh-6rem)] flex-col items-center justify-center text-center">
        <AlertCircle className="mb-3 h-8 w-8 text-destructive" />
        <p className="text-sm text-muted-foreground">{error || "复刻任务不存在"}</p>
        <div className="mt-4 flex gap-2">
          <Button variant="outline" onClick={() => void load(id)}>
            <Loader2 className="mr-1 h-4 w-4" /> 重试
          </Button>
          <Button variant="ghost" onClick={() => router.push("/studio")}>
            <ArrowLeft className="mr-1 h-4 w-4" /> 返回
          </Button>
        </div>
      </div>
    );
  }

  return (
    <div className="flex h-[calc(100vh-6rem)] min-h-0 flex-col">
      <header className="flex shrink-0 items-center justify-between gap-3 border-b border-border px-4 py-3">
        <div className="flex min-w-0 items-center gap-2">
          <Button variant="ghost" size="icon" onClick={() => router.push("/studio")}>
            <ArrowLeft className="h-4 w-4" />
          </Button>
          <div className="min-w-0">
            <h1 className="truncate text-sm font-semibold">
              {job.projectName || job.sourceVideoName || `复刻任务 #${job.id}`}
            </h1>
            {status && (
              <div className={cn("mt-0.5 inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[10px]", status.className)}>
                <StatusIcon className="h-3 w-3" />
                {status.label}
              </div>
            )}
          </div>
        </div>
        <div className="flex shrink-0 items-center gap-2">
          {canParse && (
            <Button size="sm" variant="outline" onClick={() => void parse(id)}>
              <Clapperboard className="mr-1 h-3.5 w-3.5" />
              {detail.originalBlueprint ? "重新解析" : "开始解析"}
            </Button>
          )}
          {canGenerate && (
            <Button size="sm" onClick={() => void handleGenerate()}>
              <Sparkles className="mr-1 h-3.5 w-3.5" />
              {jobStatus === "generated" ? "重新生成" : "生成视频"}
            </Button>
          )}
        </div>
      </header>

      <div className="grid min-h-0 flex-1 grid-cols-1 lg:grid-cols-2">
        {/* 左侧：解析进度 + 参考视频 */}
        <div className="min-h-0 space-y-4 overflow-y-auto border-r border-border p-4">
          {processing && <ProgressBar stage={stageText} progress={progressValue} />}
          {processing && live.preview && (
            <ScriptStreamCard preview={live.preview} draftShots={live.draftShots ?? null} />
          )}
          {jobStatus === "generating" && (
            <p className="rounded-lg bg-primary/5 px-3 py-2 text-[11px] text-muted-foreground">
              生成中，完成后新视频会出现在右侧对话里，点击即可预览。
            </p>
          )}

          <div className="sticky top-0 z-10 overflow-hidden rounded-2xl border border-border/60 bg-card shadow-sm">
            <div className="flex items-center gap-2 border-b border-border/50 px-3 py-2">
              <Clapperboard className="h-3.5 w-3.5 shrink-0 text-primary" />
              <span className="min-w-0 flex-1 truncate text-xs font-medium">参考视频</span>
              {(job.category || job.platform) && (
                <span className="shrink-0 rounded-full bg-muted/60 px-2 py-0.5 text-[10px] text-muted-foreground">
                  {[job.category, job.platform].filter(Boolean).join(" · ")}
                </span>
              )}
            </div>
            <div className="relative aspect-video bg-black">
              <video
                key={detail.videoUrl}
                src={resolveMediaUrl(detail.videoUrl) ?? undefined}
                poster={
                  job.sourceVideoCoverUrl
                    ? resolveMediaUrl(job.sourceVideoCoverUrl) ?? undefined
                    : undefined
                }
                controls
                preload="metadata"
                className="h-full w-full"
              />
            </div>
            <div className="flex flex-wrap items-center gap-x-3 gap-y-1 border-t border-border/50 px-3 py-2 text-[11px] text-muted-foreground">
              <span className="truncate font-medium text-foreground/80">
                {job.sourceVideoName || `复刻任务 #${job.id}`}
              </span>
              <span className="flex shrink-0 items-center gap-1">
                <Clock className="h-3 w-3" />
                {formatSeconds(job.sourceVideoDuration)}
              </span>
              {job.sourceVideoSize != null && (
                <span className="shrink-0">{formatBytes(job.sourceVideoSize)}</span>
              )}
            </div>
          </div>

          {detail.originalBlueprint && (
            <ReplicaBlueprintPanel
              title="原片剧本"
              blueprint={detail.originalBlueprint}
              tone="original"
            />
          )}
          {detail.adaptedBlueprint && (
            <ReplicaBlueprintPanel
              title="新剧本"
              blueprint={detail.adaptedBlueprint}
              tone="adapted"
            />
          )}
          {detail.draftBlueprint && (
            <ReplicaBlueprintPanel
              title="新剧本草稿（待确认）"
              blueprint={detail.draftBlueprint}
              tone="draft"
            />
          )}
        </div>

        {/* 右侧：与模型对话 */}
        <div className="flex min-h-0 flex-col">
          <div className="flex shrink-0 items-center justify-between gap-2 border-b border-border px-4 py-2.5">
            <span className="flex items-center gap-1.5 text-xs font-medium">
              <Bot className="h-3.5 w-3.5 text-primary" />
              与模型讨论剧本
            </span>
            {canAdapt && !hasBoundElements && (
              <span className="text-[11px] text-muted-foreground">
                发送替换想法，或直接生成新剧本
              </span>
            )}
          </div>

          <div ref={chatScrollRef} className="min-h-0 flex-1 space-y-4 overflow-y-auto px-4 py-4">
            {job.errorMessage && (
              <MessageRow message={{ id: "err", role: "system", at: "", text: job.errorMessage, tone: "error" }} />
            )}
            {messages.map((message) => (
              <MessageRow key={message.id} message={message} />
            ))}
            {pendingDraft && (
              <AssistantCard>
                <DraftCard
                  summary={detail.draftSummary}
                  blueprint={detail.draftBlueprint}
                  busy={busy === "adapt"}
                  onApply={() => void handleApplyDraft()}
                  onDiscard={() => void handleDiscardDraft()}
                />
              </AssistantCard>
            )}
            {jobStatus === "generated" && job.resultVideoUrl && (
              <AssistantCard>
                <ResultCard
                  videoUrl={job.resultVideoUrl}
                  coverUrl={job.resultCoverUrl ?? null}
                  projectId={job.projectId ?? null}
                  onPreview={() => setPreviewing(true)}
                  onMaterialize={() => void handleMaterialize()}
                />
              </AssistantCard>
            )}
            {messages.length === 0 && !job.errorMessage && !pendingDraft && jobStatus !== "generated" && (
              <div className="flex h-full flex-col items-center justify-center text-center text-xs text-muted-foreground">
                <Bot className="mb-2 h-6 w-6 opacity-40" />
                {canAdapt
                  ? "解析完成，告诉 AI 你想怎么改，我来生成新剧本"
                  : "先在上方开始解析，解析后可在这里讨论修改"}
              </div>
            )}
          </div>

          <div className="shrink-0 border-t border-border bg-background p-3">
            <div className="rounded-2xl border border-border bg-card p-2">
              {attachments.length > 0 && (
                <div className="mb-2 flex gap-2 overflow-x-auto px-1">
                  {attachments.map((att) => (
                    <div
                      key={att.id}
                      className="group relative h-14 w-14 shrink-0 overflow-hidden rounded-lg border border-border/40 bg-muted/40"
                    >
                      {att.url ? (
                        <SafeImage
                          src={resolveMediaUrl(att.url) ?? undefined}
                          alt={att.name}
                          className="h-full w-full object-cover"
                        />
                      ) : (
                        <span className="grid h-full w-full place-items-center">
                          <Loader2 className="h-4 w-4 animate-spin text-muted-foreground" />
                        </span>
                      )}
                      {!att.uploading && (
                        <button
                          type="button"
                          onClick={() => removeAttachment(att.id)}
                          className="absolute right-0.5 top-0.5 grid size-4 place-items-center rounded-full bg-black/60 text-white opacity-0 transition-opacity group-hover:opacity-100"
                          aria-label="移除图片"
                        >
                          <X className="h-3 w-3" />
                        </button>
                      )}
                    </div>
                  ))}
                </div>
              )}

              <div className="flex items-end gap-2">
                <input
                  ref={fileInputRef}
                  type="file"
                  accept="image/*"
                  multiple
                  className="hidden"
                  onChange={(e) => {
                    void handlePickFiles(e.target.files);
                    e.target.value = "";
                  }}
                />
                <Button
                  type="button"
                  size="icon"
                  variant="ghost"
                  onClick={() => fileInputRef.current?.click()}
                  disabled={busy === "adapt"}
                  aria-label="上传替换参考图"
                  title="上传替换参考图"
                >
                  <ImagePlus className="h-4 w-4" />
                </Button>
                <Textarea
                  value={draft}
                  onChange={(e) => setDraft(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === "Enter" && !e.shiftKey) {
                      e.preventDefault();
                      void handleSend();
                    }
                  }}
                  placeholder={
                    canAdapt
                      ? "告诉 AI 你想怎么改，也可上传替换图，例如：把人物换成图里这只小猫"
                      : "讨论剧本细节…"
                  }
                  rows={1}
                  className="min-h-0 flex-1 border-0 bg-transparent px-2 py-2 text-sm focus-visible:ring-0"
                />
                <Button
                  size="icon"
                  onClick={() => void handleSend()}
                  disabled={
                    (!draft.trim() && !attachments.some((a) => a.url))
                    || busy === "adapt"
                  }
                >
                  {busy === "adapt" ? (
                    <Loader2 className="h-4 w-4 animate-spin" />
                  ) : (
                    <Send className="h-4 w-4" />
                  )}
                </Button>
              </div>
            </div>
          </div>
        </div>
      </div>
      {previewing && job?.resultVideoUrl && (
        <div
          className="fixed inset-0 z-50 grid place-items-center bg-black/80 p-4"
          onClick={() => setPreviewing(false)}
        >
          <div
            className="relative w-full max-w-4xl"
            onClick={(e) => e.stopPropagation()}
          >
            <video
              key={job.resultVideoUrl}
              src={resolveMediaUrl(job.resultVideoUrl) ?? undefined}
              controls
              autoPlay
              className="aspect-video w-full rounded-xl bg-black"
            />
            <button
              type="button"
              onClick={() => setPreviewing(false)}
              className="absolute -right-3 -top-3 grid size-8 place-items-center rounded-full bg-black text-white hover:bg-black/70"
              aria-label="关闭预览"
            >
              <X className="h-4 w-4" />
            </button>
          </div>
        </div>
      )}
    </div>
  );
}
