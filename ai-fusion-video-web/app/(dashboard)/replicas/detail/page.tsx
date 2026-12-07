"use client";

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useRouter, useSearchParams } from "next/navigation";
import {
  AlertCircle,
  ArrowLeft,
  Bot,
  ChevronDown,
  Clapperboard,
  Film,
  FolderOpen,
  Layers,
  Loader2,
  Package,
  Play,
  RefreshCw,
  UserRound,
  Wand2,
} from "lucide-react";
import { motion } from "framer-motion";
import { toast } from "sonner";
import { cn } from "@/lib/utils";
import { Button } from "@/components/ui/button";
import { useConfirm } from "@/components/ui/confirm-dialog";
import { MainContentFrame } from "@/components/dashboard/main-content-frame";
import { useAssistantStore } from "@/lib/store/assistant-store";
import { statusIsRunning } from "@/lib/store/assistant-runtime";
import { getApiErrorMessage } from "@/lib/api/api-error";
import { resolveMediaUrl } from "@/lib/api/client";
import {
  replicaApi,
  type ReplicaBlueprint,
  type ReplicaElement,
  type ReplicaJobDetail,
  type ReplicaNode,
} from "@/lib/api/replica";

const typeMeta: Record<string, { label: string; icon: typeof UserRound; color: string }> = {
  character: { label: "角色", icon: UserRound, color: "text-violet-500 bg-violet-500/10" },
  scene: { label: "场景", icon: Layers, color: "text-cyan-500 bg-cyan-500/10" },
  prop: { label: "道具", icon: Package, color: "text-orange-500 bg-orange-500/10" },
};

function formatSeconds(value: number | null | undefined) {
  if (value == null) return "--";
  if (value < 60) return `${value.toFixed(1)}s`;
  const m = Math.floor(value / 60);
  const s = Math.round(value % 60);
  return `${m}m${s.toString().padStart(2, "0")}s`;
}

function statusText(status: string | null) {
  const map: Record<string, string> = {
    draft: "等待解析",
    parsing: "解析中",
    parsed: "待确认要素",
    adapting: "生成新剧本",
    ready: "可进入生成",
    materializing: "创建项目中",
    materialized: "已进入分镜",
    failed: "失败",
  };
  return status ? map[status] ?? status : "未知";
}

/** 蓝图里的单个镜头，原片与新片共用。 */
function NodeRow({ node }: { node: ReplicaNode }) {
  const [open, setOpen] = useState(false);
  const language = node.shotLanguage;
  const tags = [
    language?.shotType,
    language?.cameraAngle,
    language?.cameraMovement,
    language?.transition,
  ].filter(Boolean);
  return (
    <div className="rounded-xl border border-border/40 bg-background/40">
      <button
        type="button"
        onClick={() => setOpen((value) => !value)}
        className="flex w-full items-start gap-3 px-3 py-2.5 text-left"
      >
        <span className="mt-0.5 flex h-6 w-6 shrink-0 items-center justify-center rounded-md bg-muted text-[11px] font-medium text-muted-foreground">
          {node.order}
        </span>
        <div className="min-w-0 flex-1">
          <div className="flex items-center gap-2">
            <span className="text-xs font-medium">
              {formatSeconds(node.startSec)} - {formatSeconds(node.endSec)}
            </span>
            {node.role && (
              <span className="rounded-full bg-primary/10 px-1.5 py-0.5 text-[10px] text-primary">
                {node.role}
              </span>
            )}
          </div>
          <p className="mt-0.5 line-clamp-2 text-xs text-muted-foreground">
            {node.summary || "未填写画面描述"}
          </p>
          {tags.length > 0 && (
            <div className="mt-1 flex flex-wrap gap-1">
              {tags.map((tag) => (
                <span key={tag} className="rounded bg-muted/70 px-1.5 py-0.5 text-[10px] text-muted-foreground">
                  {tag}
                </span>
              ))}
            </div>
          )}
        </div>
        <ChevronDown className={cn("mt-1 h-3.5 w-3.5 shrink-0 text-muted-foreground transition-transform", open && "rotate-180")} />
      </button>
      {open && (
        <div className="border-t border-border/30 px-3 py-2.5 text-xs">
          {node.dialogue && node.dialogue.length > 0 && (
            <div className="mb-2">
              <p className="mb-1 text-[10px] font-medium text-muted-foreground">台词</p>
              {node.dialogue.map((line, index) => (
                <p key={index} className="text-muted-foreground">
                  {line.speaker ? `${line.speaker}：` : ""}
                  {line.text}
                </p>
              ))}
            </div>
          )}
          {node.generation?.videoPrompt && (
            <div>
              <p className="mb-1 text-[10px] font-medium text-muted-foreground">镜头提示词</p>
              <p className="whitespace-pre-wrap text-muted-foreground">
                {node.generation.videoPrompt}
              </p>
            </div>
          )}
          {node.elementRefs.length > 0 && (
            <div className="mt-2 flex flex-wrap gap-1">
              {node.elementRefs.map((ref) => (
                <span key={ref} className="rounded bg-primary/10 px-1.5 py-0.5 text-[10px] text-primary">
                  {ref}
                </span>
              ))}
            </div>
          )}
        </div>
      )}
    </div>
  );
}

