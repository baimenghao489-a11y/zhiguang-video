"use client";

import { Clock, FolderKanban, Loader2, Trash2 } from "lucide-react";
import { motion } from "framer-motion";
import { cn } from "@/lib/utils";
import {
  Select,
  SelectContent,
  SelectGroup,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@/components/ui/select";
import type { Project } from "@/lib/api/project";
import type { ProjectGroupNode } from "@/lib/api/project-group";

const gradients = [
  "from-blue-500/10 via-transparent to-transparent",
  "from-purple-500/10 via-transparent to-transparent",
  "from-green-500/10 via-transparent to-transparent",
  "from-orange-500/10 via-transparent to-transparent",
  "from-pink-500/10 via-transparent to-transparent",
  "from-cyan-500/10 via-transparent to-transparent",
];

const iconColors = [
  "text-blue-400",
  "text-purple-400",
  "text-green-400",
  "text-orange-400",
  "text-pink-400",
  "text-cyan-400",
];

/** 未分组在 Select 里用保留值 0 表示 */
const UNGROUPED_VALUE = "0";

function formatTime(iso: string) {
  const d = new Date(iso);
  const diff = Date.now() - d.getTime();
  const mins = Math.floor(diff / 60000);
  if (mins < 1) return "刚刚";
  if (mins < 60) return `${mins} 分钟前`;
  const hours = Math.floor(mins / 60);
  if (hours < 24) return `${hours} 小时前`;
  const days = Math.floor(hours / 24);
  if (days < 30) return `${days} 天前`;
  return d.toLocaleDateString("zh-CN");
}

interface ProjectCardProps {
  project: Project;
  index: number;
  /** 可见分组列表，用于「移动到」下拉 */
  groups: ProjectGroupNode[];
  deleting: boolean;
  onOpen: () => void;
  onDelete: () => void;
  onMove: (groupId: number | null) => void;
}

/**
 * 项目卡片。
 * <p>
 * 卡片整体是进入项目的入口，右下角的下拉只负责把项目移动到别的分组，
 * 因此对交互控件统一做事件拦截，避免误触发跳转。
 */
export function ProjectCard({
  project,
  index,
  groups,
  deleting,
  onOpen,
  onDelete,
  onMove,
}: ProjectCardProps) {
  const groupItems = [
    { value: UNGROUPED_VALUE, label: "未分组" },
    ...groups.map((group) => ({ value: String(group.id), label: group.name })),
  ];
  const currentGroupValue = project.groupId === null ? UNGROUPED_VALUE : String(project.groupId);

  return (
    <motion.div
      whileHover={{ y: -4, transition: { duration: 0.2 } }}
      onClick={onOpen}
      className={cn(
        "group relative rounded-xl border border-border/30 p-5 cursor-pointer",
        "bg-card/50 backdrop-blur-sm",
        "hover:border-border/50 transition-all duration-300"
      )}
    >
      <div
        className={cn(
          "absolute inset-0 rounded-xl bg-linear-to-br opacity-0 group-hover:opacity-100 transition-opacity duration-500",
          gradients[index % gradients.length]
        )}
      />

      <div className="relative z-10">
        <div className="mb-3 flex items-start justify-between gap-2">
          <div className="flex min-w-0 items-center gap-2">
            <FolderKanban
              className={cn("h-4 w-4 shrink-0", iconColors[index % iconColors.length])}
            />
            <h3 className="line-clamp-1 text-base font-semibold">{project.name}</h3>
          </div>
          <button
            onClick={(e) => {
              e.stopPropagation();
              onDelete();
            }}
            disabled={deleting}
            aria-label="删除项目"
            className="rounded-lg p-1.5 opacity-0 transition-all hover:bg-destructive/10 group-hover:opacity-100"
          >
            {deleting ? (
              <Loader2 className="h-3.5 w-3.5 animate-spin text-muted-foreground" />
            ) : (
              <Trash2 className="h-3.5 w-3.5 text-muted-foreground hover:text-destructive" />
            )}
          </button>
        </div>

        <p className="mb-4 line-clamp-2 min-h-[2.5rem] text-sm text-muted-foreground">
          {project.description || "暂无描述"}
        </p>

        <div className="flex items-center justify-between gap-2">
          <span
            className={cn(
              "shrink-0 rounded-lg border px-2.5 py-1 text-xs",
              "border-blue-500/20 bg-blue-500/10 text-blue-400"
            )}
          >
            进行中
          </span>

          <div className="flex min-w-0 items-center gap-2">
            <div onClick={(e) => e.stopPropagation()} className="min-w-0">
              <Select
                value={currentGroupValue}
                onValueChange={(value) =>
                  onMove(value === UNGROUPED_VALUE ? null : Number(value))
                }
                items={groupItems}
              >
                <SelectTrigger
                  size="sm"
                  className="max-w-[140px] text-xs text-muted-foreground"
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
            </div>
            <span className="flex shrink-0 items-center gap-1 text-xs text-muted-foreground">
              <Clock className="h-3 w-3" />
              {formatTime(project.updateTime)}
            </span>
          </div>
        </div>
      </div>
    </motion.div>
  );
}
