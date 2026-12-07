"use client";

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useRouter, useSearchParams } from "next/navigation";
import {
  AlertCircle,
  CheckCircle2,
  Clapperboard,
  Film,
  Loader2,
  Plus,
  Sparkles,
  Upload,
  Video,
} from "lucide-react";
import { motion } from "framer-motion";
import { toast } from "sonner";
import { cn } from "@/lib/utils";
import { Button } from "@/components/ui/button";
import { MainContentFrame } from "@/components/dashboard/main-content-frame";
import { getApiErrorMessage } from "@/lib/api/api-error";
import { aiModelApi, type AiModel } from "@/lib/api/ai-model";
import { uploadAssistantInput } from "@/lib/api/storage";
import { replicaApi, type ReplicaJobSummary } from "@/lib/api/replica";

const PROJECT_TYPES = ["宣传片", "短剧", "漫剧", "动画", "纪录片", "MV"];
const ASPECT_RATIOS = ["9:16", "16:9", "1:1", "4:3"];
const PLATFORMS = ["抖音自然流", "千川付费流", "小红书种草", "视频号"];
const MAX_VIDEO_MB = 100;

const statusMeta: Record<
  string,
  { label: string; className: string; icon: typeof CheckCircle2 }
> = {
  draft: { label: "待解析", className: "text-amber-500 bg-amber-500/10", icon: Clapperboard },
  parsing: { label: "解析中", className: "text-blue-500 bg-blue-500/10", icon: Loader2 },
  parsed: { label: "待确认要素", className: "text-violet-500 bg-violet-500/10", icon: Sparkles },
  adapting: { label: "生成新剧本", className: "text-blue-500 bg-blue-500/10", icon: Loader2 },
  ready: { label: "可生成", className: "text-emerald-500 bg-emerald-500/10", icon: CheckCircle2 },
  materializing: { label: "创建项目", className: "text-blue-500 bg-blue-500/10", icon: Loader2 },
  materialized: { label: "已进入分镜", className: "text-emerald-500 bg-emerald-500/10", icon: CheckCircle2 },
  failed: { label: "失败", className: "text-destructive bg-destructive/10", icon: AlertCircle },
};

/** 与反推弹窗保持一致：对话模型 + 已启用 + 支持 video/url */
function supportsVideoReverse(model: AiModel) {
  return (
    model.modelType === 1 &&
    model.status === 1 &&
    (model.multimodalInputTypes ?? []).includes("video") &&
    (model.multimodalInputTransports?.video ?? []).includes("url")
  );
}

function formatDuration(seconds: number | null) {
  if (!seconds || seconds <= 0) return "未知时长";
  const m = Math.floor(seconds / 60);
  const s = Math.round(seconds % 60);
  return m > 0 ? `${m} 分 ${s} 秒` : `${s} 秒`;
}

function formatTime(iso: string) {
  const d = new Date(iso);
  return d.toLocaleString("zh-CN", {
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
  });
}