function BlueprintPanel({
  title,
  blueprint,
  tone,
}: {
  title: string;
  blueprint: ReplicaBlueprint | null;
  tone: "original" | "adapted";
}) {
  if (!blueprint) {
    return (
      <div className="flex h-full min-h-[280px] flex-col items-center justify-center rounded-2xl border border-dashed border-border/40 p-8 text-center">
        <Film className="mb-2 h-8 w-8 text-muted-foreground/40" />
        <p className="text-sm text-muted-foreground">还没有{tone === "adapted" ? "新" : "原"}剧本</p>
      </div>
    );
  }
  const plan = blueprint.generationPlan;
  return (
    <div className="flex h-full min-h-0 flex-col rounded-2xl border border-border/40 bg-card/30">
      <div className="shrink-0 border-b border-border/30 px-4 py-3">
        <div className="flex items-center justify-between gap-2">
          <h3 className="text-sm font-semibold">{title}</h3>
          <span className={cn(
            "rounded-full px-2 py-0.5 text-[10px]",
            tone === "original" ? "bg-muted text-muted-foreground" : "bg-emerald-500/10 text-emerald-600",
          )}>
            {blueprint.nodes.length} 个镜头
          </span>
        </div>
        {blueprint.meta?.summary && (
          <p className="mt-1 line-clamp-2 text-[11px] leading-relaxed text-muted-foreground">
            {blueprint.meta.summary}
          </p>
        )}
        {blueprint.meta?.adaptationNotes && (
          <p className="mt-1 rounded-lg bg-emerald-500/5 px-2 py-1 text-[10px] text-emerald-700 dark:text-emerald-400">
            {blueprint.meta.adaptationNotes}
          </p>
        )}
        {plan && (
          <div className="mt-2 flex flex-wrap gap-1.5 text-[10px] text-muted-foreground">
            <span className="rounded bg-muted/70 px-1.5 py-0.5">
              {plan.mode === "whole_film" ? "整片直出" : `${plan.units.length} 镜逐镜生成`}
            </span>
            <span className="rounded bg-muted/70 px-1.5 py-0.5">≤ {plan.maxDurationSec}s / 段</span>
            <span className="rounded bg-muted/70 px-1.5 py-0.5">{plan.resolution}</span>
            {plan.generateAudio && <span className="rounded bg-muted/70 px-1.5 py-0.5">含音频</span>}
          </div>
        )}
      </div>
      {blueprint.beats.length > 0 && (
        <div className="shrink-0 border-b border-border/20 px-4 py-2">
          <div className="flex flex-wrap gap-1">
            {blueprint.beats.map((beat) => (
              <span key={beat.id} className="rounded-full border border-border/40 px-2 py-0.5 text-[10px] text-muted-foreground">
                {beat.name}
              </span>
            ))}
          </div>
        </div>
      )}
      <div className="min-h-0 flex-1 space-y-2 overflow-y-auto p-3">
        {blueprint.nodes.map((node) => (
          <NodeRow key={node.nodeKey} node={node} />
        ))}
      </div>
    </div>
  );
}


