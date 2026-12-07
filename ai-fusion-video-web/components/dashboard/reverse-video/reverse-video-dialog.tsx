"use client";

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useRouter } from "next/navigation";
import { motion, AnimatePresence } from "framer-motion";
import {
  AlertTriangle,
  Check,
  CheckCircle2,
  Clapperboard,
  ExternalLink,
  Film,
  Loader2,
  RotateCcw,
  Sparkles,
  Upload,
  X,
} from "lucide-react";
import { toast } from "sonner";
import { cn } from "@/lib/utils";
import { getApiErrorMessage } from "@/lib/api/api-error";
import { aiModelApi, type AiModel } from "@/lib/api/ai-model";
import { artStyleApi, type ArtStylePreset } from "@/lib/api/art-style";
import { projectGroupApi, type ProjectGroupNode } from "@/lib/api/project-group";
import { uploadAssistantInput } from "@/lib/api/storage";
import {
  reverseVideoApi,
  type ReverseResult,
  type ReverseShot,
} from "@/lib/api/reference-reverse";
import { ReverseShotCard } from "./reverse-shot-card";
import { useStoryboardTask } from "@/lib/hooks/use-storyboard-task";
import { STORYBOARD_CHECK_PENDING_KEY } from "@/lib/store/storyboard-task-store";

const PLATFORM_OPTIONS = ["抖音自然流", "千川付费流", "小红书种草", "视频号"];
const MAX_VIDEO_MB = 50;

// 与「新建项目」弹窗保持同一套选项，反推建出来的项目才能和手动建的看起来一样
const PROJECT_TYPES = ["宣传片", "短剧", "漫剧", "动画", "纪录片", "MV"];
const ASPECT_RATIOS = ["9:16", "16:9", "1:1", "4:3"];

/** 反推的输入是实拍成片，默认优选「写实」预设；没有就退回第一个 */
function defaultArtStyleKey(presets: ArtStylePreset[]) {
  return presets.find((p) => p.key === "realistic")?.key ?? presets[0]?.key ?? "";
}

interface ReverseVideoDialogProps {
  open: boolean;
  onClose: () => void;
  /** 项目已落库后回调，父级据此刷新项目列表 */
  onApplied: () => void;
}

/** 判断模型是否可用于视频反推：对话模型 + 已启用 + 支持 video/url */
function supportsVideoReverse(model: AiModel) {
  return (
    model.modelType === 1 &&
    model.status === 1 &&
    (model.multimodalInputTypes ?? []).includes("video") &&
    (model.multimodalInputTransports?.video ?? []).includes("url")
  );
}

/** 把扁平分组拼成带层级缩进的选项，便于在下拉里看清归属 */
function buildGroupOptions(
  groups: ProjectGroupNode[],
): { id: number; name: string; label: string }[] {
  const children = new Map<number | null, ProjectGroupNode[]>();
  for (const group of groups) {
    const key = group.parentId ?? null;
    const list = children.get(key) ?? [];
    list.push(group);
    children.set(key, list);
  }
  const options: { id: number; name: string; label: string }[] = [];
  const visited = new Set<number>();
  const walk = (parentId: number | null, depth: number) => {
    for (const group of children.get(parentId) ?? []) {
      if (visited.has(group.id)) continue;
      visited.add(group.id);
      options.push({
        id: group.id,
        name: group.name,
        label: `${depth > 0 ? "　".repeat(depth) + "└ " : ""}${group.name}`,
      });
      walk(group.id, depth + 1);
    }
  };
  walk(null, 0);
  return options;
}

/**
 * 从参考视频反推镜头卡。
 * <p>
 * 反推是一次数分钟的多模态调用，走任务通道：提交拿 taskId，轮询阶段/进度/
 * 已识别镜头数。**任务成功即自动写入项目**（建项目 + 场次 + 镜头），
 * 因此这里没有「写入分镜」二次确认——不这样做，客户端一断连（代理超时、
 * 刷新、关窗）几分钟的产出就彻底丢了。
 * <p>
 * 写入后的编辑与 AI 补全在分镜页完成，那里有完整的镜头表与检查面板。
 */
