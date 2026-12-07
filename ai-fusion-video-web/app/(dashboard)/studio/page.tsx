"use client";

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useRouter, useSearchParams } from "next/navigation";
import {
  AlertCircle,
  CheckCircle2,
  Clapperboard,
  Film,
  Loader2,
  Pencil,
  Play,
  Sparkles,
  Trash2,
  Upload,
} from "lucide-react";
import { toast } from "sonner";
import { cn } from "@/lib/utils";
import { Button } from "@/components/ui/button";
import { useConfirm } from "@/components/ui/confirm-dialog";
import { getApiErrorMessage } from "@/lib/api/api-error";
import { toastApiError } from "@/lib/api/toast-api-error";
import { resolveMediaUrl } from "@/lib/api/client";
import { aiModelApi, type AiModel } from "@/lib/api/ai-model";
import { uploadAssistantInput } from "@/lib/api/storage";
import { replicaApi, type ReplicaJobSummary } from "@/lib/api/replica";
import type { ReplicaGroupNode } from "@/lib/api/replica-group";
import { useReplicaGroupStore } from "@/lib/store/replica-group-store";
import {
  REPLICA_GROUP_QUERY_KEY,
  UNGROUPED_SELECTION,
  parseGroupSelection,
  type ReplicaGroupSelection,
} from "@/lib/replica-group-selection";
import {
  Select,
  SelectContent,
  SelectGroup,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@/components/ui/select";

const MAX_VIDEO_MB = 100;
const UNGROUPED_VALUE = "0";

type CategoryKey = "all" | "pending" | "processing" | "ready" | "done";

const CATEGORIES: { key: CategoryKey; label: string; statuses: string[] }[] = [
  { key: "all", label: "全部", statuses: [] },
  { key: "pending", label: "待解析", statuses: ["draft", "failed"] },
  { key: "processing", label: "处理中", statuses: ["parsing", "adapting", "generating", "materializing"] },
  { key: "ready", label: "可生成", statuses: ["parsed", "ready", "draft_ready"] },
  { key: "done", label: "已完成", statuses: ["generated", "materialized"] },
];

const statusMeta: Record<
  string,
  { label: string; className: string; icon: typeof CheckCircle2 }
> = {
  draft: { label: "待解析", className: "text-amber-500 bg-amber-500/10", icon: Clapperboard },
  parsing: { label: "解析中", className: "text-blue-500 bg-blue-500/10", icon: Loader2 },
  parsed: { label: "待确认要素", className: "text-violet-500 bg-violet-500/10", icon: Sparkles },
  adapting: { label: "生成新剧本", className: "text-blue-500 bg-blue-500/10", icon: Loader2 },
  draft_ready: { label: "新剧本待确认", className: "text-amber-500 bg-amber-500/10", icon: Sparkles },
  ready: { label: "可生成", className: "text-emerald-500 bg-emerald-500/10", icon: CheckCircle2 },
  generating: { label: "生成中", className: "text-blue-500 bg-blue-500/10", icon: Loader2 },
  generated: { label: "已生成", className: "text-emerald-500 bg-emerald-500/10", icon: CheckCircle2 },
  materializing: { label: "创建项目", className: "text-blue-500 bg-blue-500/10", icon: Loader2 },
  materialized: { label: "已进入分镜", className: "text-emerald-500 bg-emerald-500/10", icon: CheckCircle2 },
  failed: { label: "失败", className: "text-destructive bg-destructive/10", icon: AlertCircle },
};

function supportsVideoReverse(model: AiModel) {
  return (
    model.modelType === 1 &&
    model.status === 1 &&
    (model.multimodalInputTypes ?? []).includes("video") &&
    (model.multimodalInputTransports?.video ?? []).includes("url")
  );
}

function formatTime(iso: string) {
  return new Date(iso).toLocaleString("zh-CN", {
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
  });
}

/** 收集某个分组及其所有子孙分组的 id，用于把子分组任务也归到父分组视图。 */
function collectGroupIds(groups: ReplicaGroupNode[], rootId: number): Set<number> {
  const childrenMap = new Map<number, number[]>();
  groups.forEach((group) => {
    if (group.parentId === null) return;
    const list = childrenMap.get(group.parentId) ?? [];
    list.push(group.id);
    childrenMap.set(group.parentId, list);
  });
  const result = new Set<number>();
  const stack = [rootId];
  while (stack.length > 0) {
    const id = stack.pop() as number;
    if (result.has(id)) continue;
    result.add(id);
    stack.push(...(childrenMap.get(id) ?? []));
  }
  return result;
}

function JobCard({
  job,
  groups,
  onOpen,
  onChanged,
  onMove,
}: {
  job: ReplicaJobSummary;
  groups: ReplicaGroupNode[];
  onOpen: (id: number) => void;
  onChanged: () => void;
  onMove: (id: number, groupId: number | null) => void;
}) {
  const { confirm } = useConfirm();
  const [editing, setEditing] = useState(false);
  const [name, setName] = useState(job.projectName || "");
  const [working, setWorking] = useState(false);
  const meta = statusMeta[job.status] ?? statusMeta.draft;
  const Icon = meta.icon;

  const groupItems = [
    { value: UNGROUPED_VALUE, label: "未分组" },
    ...groups.map((group) => ({ value: String(group.id), label: group.name })),
  ];
  const currentGroupValue = job.groupId === null ? UNGROUPED_VALUE : String(job.groupId);

  const saveName = async () => {
    const trimmed = name.trim();
    if (!trimmed || trimmed === (job.projectName || "")) {
      setEditing(false);
      setName(job.projectName || "");
      return;
    }
    setWorking(true);
    try {
      await replicaApi.rename(job.id, trimmed);
      onChanged();
    } catch (err) {
      toast.error(getApiErrorMessage(err));
    } finally {
      setWorking(false);
      setEditing(false);
    }
  };

  const handleDelete = async () => {
    const ok = await confirm({
      title: "删除复刻任务？",
      description: "删除后无法恢复，已经导入分镜的项目不受影响。",
      confirmText: "删除",
      variant: "warning",
    });
    if (!ok) return;
    setWorking(true);
    try {
      await replicaApi.remove(job.id);
      toast.success("已删除");
      onChanged();
    } catch (err) {
      toast.error(getApiErrorMessage(err));
      setWorking(false);
    }
  };

  return (
    <div className="group rounded-xl border border-border bg-card p-4 transition-colors hover:border-primary/40">
      <div className="flex gap-3">
        <button
          type="button"
          onClick={() => onOpen(job.id)}
          className="relative h-16 w-28 shrink-0 overflow-hidden rounded-lg bg-black"
        >
          {job.resultVideoUrl ? (
            <video
              src={resolveMediaUrl(job.resultVideoUrl) ?? undefined}
              preload="metadata"
              muted
              className="h-full w-full object-cover"
            />
          ) : (
            <span className="grid h-full w-full place-items-center text-muted-foreground">
              <Film className="h-6 w-6" />
            </span>
          )}
          {job.status === "generated" && (
            <span className="absolute inset-0 grid place-items-center bg-black/30">
              <Play className="h-5 w-5 text-white" />
            </span>
          )}
        </button>

        <div className="min-w-0 flex-1">
          {editing ? (
            <input
              autoFocus
              value={name}
              onChange={(e) => setName(e.target.value)}
              onBlur={() => void saveName()}
              onKeyDown={(e) => {
                if (e.key === "Enter") void saveName();
                if (e.key === "Escape") {
                  setEditing(false);
                  setName(job.projectName || "");
                }
              }}
              className="w-full rounded-md border border-input bg-background px-2 py-1 text-sm"
            />
          ) : (
            <button
              type="button"
              onClick={() => onOpen(job.id)}
              className="block w-full truncate text-left font-medium hover:underline"
              title={job.projectName || job.sourceVideoName || `#${job.id}`}
            >
              {job.projectName || job.sourceVideoName || `未命名任务 #${job.id}`}
            </button>
          )}
          <div className="mt-1 flex items-center gap-2">
            <span
              className={cn(
                "inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-xs",
                meta.className,
              )}
            >
              <Icon className={cn("h-3 w-3", job.status === "parsing" && "animate-spin")} />
              {meta.label}
            </span>
            <span className="text-xs text-muted-foreground">{formatTime(job.createTime)}</span>
          </div>
        </div>

        <div className="flex shrink-0 items-start gap-1 opacity-0 transition-opacity group-hover:opacity-100">
          <Select
            value={currentGroupValue}
            onValueChange={(value) => {
              if (value != null) onMove(job.id, value === UNGROUPED_VALUE ? null : Number(value));
            }}
            items={groupItems}
          >
            <SelectTrigger
              size="sm"
              className="h-7 max-w-[120px] px-2 text-xs text-muted-foreground hover:text-foreground"
              aria-label="移动到分组"
              title="移动到分组"
            >
              <SelectValue placeholder="未分组" />
            </SelectTrigger>
            <SelectContent className="text-xs">
              <SelectGroup>
                {groupItems.map((option) => (
                  <SelectItem key={option.value} value={option.value} className="text-xs">
                    {option.label}
                  </SelectItem>
                ))}
              </SelectGroup>
            </SelectContent>
          </Select>
          <button
            type="button"
            onClick={() => {
              setName(job.projectName || "");
              setEditing(true);
            }}
            disabled={working}
            className="rounded-md p-1.5 text-muted-foreground hover:bg-foreground/5 hover:text-foreground"
            title="重命名"
          >
            <Pencil className="h-3.5 w-3.5" />
          </button>
          <button
            type="button"
            onClick={() => void handleDelete()}
            disabled={working}
            className="rounded-md p-1.5 text-muted-foreground hover:bg-destructive/10 hover:text-destructive"
            title="删除"
          >
            <Trash2 className="h-3.5 w-3.5" />
          </button>
        </div>
      </div>
    </div>
  );
}

/** 复刻爆款工作台：分组树在全局侧边栏，这里只保留上传 + 按状态筛选的任务列表。 */
export default function StudioPage() {
  const router = useRouter();
  const searchParams = useSearchParams();

  const groups = useReplicaGroupStore((state) => state.groups);
  const groupsLoaded = useReplicaGroupStore((state) => state.version > 0);
  const loadGroups = useReplicaGroupStore((state) => state.fetch);

  const [jobs, setJobs] = useState<ReplicaJobSummary[]>([]);
  const [loading, setLoading] = useState(true);
  const [models, setModels] = useState<AiModel[]>([]);
  const [modelId, setModelId] = useState<number | null>(null);
  const [uploading, setUploading] = useState(false);
  const [uploadPercent, setUploadPercent] = useState(0);
  const [category, setCategory] = useState<CategoryKey>("all");
  const fileInputRef = useRef<HTMLInputElement>(null);

  const videoModels = useMemo(() => models.filter(supportsVideoReverse), [models]);

  const requested = parseGroupSelection(searchParams.get(REPLICA_GROUP_QUERY_KEY));

  const selection: ReplicaGroupSelection = useMemo(() => {
    if (requested === "all" || requested === UNGROUPED_SELECTION) return requested;
    if (!groupsLoaded) return requested;
    return groups.some((group) => String(group.id) === requested) ? requested : "all";
  }, [requested, groups, groupsLoaded]);

  const scopedJobs = useMemo(() => {
    if (selection === "all") return jobs;
    if (selection === UNGROUPED_SELECTION) {
      return jobs.filter((job) => job.groupId === null);
    }
    const ids = collectGroupIds(groups, Number(selection));
    return jobs.filter((job) => job.groupId !== null && ids.has(job.groupId));
  }, [jobs, groups, selection]);

  const filteredJobs = useMemo(() => {
    const active = CATEGORIES.find((c) => c.key === category);
    if (!active || active.statuses.length === 0) return scopedJobs;
    return scopedJobs.filter((job) => active.statuses.includes(job.status));
  }, [scopedJobs, category]);

  const categoryCounts = useMemo(() => {
    const counts: Record<string, number> = { all: scopedJobs.length };
    for (const job of scopedJobs) {
      for (const c of CATEGORIES) {
        if (c.statuses.includes(job.status)) {
          counts[c.key] = (counts[c.key] ?? 0) + 1;
        }
      }
    }
    return counts;
  }, [scopedJobs]);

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
    loadGroups().catch((err) => toastApiError(err, "加载分组失败"));
    aiModelApi
      .listByType(1)
      .then((list) => {
        setModels(list);
        const usable = list.filter(supportsVideoReverse);
        setModelId((c) => c ?? usable[0]?.id ?? null);
      })
      .catch((err) => toast.error(getApiErrorMessage(err)));
  }, [loadJobs, loadGroups]);

  useEffect(() => {
    if (!groupsLoaded) return;
    if (requested !== "all" && selection === "all") {
      router.replace("/studio");
    }
  }, [groupsLoaded, requested, selection, router]);

  useEffect(() => {
    setCategory("all");
  }, [selection]);

  const selectionLabel = useMemo(() => {
    if (selection === "all") return "全部复刻";
    if (selection === UNGROUPED_SELECTION) return "未分组";
    return groups.find((group) => String(group.id) === selection)?.name ?? "分组";
  }, [selection, groups]);

  const handlePickFile = async (files: FileList | null) => {
    const f = files?.[0] ?? null;
    if (!f) return;
    if (f.size > MAX_VIDEO_MB * 1024 * 1024) {
      toast.error(`视频不能超过 ${MAX_VIDEO_MB}MB`);
      return;
    }
    if (!modelId) {
      toast.error("暂无可用视频解析模型");
      return;
    }
    setUploading(true);
    setUploadPercent(0);
    try {
      const url = await uploadAssistantInput(f, modelId, "url", (percent) => {
        setUploadPercent(percent);
      });
      const groupId =
        selection !== "all" && selection !== UNGROUPED_SELECTION ? Number(selection) : null;
      const job = await replicaApi.create({
        modelId,
        sourceVideoUrl: url,
        sourceVideoName: f.name,
        sourceVideoSize: f.size,
        projectName: f.name,
        groupId,
      });
      toast.success("已创建复刻任务，去详情页解析");
      await loadJobs();
      router.push(`/studio/${job.id}`);
    } catch (err) {
      toast.error(getApiErrorMessage(err));
    } finally {
      setUploading(false);
      setUploadPercent(0);
      if (fileInputRef.current) fileInputRef.current.value = "";
    }
  };

  const handleMove = async (id: number, groupId: number | null) => {
    try {
      await replicaApi.moveToGroup(id, groupId);
      await loadJobs();
    } catch (err) {
      toast.error(getApiErrorMessage(err));
    }
  };

  return (
    <div className="flex flex-col">
      <header className="flex items-center justify-between">
        <div className="flex items-center gap-3">
          <div className="h-9 w-9 rounded-lg bg-primary/10 text-primary flex items-center justify-center">
            <Film className="h-5 w-5" />
          </div>
          <div>
            <h1 className="text-lg font-semibold leading-tight">复刻爆款</h1>
            <p className="text-xs text-muted-foreground">
              上传一条爆款视频，换成你的产品
            </p>
          </div>
        </div>
        <span className="text-xs text-muted-foreground">
          {videoModels.length > 0
            ? `${videoModels.length} 个可用解析模型`
            : "正在加载模型…"}
        </span>
      </header>

      <div className="mt-4">
        <div className="mb-4 flex flex-wrap items-center gap-3 rounded-xl border border-border bg-card p-4">
          <input
            type="file"
            accept="video/*"
            ref={fileInputRef}
            onChange={(e) => void handlePickFile(e.target.files)}
            className="hidden"
          />
          <Button onClick={() => fileInputRef.current?.click()} disabled={uploading || !modelId}>
            {uploading ? (
              <Loader2 className="h-4 w-4 animate-spin mr-2" />
            ) : (
              <Upload className="h-4 w-4 mr-2" />
            )}
            {uploading ? "上传中…" : "上传视频开始复刻"}
          </Button>
          <span className="text-xs text-muted-foreground">上传后自动进入详情页解析</span>
          {uploading && (
            <div className="flex min-w-[160px] flex-1 items-center gap-2">
              <div className="h-2 flex-1 overflow-hidden rounded-full bg-muted">
                <div
                  className="h-full rounded-full bg-primary transition-all"
                  style={{ width: `${uploadPercent}%` }}
                />
              </div>
              <span className="shrink-0 text-xs tabular-nums text-muted-foreground">
                {uploadPercent}%
              </span>
            </div>
          )}
        </div>

        <div className="mb-3 flex items-center justify-between gap-3">
          <h2 className="text-sm font-medium text-muted-foreground">{selectionLabel}</h2>
          <span className="text-xs text-muted-foreground/70">{scopedJobs.length} 个任务</span>
        </div>

        <div className="mb-4 flex flex-wrap gap-2">
          {CATEGORIES.map((c) => {
            const active = category === c.key;
            const count = categoryCounts[c.key] ?? 0;
            return (
              <button
                key={c.key}
                type="button"
                onClick={() => setCategory(c.key)}
                className={cn(
                  "inline-flex items-center gap-1.5 rounded-full border px-3 py-1.5 text-xs font-medium transition-colors",
                  active
                    ? "border-primary bg-primary text-primary-foreground"
                    : "border-border bg-background text-muted-foreground hover:border-primary/40 hover:text-foreground",
                )}
              >
                {c.label}
                <span
                  className={cn(
                    "rounded-full px-1.5 py-0.5 text-[10px] leading-none",
                    active ? "bg-primary-foreground/20" : "bg-muted",
                  )}
                >
                  {count}
                </span>
              </button>
            );
          })}
        </div>

        {loading ? (
          <div className="text-sm text-muted-foreground">加载中…</div>
        ) : scopedJobs.length === 0 ? (
          <div className="rounded-xl border border-dashed border-border p-10 text-center text-sm text-muted-foreground">
            {selection === "all" ? "还没有任务，上传一条爆款视频开始吧" : "该分组下暂无任务"}
          </div>
        ) : filteredJobs.length === 0 ? (
          <div className="rounded-xl border border-dashed border-border p-10 text-center text-sm text-muted-foreground">
            该分类下暂无任务
          </div>
        ) : (
          <div className="grid gap-3 md:grid-cols-2">
            {filteredJobs.map((job) => (
              <JobCard
                key={job.id}
                job={job}
                groups={groups}
                onOpen={(id) => router.push(`/studio/${id}`)}
                onChanged={() => void loadJobs()}
                onMove={handleMove}
              />
            ))}
          </div>
        )}
      </div>
    </div>
  );
}