export default function ReplicaDetailPage() {
  const router = useRouter();
  const searchParams = useSearchParams();
  const { confirm } = useConfirm();
  const id = Number(searchParams.get("id"));

  const [detail, setDetail] = useState<ReplicaJobDetail | null>(null);
  // 详情轮询会重新签名视频地址；缓存首次播放地址，避免播放中被重置
  const videoUrlRef = useRef<string | null>(null);
  useEffect(() => {
    videoUrlRef.current = null;
  }, [id]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  const [instruction, setInstruction] = useState("");
  const [busyAction, setBusyAction] = useState<"parse" | "adapt" | "materialize" | null>(null);

  const load = useCallback(async () => {
    if (!id || Number.isNaN(id)) {
      setError("缺少复刻任务 ID");
      setLoading(false);
      return;
    }
    try {
      const data = await replicaApi.get(id);
      if (!videoUrlRef.current) {
        videoUrlRef.current = data.videoUrl;
      }
      setDetail({ ...data, videoUrl: videoUrlRef.current ?? data.videoUrl });
      setError("");
    } catch (err) {
      setError(getApiErrorMessage(err));
    } finally {
      setLoading(false);
    }
  }, [id]);

  useEffect(() => {
    void load();
  }, [load]);

  // 复刻导演在右侧对话里改要素/生成新剧本后，本页的 status 轮询只会在
  // parsing/adapting/materializing 时开启，无法感知 agent 直接在工具里把
  // job 推进到 ready/materialized。这里：
  // 1) 导演会话运行期间也持续轮询，实时反映进度；
  // 2) 导演会话从运行中转为结束时再刷新一次，让新剧本与最终状态覆盖页面。
  const directorRunning = useAssistantStore((state) =>
    Object.values(state.conversationStates).some((runtime) => {
      const scope = runtime.scopedAgent;
      if (!scope || scope.agentType !== "replica_director") return false;
      return scope.autoReferences?.some(
        (reference) => reference.type === "replica" && reference.id === id,
      ) && statusIsRunning(runtime.status);
    }),
  );

  const busyStatus = detail?.job.status;
  const polling = directorRunning
    || busyStatus === "parsing"
    || busyStatus === "adapting"
    || busyStatus === "materializing";

  useEffect(() => {
    if (!polling) return;
    const timer = window.setInterval(() => void load(), 3000);
    return () => window.clearInterval(timer);
  }, [polling, load]);

  const directorRunningRef = useRef(directorRunning);
  useEffect(() => {
    if (directorRunningRef.current && !directorRunning) {
      void load();
    }
    directorRunningRef.current = directorRunning;
  }, [directorRunning, load]);

  // 解析/改编/物化轮询从「运行中」切到「已结束」时补刷一次：
  // 后台可能刚好在最后一次轮询之后才把蓝图/要素落库，此时状态已推进到
  // parsed/ready/failed，但页面还没拿到最新数据，补一次刷新确保不残留空面板。
  const pollingRef = useRef(polling);
  useEffect(() => {
    if (pollingRef.current && !polling) {
      void load();
    }
    pollingRef.current = polling;
  }, [polling, load]);

  const handleParse = async () => {
    // 重新解析会清空绑定和旧新剧本，先让用户确认，避免误点丢失已做的替换
    if (detail?.originalBlueprint) {
      const ok = await confirm({
        title: "重新解析参考视频？",
        description: "会重新生成原片蓝图，并清空当前所有要素绑定与已生成的新剧本。",
        note: "已经导入分镜的项目不受影响，仅重置当前复刻任务。",
        confirmText: "重新解析",
        variant: "warning",
      });
      if (!ok) return;
    }
    setBusyAction("parse");
    try {
      await replicaApi.parse(id);
      toast.success("已开始解析参考视频");
      await load();
    } catch (err) {
      toast.error(getApiErrorMessage(err));
    } finally {
      setBusyAction(null);
    }
  };

  const handleAdapt = async () => {
    setBusyAction("adapt");
    try {
      const result = await replicaApi.adapt(id, {
        instruction: instruction.trim() || undefined,
      });
      setDetail({ ...result, videoUrl: videoUrlRef.current ?? result.videoUrl });
      toast.success("新剧本已生成，可左右对比确认");
    } catch (err) {
      toast.error(getApiErrorMessage(err));
    } finally {
      setBusyAction(null);
    }
  };

  const handleMaterialize = async () => {
    setBusyAction("materialize");
    try {
      const result = await replicaApi.materialize(id);
      toast.success(result.message);
      router.push(`/projects/${result.projectId}/storyboards`);
    } catch (err) {
      toast.error(getApiErrorMessage(err));
    } finally {
      setBusyAction(null);
    }
  };

  // 打开「复刻导演」对话：把聊天固定到当前复刻任务，agent 直接拿到 replicaId，
  // 并把原片可替换要素注入到输入框的 @ 引用里。
  const launchDirector = () => {
    if (!detail) return;
    const currentJob = detail.job;
    useAssistantStore.getState().launchScopedConversation({
      agentType: "replica_director",
      title: `复刻导演 · ${currentJob.projectName || currentJob.sourceVideoName || `#${currentJob.id}`}`,
      autoReferences: [{ type: "replica", id: currentJob.id }],
      elements: detail.elements.map((element) => ({
        id: element.id,
        name: element.name,
        type: element.type,
        description: element.description ?? undefined,
      })),
    });
  };

  const groups = useMemo(() => {
    const order = ["character", "scene", "prop"];
    const result: Record<string, ReplicaElement[]> = {};
    for (const element of detail?.elements ?? []) {
      if (!result[element.type]) result[element.type] = [];
      result[element.type].push(element);
    }
    return order.filter((key) => result[key]?.length).map((key) => ({
      type: key,
      label: typeMeta[key]?.label ?? key,
      elements: result[key],
    }));
  }, [detail?.elements]);

  if (loading) {
    return (
      <MainContentFrame>
        <div className="flex items-center justify-center py-24">
          <Loader2 className="mr-2 h-5 w-5 animate-spin text-muted-foreground" />
          <span className="text-sm text-muted-foreground">加载复刻任务...</span>
        </div>
      </MainContentFrame>
    );
  }

  if (error || !detail) {
    return (
      <MainContentFrame>
        <div className="flex flex-col items-center justify-center py-24 text-center">
          <AlertCircle className="mb-3 h-8 w-8 text-destructive" />
          <p className="text-sm text-muted-foreground">{error || "复刻任务不存在"}</p>
          <div className="mt-4 flex items-center gap-2">
            <Button variant="outline" onClick={() => void load()}>
              <RefreshCw />
              重试
            </Button>
            <Button variant="ghost" onClick={() => router.push("/replicas")}>
              <ArrowLeft />
              返回复刻工作台
            </Button>
          </div>
        </div>
      </MainContentFrame>
    );
  }

  const { job } = detail;
  const canParse = !polling && (
    job.status === "draft" || job.status === "failed"
    || job.status === "parsed" || job.status === "ready"
  );
  const canAdapt = !polling && Boolean(detail.originalBlueprint)
    && (job.status === "parsed" || job.status === "ready" || job.status === "failed");
  const hasBoundElements = detail.elements.some((element) => element.status === "bound");
  // 绑定了替换要素但新剧本还没生成/已过期时，不能直接物化原剧本，否则替换结果会丢失
  const canMaterialize = !polling && (
    (job.status === "ready" && Boolean(detail.adaptedBlueprint))
    || ((job.status === "parsed" || job.status === "ready")
      && !hasBoundElements && Boolean(detail.originalBlueprint))
  );
  const needsAdapt = hasBoundElements && !detail.adaptedBlueprint
    && (job.status === "parsed" || job.status === "ready" || job.status === "failed");

  return (
    <MainContentFrame>
      <motion.div
        className="max-w-[1500px]"
        initial={{ opacity: 0, y: 10 }}
        animate={{ opacity: 1, y: 0 }}
        transition={{ duration: 0.3 }}
      >
        <div className="mb-5 flex flex-wrap items-start justify-between gap-3">
          <div className="flex items-start gap-3">
            <Button variant="ghost" size="icon" onClick={() => router.push("/replicas")}>
              <ArrowLeft />
            </Button>
            <div>
              <h1 className="text-2xl font-bold tracking-tight">
                {job.projectName || job.sourceVideoName || `复刻任务 #${job.id}`}
              </h1>
              <div className="mt-1 flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
                <span>{statusText(job.status)}</span>
                <span>·</span>
                <span>{formatSeconds(job.sourceVideoDuration)}</span>
                {job.category && (
                  <>
                    <span>·</span>
                    <span>{job.category}</span>
                  </>
                )}
                {job.stage && (
                  <>
                    <span>·</span>
                    <span>{job.stage}</span>
                  </>
                )}
              </div>
            </div>
          </div>
          <div className="flex items-center gap-2">
            <Button onClick={launchDirector} className="gap-2">
              <Bot />
              复刻导演对话
            </Button>
            <Button variant="ghost" onClick={() => router.push("/assets")} title="共享素材库">
              <FolderOpen />
              素材库
            </Button>
            {canParse && (
              <Button variant="outline" onClick={() => void handleParse()} disabled={busyAction !== null}>
                {busyAction === "parse" ? <Loader2 className="animate-spin" /> : <RefreshCw />}
                {detail.originalBlueprint ? "重新解析" : "开始解析"}
              </Button>
            )}
            {canAdapt && (
              <Button variant="outline" onClick={() => void handleAdapt()} disabled={busyAction !== null}>
                {busyAction === "adapt" ? <Loader2 className="animate-spin" /> : <Wand2 />}
                生成新剧本
              </Button>
            )}
            {canMaterialize && (
              <Button onClick={() => void handleMaterialize()} disabled={busyAction !== null}>
                {busyAction === "materialize" ? <Loader2 className="animate-spin" /> : <Clapperboard />}
                确认并导入分镜
              </Button>
            )}
            {job.status === "materialized" && job.projectId && (
              <Button onClick={() => router.push(`/projects/${job.projectId}/storyboards`)}>
                <Play />
                进入分镜生成
              </Button>
            )}
          </div>
        </div>

        {polling && (
          <div className="mb-4 flex items-center gap-3 rounded-xl border border-blue-500/20 bg-blue-500/5 px-4 py-3">
            <Loader2 className="h-4 w-4 animate-spin text-blue-500" />
            <div className="min-w-0 flex-1">
              <p className="text-xs font-medium">{job.stage || "处理中"}</p>
              <div className="mt-1 h-1 w-full overflow-hidden rounded-full bg-blue-500/10">
                <div
                  className="h-full rounded-full bg-blue-500 transition-all"
                  style={{ width: `${Math.min(100, job.progress ?? 0)}%` }}
                />
              </div>
            </div>
            <span className="text-xs text-muted-foreground">{job.progress ?? 0}%</span>
          </div>
        )}

        {job.errorMessage && (
          <div className="mb-4 rounded-xl border border-destructive/20 bg-destructive/5 px-4 py-3 text-xs text-destructive">
            {job.errorMessage}
          </div>
        )}

        {needsAdapt && (
          <div className="mb-4 rounded-xl border border-amber-500/20 bg-amber-500/5 px-4 py-3 text-xs text-amber-700 dark:text-amber-400">
            替换要素已更新，旧的新剧本已失效。请点击「生成新剧本」按当前绑定重新生成，再导入分镜。
          </div>
        )}

        <div className="grid gap-5 xl:grid-cols-[380px_minmax(0,1fr)]">
          <div className="space-y-4">
            <div className="overflow-hidden rounded-2xl border border-border/40 bg-card/30">
              <div className="aspect-video bg-black">
                <video
                  key={detail.videoUrl}
                  src={resolveMediaUrl(detail.videoUrl) ?? undefined}
                  controls
                  preload="metadata"
                  className="h-full w-full"
                />
              </div>
              <div className="space-y-2 p-4">
                <div className="flex items-center justify-between gap-2">
                  <h2 className="text-sm font-semibold">参考视频</h2>
                  <span className="rounded-full bg-muted px-2 py-0.5 text-[10px] text-muted-foreground">
                    {formatSeconds(job.sourceVideoDuration)}
                  </span>
                </div>
                <p className="truncate text-[11px] text-muted-foreground">
                  {job.sourceVideoName || "上传视频"}
                </p>
                {detail.originalBlueprint?.meta?.summary && (
                  <p className="line-clamp-3 text-xs leading-relaxed text-muted-foreground">
                    {detail.originalBlueprint.meta.summary}
                  </p>
                )}
                <label className="block pt-1">
                  <span className="mb-1 block text-[11px] font-medium text-muted-foreground">
                    改编备注（可选）
                  </span>
                  <textarea
                    value={instruction}
                    onChange={(e) => setInstruction(e.target.value)}
                    rows={2}
                    placeholder="记录本次替换思路，会写进新剧本说明"
                    className="w-full resize-none rounded-lg border border-input bg-input/30 px-2.5 py-2 text-xs outline-none focus:border-ring"
                  />
                </label>
              </div>
            </div>

            <div className="rounded-2xl border border-border/40 bg-card/30 p-4">
              <div className="mb-3 flex items-center justify-between">
                <h2 className="text-sm font-semibold">可替换要素</h2>
                <span className="text-[11px] text-muted-foreground">
                  {detail.elements.length} 项
                </span>
              </div>
              {detail.elements.length === 0 ? (
                <p className="py-6 text-center text-xs text-muted-foreground">
                  解析完成后会在这里列出角色、场景、道具
                </p>
              ) : (
                <>
                  <p className="mb-3 rounded-lg bg-primary/5 px-2.5 py-2 text-[11px] leading-relaxed text-muted-foreground">
                    在右侧「复刻导演对话」里输入 <span className="font-mono text-primary">@</span> 引用要素，并说明替换成什么，AI 会帮你绑定素材并生成新剧本。
                  </p>
                  <div className="max-h-[520px] space-y-4 overflow-y-auto pr-1">
                    {groups.map((group) => (
                      <div key={group.type}>
                        <p className="mb-2 text-[11px] font-medium text-muted-foreground">
                          {group.label} · {group.elements.length}
                        </p>
                        <div className="space-y-1.5">
                          {group.elements.map((element) => {
                            const meta = typeMeta[element.type] ?? typeMeta.prop;
                            const Icon = meta.icon;
                            const bound = element.status === "bound"
                              && (element.assetId || element.assetItemId);
                            return (
                              <div
                                key={element.id}
                                className={cn(
                                  "flex items-center gap-2 rounded-lg border px-2.5 py-2",
                                  bound ? "border-emerald-500/30 bg-emerald-500/5" : "border-border/40 bg-background/30",
                                )}
                              >
                                <span className="grid size-7 shrink-0 place-items-center rounded-md bg-muted text-muted-foreground">
                                  <Icon className="size-3.5" />
                                </span>
                                <div className="min-w-0 flex-1">
                                  <div className="flex items-center gap-1.5">
                                    <span className={cn("rounded px-1 py-0.5 text-[10px]", meta.color)}>
                                      {meta.label}
                                    </span>
                                    <p className="truncate text-xs font-medium">{element.name}</p>
                                    {(element.importance === "high" || element.importance === "main") && (
                                      <span className="rounded bg-primary/10 px-1 py-0.5 text-[10px] text-primary">主要</span>
                                    )}
                                  </div>
                                  <p className="mt-0.5 text-[10px] text-muted-foreground/70">
                                    出现 {element.occurrences?.length ?? 0} 个镜头
                                    {bound ? ` · 已替换为 ${element.assetName || "自有资产"}` : " · 待替换"}
                                  </p>
                                </div>
                              </div>
                            );
                          })}
                        </div>
                      </div>
                    ))}
                  </div>
                </>
              )}
            </div>
          </div>

          <div className="grid min-h-[560px] gap-4 lg:grid-cols-2">
            <BlueprintPanel
              title="原片结构"
              blueprint={detail.originalBlueprint}
              tone="original"
            />
            <BlueprintPanel
              title={detail.adaptedBlueprint ? "新剧本" : "新剧本（待生成）"}
              blueprint={detail.adaptedBlueprint}
              tone="adapted"
            />
          </div>
        </div>
      </motion.div>
    </MainContentFrame>
  );
}