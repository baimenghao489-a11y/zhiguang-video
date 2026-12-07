"use client";

import { useEffect, useState } from "react";
import {
  Loader2,
  PackageOpen,
  Search,
  Store,
} from "lucide-react";
import { toast } from "sonner";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import { ButtonGroup } from "@/components/ui/button-group";
import { Input } from "@/components/ui/input";
import {
  agentConfigApi,
  type AgentSkillImportPreview,
  type SkillStoreItem,
} from "@/lib/api/agent-config";

interface SkillStoreDialogProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onInstalled: () => Promise<void>;
}

export function SkillStoreDialog({
  open,
  onOpenChange,
  onInstalled,
}: SkillStoreDialogProps) {
  const [loading, setLoading] = useState(false);
  const [categories, setCategories] = useState<string[]>([]);
  const [skills, setSkills] = useState<SkillStoreItem[]>([]);
  const [category, setCategory] = useState("all");
  const [keyword, setKeyword] = useState("");
  const [installedMap, setInstalledMap] = useState<Record<string, boolean>>({});
  const [installing, setInstalling] = useState<string | null>(null);
  const [previewSkillId, setPreviewSkillId] = useState<string | null>(null);
  const [preview, setPreview] = useState<AgentSkillImportPreview | null>(null);
  const [previewLoading, setPreviewLoading] = useState(false);

  useEffect(() => {
    if (!open) return;
    void loadStore();
  }, [open]);

  useEffect(() => {
    if (!open) return;
    const timer = setTimeout(() => {
      void loadSkills();
    }, 200);
    return () => clearTimeout(timer);
  }, [open, category, keyword]);

  const loadStore = async () => {
    setLoading(true);
    try {
      const [cats, list] = await Promise.all([
        agentConfigApi.skillStoreCategories(),
        agentConfigApi.skillStore(),
      ]);
      setCategories(cats);
      setSkills(list);
      const installed: Record<string, boolean> = {};
      await Promise.all(
        list.map(async (skill) => {
          try {
            const result = await agentConfigApi.isSkillInstalled(skill.skillId);
            installed[skill.skillId] = result;
          } catch {
            installed[skill.skillId] = false;
          }
        }),
      );
      setInstalledMap(installed);
    } catch (error) {
      toast.error(
        error instanceof Error ? error.message : "加载 Skill 商店失败",
      );
    } finally {
      setLoading(false);
    }
  };

  const loadSkills = async () => {
    try {
      const list = await agentConfigApi.skillStore(
        category === "all" ? undefined : category,
        keyword || undefined,
      );
      setSkills(list);
    } catch (error) {
      toast.error(
        error instanceof Error ? error.message : "加载 Skill 列表失败",
      );
    }
  };

  const handleInstall = async (skill: SkillStoreItem) => {
    setInstalling(skill.skillId);
    try {
      const result = await agentConfigApi.installStoreSkill(
        skill.skillId,
        skill.displayName,
      );
      toast.success(
        `安装成功：新建 ${result.createdCount} 个，覆盖 ${result.replacedCount} 个`,
      );
      setInstalledMap((prev) => ({ ...prev, [skill.skillId]: true }));
      try {
        await onInstalled();
      } catch {
        // ignore
      }
    } catch (error) {
      toast.error(
        error instanceof Error ? error.message : "安装 Skill 失败",
      );
    } finally {
      setInstalling(null);
    }
  };

  const handlePreview = async (skill: SkillStoreItem) => {
    setPreviewSkillId(skill.skillId);
    setPreview(null);
    setPreviewLoading(true);
    try {
      const result = await agentConfigApi.previewStoreSkill(skill.skillId);
      setPreview(result);
    } catch (error) {
      toast.error(
        error instanceof Error ? error.message : "预检 Skill 失败",
      );
    } finally {
      setPreviewLoading(false);
    }
  };

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="max-h-[calc(100vh-2rem)] flex flex-col overflow-hidden rounded-2xl sm:max-w-4xl">
        <DialogHeader className="shrink-0 pr-8">
          <DialogTitle className="flex items-center gap-2">
            <Store className="size-5 text-primary" />
            Skill 商店
          </DialogTitle>
          <DialogDescription>
            浏览并一键安装社区精选 Skill，扩展智能体能力。
          </DialogDescription>
        </DialogHeader>

        <div className="flex shrink-0 items-center gap-2 py-2">
          <div className="relative flex-1">
            <Search className="absolute left-3 top-1/2 size-4 -translate-y-1/2 text-muted-foreground" />
            <Input
              placeholder="搜索 Skill..."
              value={keyword}
              onChange={(e) => setKeyword(e.target.value)}
              className="pl-9"
            />
          </div>
        </div>

        <div className="shrink-0">
          <ButtonGroup className="flex-wrap gap-1">
            <Button
              size="sm"
              variant={category === "all" ? "default" : "outline"}
              onClick={() => setCategory("all")}
              className="h-7 text-xs"
            >
              全部
            </Button>
            {categories.map((cat) => (
              <Button
                key={cat}
                size="sm"
                variant={category === cat ? "default" : "outline"}
                onClick={() => setCategory(cat)}
                className="h-7 text-xs"
              >
                {cat}
              </Button>
            ))}
          </ButtonGroup>
        </div>

        <div className="min-h-0 flex-1 overflow-y-auto py-1">
          {loading ? (
            <div className="flex min-h-48 items-center justify-center gap-2 text-sm text-muted-foreground">
              <Loader2 className="animate-spin" />正在加载商店...
            </div>
          ) : skills.length === 0 ? (
            <div className="flex min-h-48 flex-col items-center justify-center p-6 text-center">
              <PackageOpen className="size-5 text-muted-foreground" />
              <p className="mt-2 text-sm font-medium">没有找到匹配的 Skill</p>
              <p className="mt-1 text-xs text-muted-foreground">
                试试其他分类或关键词
              </p>
            </div>
          ) : (
            <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3">
              {skills.map((skill) => {
                const installed = installedMap[skill.skillId] ?? false;
                return (
                  <div
                    key={skill.skillId}
                    className="flex flex-col rounded-lg border border-border/20 bg-background/70 p-3 transition-colors hover:bg-muted/40"
                  >
                    <div className="flex items-start gap-3">
                      <div className="text-2xl leading-none">
                        {skill.icon || "📦"}
                      </div>
                      <div className="min-w-0 flex-1">
                        <div className="flex items-center gap-2">
                          <span className="truncate text-sm font-medium">
                            {skill.displayName || skill.name}
                          </span>
                          {installed && (
                            <Badge
                              variant="secondary"
                              className="shrink-0 text-[10px]"
                            >
                              已安装
                            </Badge>
                          )}
                        </div>
                        <div className="mt-0.5 truncate font-mono text-[11px] text-muted-foreground">
                          {skill.name}
                        </div>
                      </div>
                    </div>

                    <p className="mt-2 line-clamp-2 flex-1 text-xs leading-relaxed text-muted-foreground">
                      {skill.description}
                    </p>

                    <div className="mt-2 flex flex-wrap items-center gap-1">
                      {skill.hasScripts && (
                        <Badge variant="outline" className="text-[10px]">
                          含脚本
                        </Badge>
                      )}
                      {skill.hasReferences && (
                        <Badge variant="outline" className="text-[10px]">
                          引用
                        </Badge>
                      )}
                      {skill.hasAssets && (
                        <Badge variant="outline" className="text-[10px]">
                          资源
                        </Badge>
                      )}
                      {skill.category && (
                        <Badge variant="secondary" className="ml-auto text-[10px]">
                          {skill.category}
                        </Badge>
                      )}
                    </div>

                    <div className="mt-3 flex gap-2">
                      <Button
                        size="sm"
                        variant="outline"
                        className="flex-1"
                        onClick={() => handlePreview(skill)}
                        disabled={previewSkillId === skill.skillId && previewLoading}
                      >
                        {previewSkillId === skill.skillId && previewLoading ? (
                          <Loader2 className="animate-spin size-3" />
                        ) : (
                          "详情"
                        )}
                      </Button>
                      <Button
                        size="sm"
                        className="flex-1"
                        onClick={() => handleInstall(skill)}
                        disabled={installed || installing === skill.skillId}
                      >
                        {installing === skill.skillId ? (
                          <>
                            <Loader2 className="animate-spin size-3" />
                            安装中
                          </>
                        ) : installed ? (
                          "已安装"
                        ) : (
                          "安装"
                        )}
                      </Button>
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </div>

        {preview && previewSkillId && (
          <div className="mt-3 max-h-60 shrink-0 overflow-y-auto rounded-lg border border-border/20 bg-muted/30 p-3">
            <div className="mb-2 text-xs font-medium text-muted-foreground">
              预览信息
            </div>
            {preview.errors.length > 0 && (
              <div className="mb-2 rounded border border-destructive/40 bg-destructive/5 p-2">
                <ul className="space-y-1 text-xs text-destructive">
                  {preview.errors.map((e) => (
                    <li key={e}>· {e}</li>
                  ))}
                </ul>
              </div>
            )}
            {preview.warnings.length > 0 && (
              <div className="mb-2 rounded border border-amber-500/30 bg-amber-500/5 p-2">
                <ul className="space-y-1 text-xs text-amber-600 dark:text-amber-400">
                  {preview.warnings.map((w) => (
                    <li key={w}>· {w}</li>
                  ))}
                </ul>
              </div>
            )}
            {preview.skills.map((s) => (
              <div key={s.rootPath} className="text-xs">
                <div className="font-medium">{s.name || s.rootPath}</div>
                <div className="text-muted-foreground">
                  {s.fileCount} 个文件 · {formatBytes(s.totalBytes)}
                </div>
                {s.description && (
                  <p className="mt-1 text-muted-foreground">{s.description}</p>
                )}
              </div>
            ))}
          </div>
        )}
      </DialogContent>
    </Dialog>
  );
}

function formatBytes(value: number) {
  if (value < 1024) return `${value} B`;
  if (value < 1024 * 1024) return `${(value / 1024).toFixed(1)} KB`;
  return `${(value / 1024 / 1024).toFixed(1)} MB`;
}