/** 参考视频复刻列表：左侧上传建任务，右侧查看历史。 */
export default function ReplicasPage() {
  const router = useRouter();
  const searchParams = useSearchParams();
  const createRef = useRef<HTMLDivElement>(null);

  const [jobs, setJobs] = useState<ReplicaJobSummary[]>([]);
  const [loading, setLoading] = useState(true);
  const [models, setModels] = useState<AiModel[]>([]);
  const [modelId, setModelId] = useState<number | null>(null);
  const [file, setFile] = useState<File | null>(null);
  const [projectName, setProjectName] = useState("");
  const [category, setCategory] = useState("");
  const [platform, setPlatform] = useState(PLATFORMS[0]);
  const [projectType, setProjectType] = useState(PROJECT_TYPES[0]);
  const [aspectRatio, setAspectRatio] = useState(ASPECT_RATIOS[0]);
  const [requirement, setRequirement] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState("");
  const fileInputRef = useRef<HTMLInputElement>(null);

  // 上传与创建拆成两步：先上传拿到可访问地址，再「开始复刻」只做 create + parse
  const [uploading, setUploading] = useState(false);
  const [uploadProgress, setUploadProgress] = useState(0);
  const [uploadedUrl, setUploadedUrl] = useState<string | null>(null);
  const [uploadedName, setUploadedName] = useState<string | null>(null);

  const videoModels = useMemo(() => models.filter(supportsVideoReverse), [models]);

  const loadJobs = useCallback(async () => {
    try {
      setJobs(await replicaApi.list());
    } catch (err) {
      toast.error(getApiErrorMessage(err));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadJobs();
    aiModelApi
      .listByType(1)
      .then((list) => {
        setModels(list);
        const usable = list.filter(supportsVideoReverse);
        setModelId((current) => current ?? usable[0]?.id ?? null);
      })
      .catch((err) => toast.error(getApiErrorMessage(err)));
  }, [loadJobs]);

  useEffect(() => {
    if (searchParams.get("new") === "1") {
      createRef.current?.scrollIntoView({ behavior: "smooth", block: "start" });
    }
  }, [searchParams]);

  // 解析中的任务自动刷新，用户不用手动刷新页面
  useEffect(() => {
    if (!jobs.some((job) => job.status === "parsing" || job.status === "materializing")) {
      return;
    }
    const timer = window.setInterval(() => void loadJobs(), 4000);
    return () => window.clearInterval(timer);
  }, [jobs, loadJobs]);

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
    // 换了文件就作废上一次的上传结果，强制重新上传
    setUploadedUrl(null);
    setUploadedName(null);
    setUploadProgress(0);
  };

  const handleUpload = async () => {
    if (!modelId) {
      setError("请先选择解析模型");
      return;
    }
    if (!file) {
      setError("请先选择参考视频");
      return;
    }
    setUploading(true);
    setUploadProgress(0);
    setError("");
    try {
      const url = await uploadAssistantInput(file, modelId, "url", (percent) => {
        setUploadProgress(percent);
      });
      setUploadedUrl(url);
      setUploadedName(file.name);
      toast.success("视频已上传");
    } catch (err) {
      setUploadedUrl(null);
      setUploadedName(null);
      setError(getApiErrorMessage(err));
    } finally {
      setUploading(false);
    }
  };

  const handleCreate = async () => {
    if (!modelId) {
      setError("请选择支持视频输入的解析模型");
      return;
    }
    if (!uploadedUrl || !file) {
      setError("请先上传参考视频");
      return;
    }
    setSubmitting(true);
    setError("");
    try {
      const job = await replicaApi.create({
        modelId,
        sourceVideoUrl: uploadedUrl,
        sourceVideoName: file.name,
        sourceVideoSize: file.size,
        projectName: projectName.trim() || undefined,
        category: category.trim() || undefined,
        platform,
        projectType,
        aspectRatio,
        extraRequirement: requirement.trim() || undefined,
      });
      try {
        await replicaApi.parse(job.id);
        toast.success("已创建复刻任务，正在解析参考视频");
      } catch (err) {
        toast.error(getApiErrorMessage(err));
      }
      router.push(`/replicas/detail?id=${job.id}`);
    } catch (err) {
      setError(getApiErrorMessage(err));
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <MainContentFrame>
      <motion.div
        className="max-w-[1200px]"
        initial={{ opacity: 0, y: 12 }}
        animate={{ opacity: 1, y: 0 }}
        transition={{ duration: 0.35 }}
      >
        <div className="mb-6">
          <h1 className="text-3xl font-bold tracking-tight">复刻工作台</h1>
          <p className="mt-1 text-muted-foreground">
            上传参考视频，AI 解析出原片结构与可替换要素，保留结构生成新片
          </p>
        </div>

        <div className="grid gap-6 lg:grid-cols-[420px_minmax(0,1fr)]">
          <div
            ref={createRef}
            className="h-fit rounded-2xl border border-border/40 bg-card/40 p-5 backdrop-blur-sm"
          >
            <div className="mb-4 flex items-center gap-2">
              <div className="flex h-9 w-9 items-center justify-center rounded-xl bg-primary/10">
                <Plus className="h-4 w-4 text-primary" />
              </div>
              <div>
                <h2 className="text-sm font-semibold">新建复刻</h2>
                <p className="text-xs text-muted-foreground">上传一条成片作为结构参考</p>
              </div>
            </div>

            <button
              type="button"
              onClick={() => fileInputRef.current?.click()}
              className={cn(
                "flex w-full flex-col items-center justify-center rounded-xl border border-dashed px-4 py-8 text-center transition-colors",
                file
                  ? "border-emerald-500/40 bg-emerald-500/5"
                  : "border-border/50 bg-background/30 hover:border-primary/40",
              )}
            >
              {file ? (
                <>
                  <Video className="mb-2 h-8 w-8 text-emerald-500" />
                  <span className="max-w-full truncate text-sm font-medium">{file.name}</span>
                  <span className="mt-1 text-xs text-muted-foreground">
                    {(file.size / 1024 / 1024).toFixed(1)} MB · 点击重新选择
                  </span>
                </>
              ) : (
                <>
                  <Upload className="mb-2 h-8 w-8 text-muted-foreground" />
                  <span className="text-sm font-medium">点击上传参考视频</span>
                  <span className="mt-1 text-xs text-muted-foreground">
                    支持 mp4/mov，最大 {MAX_VIDEO_MB}MB
                  </span>
                </>
              )}
            </button>
            <input
              ref={fileInputRef}
              type="file"
              accept="video/*"
              className="hidden"
              onChange={(e) => handlePickFile(e.target.files?.[0] ?? null)}
            />

            {file && (
              <div className="mt-3">
                {uploadedUrl && uploadedName === file.name ? (
                  <div className="flex items-center gap-2 rounded-lg border border-emerald-500/30 bg-emerald-500/5 px-3 py-2 text-xs text-emerald-600">
                    <CheckCircle2 className="h-4 w-4 shrink-0" />
                    已上传，可直接开始复刻
                  </div>
                ) : uploading ? (
                  <div>
                    <div className="mb-1 flex items-center justify-between text-xs text-muted-foreground">
                      <span>上传中…</span>
                      <span>{uploadProgress}%</span>
                    </div>
                    <div className="h-1.5 w-full overflow-hidden rounded-full bg-muted">
                      <div
                        className="h-full rounded-full bg-primary transition-all"
                        style={{ width: `${uploadProgress}%` }}
                      />
                    </div>
                  </div>
                ) : (
                  <Button
                    variant="outline"
                    className="w-full"
                    onClick={() => void handleUpload()}
                    disabled={uploading}
                  >
                    <Upload className="h-4 w-4" />
                    上传视频
                  </Button>
                )}
              </div>
            )}

            <div className="mt-4 space-y-3">
              <label className="block">
                <span className="mb-1 block text-xs font-medium text-muted-foreground">解析模型</span>
                <select
                  value={modelId ?? ""}
                  onChange={(e) => setModelId(Number(e.target.value))}
                  className="h-9 w-full rounded-lg border border-input bg-input/30 px-3 text-sm outline-none focus:border-ring"
                >
                  {videoModels.length === 0 && <option value="">没有可用的视频理解模型</option>}
                  {videoModels.map((model) => (
                    <option key={model.id} value={model.id}>
                      {model.name}
                    </option>
                  ))}
                </select>
              </label>

              <label className="block">
                <span className="mb-1 block text-xs font-medium text-muted-foreground">项目名称</span>
                <input
                  value={projectName}
                  onChange={(e) => setProjectName(e.target.value)}
                  placeholder="留空由 AI 根据视频命名"
                  className="h-9 w-full rounded-lg border border-input bg-input/30 px-3 text-sm outline-none focus:border-ring"
                />
              </label>

              <div className="grid grid-cols-2 gap-3">
                <label className="block">
                  <span className="mb-1 block text-xs font-medium text-muted-foreground">品类</span>
                  <input
                    value={category}
                    onChange={(e) => setCategory(e.target.value)}
                    placeholder="美妆 / 食品 / 3C"
                    className="h-9 w-full rounded-lg border border-input bg-input/30 px-3 text-sm outline-none focus:border-ring"
                  />
                </label>
                <label className="block">
                  <span className="mb-1 block text-xs font-medium text-muted-foreground">投放平台</span>
                  <select
                    value={platform}
                    onChange={(e) => setPlatform(e.target.value)}
                    className="h-9 w-full rounded-lg border border-input bg-input/30 px-3 text-sm outline-none focus:border-ring"
                  >
                    {PLATFORMS.map((item) => (
                      <option key={item} value={item}>
                        {item}
                      </option>
                    ))}
                  </select>
                </label>
              </div>

              <div className="grid grid-cols-2 gap-3">
                <label className="block">
                  <span className="mb-1 block text-xs font-medium text-muted-foreground">项目类型</span>
                  <select
                    value={projectType}
                    onChange={(e) => setProjectType(e.target.value)}
                    className="h-9 w-full rounded-lg border border-input bg-input/30 px-3 text-sm outline-none focus:border-ring"
                  >
                    {PROJECT_TYPES.map((item) => (
                      <option key={item} value={item}>
                        {item}
                      </option>
                    ))}
                  </select>
                </label>
                <label className="block">
                  <span className="mb-1 block text-xs font-medium text-muted-foreground">画面比例</span>
                  <select
                    value={aspectRatio}
                    onChange={(e) => setAspectRatio(e.target.value)}
                    className="h-9 w-full rounded-lg border border-input bg-input/30 px-3 text-sm outline-none focus:border-ring"
                  >
                    {ASPECT_RATIOS.map((item) => (
                      <option key={item} value={item}>
                        {item}
                      </option>
                    ))}
                  </select>
                </label>
              </div>

              <label className="block">
                <span className="mb-1 block text-xs font-medium text-muted-foreground">额外要求</span>
                <textarea
                  value={requirement}
                  onChange={(e) => setRequirement(e.target.value)}
                  rows={3}
                  placeholder="例如：保留原片节奏，把产品换成我的品牌"
                  className="w-full resize-none rounded-lg border border-input bg-input/30 px-3 py-2 text-sm outline-none focus:border-ring"
                />
              </label>

              {error && <p className="text-xs text-destructive">{error}</p>}

              <Button
                className="w-full"
                onClick={() => void handleCreate()}
                disabled={submitting || !uploadedUrl || uploadedName !== file?.name}
              >
                {submitting ? <Loader2 className="animate-spin" /> : <Clapperboard />}
                {submitting ? "创建并解析中..." : "开始复刻"}
              </Button>
              {file && !(uploadedUrl && uploadedName === file.name) && (
                <p className="text-center text-xs text-muted-foreground">请先上传视频，再开始复刻</p>
              )}
            </div>
          </div>

          <div>
            <div className="mb-3 flex items-center justify-between">
              <h2 className="text-sm font-semibold">全部复刻</h2>
              <span className="text-xs text-muted-foreground">{jobs.length} 个任务</span>
            </div>
            {loading ? (
              <div className="flex items-center justify-center rounded-2xl border border-border/40 py-20">
                <Loader2 className="mr-2 h-5 w-5 animate-spin text-muted-foreground" />
                <span className="text-sm text-muted-foreground">加载中...</span>
              </div>
            ) : jobs.length === 0 ? (
              <div className="flex flex-col items-center justify-center rounded-2xl border border-dashed border-border/40 py-20 text-center">
                <Film className="mb-3 h-10 w-10 text-muted-foreground/50" />
                <p className="text-sm text-muted-foreground">还没有复刻任务</p>
                <p className="mt-1 text-xs text-muted-foreground/70">
                  上传一条参考视频，开始第一次结构复刻
                </p>
              </div>
            ) : (
              <div className="space-y-3">
                {jobs.map((job) => {
                  const meta = statusMeta[job.status] ?? statusMeta.draft;
                  const Icon = meta.icon;
                  const busy = job.status === "parsing" || job.status === "adapting"
                    || job.status === "materializing";
                  return (
                    <button
                      key={job.id}
                      type="button"
                      onClick={() => router.push(`/replicas/detail?id=${job.id}`)}
                      className="flex w-full items-center gap-4 rounded-2xl border border-border/40 bg-card/40 p-4 text-left transition-colors hover:border-primary/40 hover:bg-card/60"
                    >
                      <div className="flex h-12 w-12 shrink-0 items-center justify-center rounded-xl bg-muted/50">
                        <Video className="h-5 w-5 text-muted-foreground" />
                      </div>
                      <div className="min-w-0 flex-1">
                        <div className="flex items-center gap-2">
                          <p className="truncate text-sm font-medium">
                            {job.projectName || job.sourceVideoName || `复刻任务 #${job.id}`}
                          </p>
                          <span className={cn(
                            "inline-flex shrink-0 items-center gap-1 rounded-full px-2 py-0.5 text-[11px]",
                            meta.className,
                          )}>
                            <Icon className={cn("h-3 w-3", busy && "animate-spin")} />
                            {meta.label}
                          </span>
                        </div>
                        <p className="mt-1 truncate text-xs text-muted-foreground">
                          {formatDuration(job.sourceVideoDuration)}
                          {job.category ? ` · ${job.category}` : ""}
                          {job.stage ? ` · ${job.stage}` : ""}
                        </p>
                        <p className="mt-0.5 text-[11px] text-muted-foreground/60">
                          {formatTime(job.createTime)}
                        </p>
                      </div>
                      <div className="shrink-0 text-right">
                        <span className="text-xs text-muted-foreground">
                          {job.progress ?? 0}%
                        </span>
                        <div className="mt-1.5 h-1 w-16 overflow-hidden rounded-full bg-muted">
                          <div
                            className="h-full rounded-full bg-primary transition-all"
                            style={{ width: `${Math.min(100, job.progress ?? 0)}%` }}
                          />
                        </div>
                      </div>
                    </button>
                  );
                })}
              </div>
            )}
          </div>
        </div>
      </motion.div>
    </MainContentFrame>
  );
}