export function ReverseVideoDialog({
  open,
  onClose,
  onApplied,
}: ReverseVideoDialogProps) {
  const router = useRouter();
  const fileInputRef = useRef<HTMLInputElement>(null);

  const [models, setModels] = useState<AiModel[]>([]);
  const [modelId, setModelId] = useState<number | null>(null);
  const [groups, setGroups] = useState<ProjectGroupNode[]>([]);
  const [groupId, setGroupId] = useState<number | null>(null);
  const [file, setFile] = useState<File | null>(null);
  const [videoUrl, setVideoUrl] = useState("");

  const [category, setCategory] = useState("");
  const [platform, setPlatform] = useState(PLATFORM_OPTIONS[0]);
  const [requirement, setRequirement] = useState("");
  const [projectName, setProjectName] = useState("");

  // 项目落地参数：反推成功即按这些值建项目，不选也要有合理默认，
  // 否则项目详情页会出现「类型/画风/比例 未设置」
  const [projectType, setProjectType] = useState(PROJECT_TYPES[0]);
  const [aspectRatio, setAspectRatio] = useState(ASPECT_RATIOS[0]);
  const [artPresets, setArtPresets] = useState<ArtStylePreset[]>([]);
  const [artStyle, setArtStyle] = useState<string>("");

  const [preparing, setPreparing] = useState(false);
  const [expandedIndex, setExpandedIndex] = useState<number | null>(0);
  const [error, setError] = useState("");

  // 每次打开弹窗用一个独立订阅标识，避免不同次反推互相覆盖
  const [taskScope] = useState(() => `reverse:${Math.random().toString(36).slice(2, 10)}`);
  const task = useStoryboardTask(taskScope);
  const reverseTask = task.task?.kind === "reverse" ? task.task : null;
  const reverseRunning = task.running && reverseTask !== null;
  const busy = preparing || reverseRunning;

  const result: ReverseResult | null = reverseTask?.reverse ?? null;
  const applied = reverseTask?.apply ?? null;
  const done = reverseTask?.status === "succeeded" && result !== null && applied !== null;
  const shots: ReverseShot[] = result?.shots ?? [];
  const report = applied?.report ?? null;

  const videoModels = useMemo(() => models.filter(supportsVideoReverse), [models]);
  const groupOptions = useMemo(() => buildGroupOptions(groups), [groups]);

  // 反推的进度由后端心跳推进（5 秒一次），这里再按秒走一个本地计时，
  // 让「已等待」肉眼可见地在动，而不是盯着一个数几分钟不变
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    if (!reverseRunning) return;
    setNow(Date.now());
    const timer = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, [reverseRunning]);
  const waitedSeconds =
    reverseRunning && reverseTask
      ? Math.max(0, Math.floor((now - reverseTask.startedAt) / 1000))
      : 0;

  const resetAll = useCallback(() => {
    setFile(null);
    setVideoUrl("");
    setCategory("");
    setPlatform(PLATFORM_OPTIONS[0]);
    setRequirement("");
    setProjectName("");
    setProjectType(PROJECT_TYPES[0]);
    setAspectRatio(ASPECT_RATIOS[0]);
    setArtStyle(defaultArtStyleKey(artPresets));
    setExpandedIndex(0);
    setError("");
    task.detach();
  }, [task, artPresets]);

  useEffect(() => {
    if (!open) return;
    aiModelApi
      .listByType(1)
      .then((list) => {
        setModels(list);
        const usable = list.filter(supportsVideoReverse);
        setModelId((current) => current ?? usable[0]?.id ?? null);
      })
      .catch((err) => toast.error(getApiErrorMessage(err)));
    // 分组只用于决定项目落到哪儿，加载失败不阻断反推
    projectGroupApi
      .tree()
      .then(setGroups)
      .catch(() => setGroups([]));
    // 画风预设：默认选第一个，加载失败只是没有画风可选，不影响反推
    artStyleApi
      .getPresets()
      .then((list) => {
        setArtPresets(list);
        setArtStyle((current) => current || defaultArtStyleKey(list));
      })
      .catch(() => setArtPresets([]));
  }, [open]);

  const handleClose = useCallback(() => {
    resetAll();
    onClose();
  }, [resetAll, onClose]);

  const handlePickFile = (picked: File | null) => {
    if (!picked) return;
    if (!picked.type.startsWith("video/")) {
      setError("请选择视频文件");
      return;
    }
    if (picked.size > MAX_VIDEO_MB * 1024 * 1024) {
      setError(`视频不能超过 ${MAX_VIDEO_MB}MB，请先压缩`);
      return;
    }
    setError("");
    setFile(picked);
    setVideoUrl("");
  };

  const handleReverse = async () => {
    if (!modelId) {
      setError("请选择支持视频输入的对话模型");
      return;
    }
    if (!file && !videoUrl) {
      setError("请上传参考视频");
      return;
    }
    setPreparing(true);
    setError("");
    try {
      let url = videoUrl;
      if (!url && file) {
        url = await uploadAssistantInput(file, modelId, "url");
        setVideoUrl(url);
      }
      const record = await task.run({
        kind: "reverse",
        label: `参考视频反推 · ${projectName.trim() || "自动命名"}`,
        submit: () =>
          reverseVideoApi.submitReverseTask({
            modelId,
            videoUrl: url,
            projectName: projectName.trim() || undefined,
            category: category.trim() || undefined,
            platform: platform || undefined,
            extraRequirement: requirement.trim() || undefined,
            groupId,
            projectType,
            aspectRatio,
            artStyle: artStyle || undefined,
          }),
      });
      if (!record) {
        setError("任务未返回结果，请重试");
        return;
      }
      if (record.status !== "succeeded" || !record.reverse || !record.apply) {
        setError(record.error || "反推失败，请重试或更换模型");
        return;
      }
      const blocking = record.apply.report?.errorCount ?? 0;
      const warning = record.apply.report?.warnCount ?? 0;
      toast.success(
        `已拆解 ${record.apply.itemCount} 个镜头并写入项目${
          blocking > 0 ? `，${blocking} 项待修` : warning > 0 ? `，${warning} 项警告` : ""
        }`,
      );
      // 项目列表已经多了一条，父级不刷新会看到旧数据
      onApplied();
    } catch (err) {
      setError(getApiErrorMessage(err));
    } finally {
      setPreparing(false);
    }
  };

  /** 跳到刚建好的项目；有阻塞项时让分镜页落地即打开检查面板 */
  const openProject = () => {
    if (!applied) return;
    if ((applied.report?.errorCount ?? 0) > 0) {
      sessionStorage.setItem(STORYBOARD_CHECK_PENDING_KEY, String(applied.projectId));
    }
    resetAll();
    onClose();
    router.push(`/projects/${applied.projectId}/storyboards`);
  };

  const displayName = projectName.trim()
    || result?.projectName
    || "参考视频反推项目";

  return (
    <AnimatePresence>
      {open && (
        <>
          <motion.div
            initial={{ opacity: 0 }}
            animate={{ opacity: 1 }}
            exit={{ opacity: 0 }}
            className="modal-overlay fixed inset-0 z-50"
            onClick={handleClose}
          />
          <motion.div
            initial={{ opacity: 0, scale: 0.96, y: 16 }}
            animate={{ opacity: 1, scale: 1, y: 0 }}
            exit={{ opacity: 0, scale: 0.96, y: 16 }}
            transition={{ duration: 0.2 }}
            className="fixed left-1/2 top-1/2 z-50 w-full max-w-3xl -translate-x-1/2 -translate-y-1/2 px-4"
          >
            <div className="modal-surface flex max-h-[88vh] flex-col overflow-hidden rounded-2xl border border-border/40">
              <div className="flex shrink-0 items-start justify-between px-5 pb-3 pt-5">
                <div>
                  <h2 className="flex items-center gap-2 text-base font-semibold">
                    <Clapperboard className="h-4 w-4 text-primary" />
                    从参考视频反推
                  </h2>
                  <p className="mt-1 text-xs text-muted-foreground">
                    上传一条成片，拆出镜头表并自动写入项目
                  </p>
                </div>
                <button
                  onClick={handleClose}
                  className="rounded-lg p-1.5 transition-colors hover:bg-muted"
                  aria-label="关闭"
                >
                  <X className="h-4 w-4 text-muted-foreground" />
                </button>
              </div>

              <div className="flex-1 space-y-4 overflow-y-auto px-5 pb-2">
                {done ? (
                  <>
                    {/* 落库结果 */}
                    <section className="space-y-2 rounded-xl border border-emerald-500/25 bg-emerald-500/5 p-3">
                      <div className="flex items-start gap-2">
                        <CheckCircle2 className="mt-0.5 h-4 w-4 shrink-0 text-emerald-600 dark:text-emerald-500" />
                        <div className="min-w-0 flex-1">
                          <p className="text-sm font-medium">
                            已写入项目「{displayName}」
                          </p>
                          <p className="mt-0.5 text-[11px] leading-relaxed text-muted-foreground">
                            {applied?.itemCount ?? shots.length} 个镜头
                            {report
                              ? ` · 通过 ${report.passShots} 个`
                              : ""}
                            {report && report.errorCount > 0
                              ? ` · ${report.errorCount} 项阻塞`
                              : ""}
                            {report && report.warnCount > 0
                              ? ` · ${report.warnCount} 项警告`
                              : ""}
                          </p>
                          {result?.videoSummary && (
                            <p className="mt-1 line-clamp-2 text-[11px] leading-relaxed text-muted-foreground">
                              {result.videoSummary}
                            </p>
                          )}
                        </div>
                      </div>
                      {report && report.errorCount > 0 && (
                        <div className="flex items-start gap-1.5 rounded-lg border border-amber-500/20 bg-amber-500/5 p-2">
                          <AlertTriangle className="mt-0.5 h-3 w-3 shrink-0 text-amber-500" />
                          <p className="text-[11px] leading-relaxed text-muted-foreground">
                            有 {report.errorCount} 项阻塞问题（多为缺台词/声音描述），
                            打开项目后会直接弹出检查面板，可一键补全
                          </p>
                        </div>
                      )}
                    </section>

                    <section className="space-y-2">
                      <div className="flex items-center justify-between">
                        <label className="text-xs font-medium text-muted-foreground">
                          镜头卡 · 共 {shots.length} 个（只读）
                        </label>
                        <span className="text-[11px] text-muted-foreground">
                          在分镜页可编辑、可让 AI 补全
                        </span>
                      </div>
                      <div className="space-y-2">
                        {shots.map((shot, index) => (
                          <ReverseShotCard
                            key={index}
                            shot={shot}
                            index={index}
                            readOnly
                            expanded={expandedIndex === index}
                            onToggle={() =>
                              setExpandedIndex(expandedIndex === index ? null : index)
                            }
                            onChange={() => {}}
                          />
                        ))}
                      </div>
                    </section>
                  </>
                ) : (
                  <>
                    {/* 上传 */}
                    <section className="space-y-2">
                      <label className="text-xs font-medium text-muted-foreground">参考视频</label>
                      <div
                        onClick={() => !busy && fileInputRef.current?.click()}
                        className={cn(
                          "flex items-center gap-3 rounded-xl border border-dashed p-3 transition-colors",
                          busy && "pointer-events-none opacity-70",
                          file || videoUrl
                            ? "border-primary/40 bg-primary/5"
                            : "border-border/40 hover:border-border/60"
                        )}
                      >
                        <div className="flex h-9 w-9 items-center justify-center rounded-lg bg-muted/60">
                          {file ? (
                            <Film className="h-4 w-4 text-primary" />
                          ) : (
                            <Upload className="h-4 w-4 text-muted-foreground" />
                          )}
                        </div>
                        <div className="min-w-0 flex-1">
                          <p className="truncate text-sm">
                            {file ? file.name : "点击选择视频文件"}
                          </p>
                          <p className="text-[11px] text-muted-foreground">
                            {file
                              ? `${(file.size / 1024 / 1024).toFixed(1)}MB · ${
                                  videoUrl ? "已上传到存储" : "待上传"
                                }`
                              : `MP4/MOV，不超过 ${MAX_VIDEO_MB}MB，且需公网可访问`}
                          </p>
                        </div>
                        {file && <Check className="h-4 w-4 text-primary" />}
                      </div>
                      <input
                        ref={fileInputRef}
                        type="file"
                        accept="video/mp4,video/webm,video/quicktime"
                        className="hidden"
                        onChange={(e) => handlePickFile(e.target.files?.[0] ?? null)}
                      />
                    </section>

                    {/* 反推参数 */}
                    <section className="grid grid-cols-2 gap-3">
                      <div className="space-y-1.5">
                        <label className="text-xs font-medium text-muted-foreground">识别模型</label>
                        <select
                          value={modelId ?? ""}
                          disabled={busy}
                          onChange={(e) => setModelId(Number(e.target.value) || null)}
                          className="w-full rounded-lg border border-border/30 bg-background/70 px-3 py-2 text-sm focus:border-primary/50 focus:outline-none disabled:opacity-70"
                        >
                          {videoModels.length === 0 && <option value="">无可用模型</option>}
                          {videoModels.map((model) => (
                            <option key={model.id} value={model.id}>
                              {model.name}
                            </option>
                          ))}
                        </select>
                      </div>
                      <div className="space-y-1.5">
                        <label className="text-xs font-medium text-muted-foreground">品类</label>
                        <input
                          type="text"
                          value={category}
                          disabled={busy}
                          onChange={(e) => setCategory(e.target.value)}
                          placeholder="美妆 / 食品 / 3C…"
                          className="w-full rounded-lg border border-border/30 bg-background/70 px-3 py-2 text-sm focus:border-primary/50 focus:outline-none disabled:opacity-70"
                        />
                      </div>
                      <div className="space-y-1.5">
                        <label className="text-xs font-medium text-muted-foreground">投放倾向</label>
                        <select
                          value={platform}
                          disabled={busy}
                          onChange={(e) => setPlatform(e.target.value)}
                          className="w-full rounded-lg border border-border/30 bg-background/70 px-3 py-2 text-sm focus:border-primary/50 focus:outline-none disabled:opacity-70"
                        >
                          {PLATFORM_OPTIONS.map((item) => (
                            <option key={item} value={item}>
                              {item}
                            </option>
                          ))}
                        </select>
                      </div>
                      <div className="space-y-1.5">
                        <label className="text-xs font-medium text-muted-foreground">额外要求</label>
                        <input
                          type="text"
                          value={requirement}
                          disabled={busy}
                          onChange={(e) => setRequirement(e.target.value)}
                          placeholder="如：突出价格锚点"
                          className="w-full rounded-lg border border-border/30 bg-background/70 px-3 py-2 text-sm focus:border-primary/50 focus:outline-none disabled:opacity-70"
                        />
                      </div>
                    </section>

                    {/* 项目落地：反推成功即按这里的设置建项目 */}
                    <section className="grid grid-cols-2 gap-3 rounded-xl border border-border/30 bg-muted/20 p-3">
                      <div className="space-y-1.5">
                        <label className="text-xs font-medium text-muted-foreground">
                          项目名（留空由 AI 命名）
                        </label>
                        <input
                          type="text"
                          value={projectName}
                          disabled={busy}
                          onChange={(e) => setProjectName(e.target.value)}
                          placeholder="反推完成后会以此名建项目"
                          className="w-full rounded-lg border border-border/30 bg-background/70 px-3 py-2 text-sm focus:border-primary/50 focus:outline-none disabled:opacity-70"
                        />
                      </div>
                      <div className="space-y-1.5">
                        <label className="text-xs font-medium text-muted-foreground">归入分组</label>
                        <select
                          value={groupId ?? ""}
                          disabled={busy}
                          onChange={(e) => setGroupId(Number(e.target.value) || null)}
                          className="w-full rounded-lg border border-border/30 bg-background/70 px-3 py-2 text-sm focus:border-primary/50 focus:outline-none disabled:opacity-70"
                        >
                          <option value="">不分组（未分组）</option>
                          {groupOptions.map((option) => (
                            <option key={option.id} value={option.id}>
                              {option.label}
                            </option>
                          ))}
                        </select>
                      </div>
                      <div className="space-y-1.5">
                        <label className="text-xs font-medium text-muted-foreground">项目类型</label>
                        <select
                          value={projectType}
                          disabled={busy}
                          onChange={(e) => setProjectType(e.target.value)}
                          className="w-full rounded-lg border border-border/30 bg-background/70 px-3 py-2 text-sm focus:border-primary/50 focus:outline-none disabled:opacity-70"
                        >
                          {PROJECT_TYPES.map((item) => (
                            <option key={item} value={item}>
                              {item}
                            </option>
                          ))}
                        </select>
                      </div>
                      <div className="space-y-1.5">
                        <label className="text-xs font-medium text-muted-foreground">画面比例</label>
                        <select
                          value={aspectRatio}
                          disabled={busy}
                          onChange={(e) => setAspectRatio(e.target.value)}
                          className="w-full rounded-lg border border-border/30 bg-background/70 px-3 py-2 text-sm focus:border-primary/50 focus:outline-none disabled:opacity-70"
                        >
                          {ASPECT_RATIOS.map((item) => (
                            <option key={item} value={item}>
                              {item}
                            </option>
                          ))}
                        </select>
                      </div>
                      <div className="col-span-2 space-y-1.5">
                        <label className="text-xs font-medium text-muted-foreground">画风</label>
                        <select
                          value={artStyle}
                          disabled={busy || artPresets.length === 0}
                          onChange={(e) => setArtStyle(e.target.value)}
                          className="w-full rounded-lg border border-border/30 bg-background/70 px-3 py-2 text-sm focus:border-primary/50 focus:outline-none disabled:opacity-70"
                        >
                          <option value="">不设置画风</option>
                          {artPresets.map((preset) => (
                            <option key={preset.key} value={preset.key}>
                              {preset.name}
                            </option>
                          ))}
                        </select>
                      </div>
                      <p className="col-span-2 text-[11px] leading-relaxed text-muted-foreground">
                        {groupOptions.length === 0
                          ? "还没有分组，可先在左侧项目树里建一个品类分组"
                          : "反推完成后自动建项目，并按上面的类型/比例/画风写入项目设置，同时生成剧本与分镜"}
                      </p>
                    </section>

                    {videoModels.length === 0 && (
                      <div className="flex items-start gap-1.5 rounded-lg border border-amber-500/20 bg-amber-500/5 p-2.5">
                        <AlertTriangle className="mt-0.5 h-3 w-3 shrink-0 text-amber-500" />
                        <p className="text-[11px] leading-relaxed text-muted-foreground">
                          没有可用于反推的模型。请先在
                          <strong> 设置 → AI 模型 </strong>
                          中为对话模型勾选 video 输入能力，并把传输方式设为 url。
                        </p>
                      </div>
                    )}

                    {reverseRunning && reverseTask && (
                      <section className="space-y-2 rounded-xl border border-primary/25 bg-primary/5 p-3">
                        <div className="flex items-center justify-between gap-3 text-xs">
                          <span className="inline-flex items-center gap-1.5 font-medium text-primary">
                            <Loader2 className="h-3.5 w-3.5 animate-spin" />
                            {reverseTask.stage?.trim() || "正在解析参考视频"}
                          </span>
                          <span className="shrink-0 text-muted-foreground">
                            {reverseTask.draftShotCount
                              ? `已识别 ${reverseTask.draftShotCount} 个镜头 · `
                              : ""}
                            {Math.round(reverseTask.progress)}% · 已等待{" "}
                            {Math.floor(waitedSeconds / 60)}:
                            {String(waitedSeconds % 60).padStart(2, "0")}
                          </span>
                        </div>
                        <div className="h-1.5 w-full overflow-hidden rounded-full bg-primary/10">
                          <div
                            className="h-full rounded-full bg-primary transition-[width] duration-500"
                            style={{ width: `${Math.min(100, Math.max(2, reverseTask.progress))}%` }}
                          />
                        </div>
                        {reverseTask.preview && (
                          <p className="max-h-16 overflow-hidden text-[11px] leading-relaxed text-muted-foreground">
                            {reverseTask.preview}
                          </p>
                        )}
                        <p className="text-[11px] text-muted-foreground">
                          模型正在逐个镜头输出，完成后自动写入项目；也可关闭弹窗，进度会继续显示在右上角任务中心
                        </p>
                      </section>
                    )}
                  </>
                )}

                {error && <p className="text-sm text-destructive">{error}</p>}
              </div>

              <div className="mt-2 flex shrink-0 items-center justify-between gap-3 border-t border-border/20 px-5 py-3.5">
                <p className="text-[11px] text-muted-foreground">
                  {done
                    ? "结果已成项目，编辑与补全在分镜页进行"
                    : reverseRunning
                      ? `${reverseTask?.stage?.trim() || "模型解析中"} · 完成后自动写入项目`
                      : "反推约需 1-3 分钟，完成后自动写入项目"}
                </p>
                <div className="flex gap-2">
                  {done ? (
                    <>
                      <button
                        onClick={resetAll}
                        className="inline-flex items-center gap-1.5 rounded-xl px-4 py-2 text-sm font-medium transition-colors hover:bg-muted"
                      >
                        <RotateCcw className="h-4 w-4" />
                        再反推一条
                      </button>
                      <button
                        onClick={openProject}
                        className="inline-flex items-center gap-2 rounded-xl bg-primary px-4 py-2 text-sm font-medium text-primary-foreground transition-opacity hover:opacity-90"
                      >
                        <ExternalLink className="h-4 w-4" />
                        打开项目
                      </button>
                    </>
                  ) : (
                    <>
                      <button
                        onClick={handleClose}
                        className="rounded-xl px-4 py-2 text-sm font-medium transition-colors hover:bg-muted"
                      >
                        取消
                      </button>
                      <button
                        onClick={handleReverse}
                        disabled={busy || (!file && !videoUrl)}
                        className="inline-flex items-center gap-2 rounded-xl bg-primary px-4 py-2 text-sm font-medium text-primary-foreground transition-opacity hover:opacity-90 disabled:cursor-not-allowed disabled:opacity-50"
                      >
                        {busy ? (
                          <Loader2 className="h-4 w-4 animate-spin" />
                        ) : (
                          <Sparkles className="h-4 w-4" />
                        )}
                        {preparing
                          ? "上传中…"
                          : reverseRunning
                            ? `拆解中… ${Math.round(reverseTask?.progress ?? 0)}%`
                            : "开始反推"}
                      </button>
                    </>
                  )}
                </div>
              </div>
            </div>
          </motion.div>
        </>
      )}
    </AnimatePresence>
  );
}
