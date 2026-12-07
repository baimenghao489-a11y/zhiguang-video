"use client";

import { useCallback, useEffect, useMemo, useState } from "react";
import { useRouter, useSearchParams } from "next/navigation";
import { Clapperboard, Loader2, Plus, Search } from "lucide-react";
import { motion } from "framer-motion";
import { cn } from "@/lib/utils";
import { Button } from "@/components/ui/button";
import { useConfirm } from "@/components/ui/confirm-dialog";
import { toastApiError } from "@/lib/api/toast-api-error";
import { projectApi, type Project } from "@/lib/api/project";
import type { ProjectGroupNode } from "@/lib/api/project-group";
import { useProjectGroupStore } from "@/lib/store/project-group-store";
import {
  PROJECT_GROUP_QUERY_KEY,
  UNGROUPED_SELECTION,
  parseGroupSelection,
  type ProjectGroupSelection,
} from "@/lib/project-group-selection";
import { CreateProjectDialog } from "@/components/dashboard/create-project-dialog";
import { MainContentFrame } from "@/components/dashboard/main-content-frame";
import { ProjectCard } from "./_components/project-card";

const containerVariants = {
  hidden: { opacity: 0 },
  visible: {
    opacity: 1,
    transition: { staggerChildren: 0.08, delayChildren: 0.1 },
  },
};

const itemVariants = {
  hidden: { opacity: 0, y: 20 },
  visible: {
    opacity: 1,
    y: 0,
    transition: {
      duration: 0.5,
      ease: [0.25, 0.46, 0.45, 0.94] as [number, number, number, number],
    },
  },
};

/** 收集某个分组及其所有子孙分组的 id，用于按分组过滤项目 */
function collectGroupIds(groups: ProjectGroupNode[], rootId: number): Set<number> {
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

/**
 * 项目管理页。
 * <p>
 * 分组树在全局侧边栏，选中态通过 `?group=` 传给本页：本页只负责把项目卡片
 * 按当前分组过滤出来，不再自带一棵并排的树。
 */
export default function ProjectsPage() {
  const router = useRouter();
  const searchParams = useSearchParams();
  const { confirm } = useConfirm();

  const groups = useProjectGroupStore((state) => state.groups);
  const groupsLoaded = useProjectGroupStore((state) => state.version > 0);
  const loadGroups = useProjectGroupStore((state) => state.fetch);
  const moveProject = useProjectGroupStore((state) => state.moveProject);

  const [projects, setProjects] = useState<Project[]>([]);
  const [loading, setLoading] = useState(true);
  const [search, setSearch] = useState("");
  const [showCreate, setShowCreate] = useState(false);
  const [deletingId, setDeletingId] = useState<number | null>(null);

  const requested = parseGroupSelection(searchParams.get(PROJECT_GROUP_QUERY_KEY));

  /** 分组被删除或链接过期时回落到「全部」，避免停在一个永远为空的分组 */
  const selection: ProjectGroupSelection = useMemo(() => {
    if (requested === "all" || requested === UNGROUPED_SELECTION) return requested;
    if (!groupsLoaded) return requested;
    return groups.some((group) => String(group.id) === requested) ? requested : "all";
  }, [requested, groups, groupsLoaded]);

  const loadProjects = useCallback(async () => {
    try {
      const list = await projectApi.list();
      setProjects(list);
    } catch (err) {
      console.error("获取项目列表失败:", err);
      toastApiError(err, "获取项目列表失败");
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    setLoading(true);
    void loadProjects();
    // 分组一般已由侧边栏加载过，这里只补首次进入的情况
    loadGroups().catch((err) => toastApiError(err, "加载分组失败"));
  }, [loadProjects, loadGroups]);

  // 地址栏还留着已失效的分组时，重写回「全部」，让侧边栏高亮与内容一致
  useEffect(() => {
    if (!groupsLoaded) return;
    if (requested !== "all" && selection === "all") {
      router.replace("/projects");
    }
  }, [groupsLoaded, requested, selection, router]);

  /** 当前分组（含子孙）下的项目 */
  const scopedProjects = useMemo(() => {
    if (selection === "all") return projects;
    if (selection === UNGROUPED_SELECTION) {
      return projects.filter((project) => project.groupId === null);
    }
    const ids = collectGroupIds(groups, Number(selection));
    return projects.filter((project) => project.groupId !== null && ids.has(project.groupId));
  }, [projects, groups, selection]);

  const filtered = scopedProjects.filter(
    (project) =>
      project.name.toLowerCase().includes(search.toLowerCase()) ||
      project.description?.toLowerCase().includes(search.toLowerCase())
  );

  const selectionLabel = useMemo(() => {
    if (selection === "all") return "全部项目";
    if (selection === UNGROUPED_SELECTION) return "未分组";
    return groups.find((group) => String(group.id) === selection)?.name ?? "分组";
  }, [selection, groups]);

  const selectedGroup =
    selection !== "all" && selection !== UNGROUPED_SELECTION
      ? groups.find((group) => String(group.id) === selection) ?? null
      : null;

  const defaultGroupId = selectedGroup?.id ?? null;

  const handleDelete = async (project: Project) => {
    const ok = await confirm({
      title: "删除项目",
      description: "确定要删除该项目吗？此操作不可撤销，相关的剧本、分镜与资产数据将被永久移除。",
      variant: "destructive",
      confirmText: "确定删除",
    });
    if (!ok) return;
    setDeletingId(project.id);
    try {
      await projectApi.delete(project.id);
      await Promise.all([loadProjects(), loadGroups(true)]);
    } catch (err) {
      console.error("删除项目失败:", err);
      toastApiError(err, "删除项目失败");
    } finally {
      setDeletingId(null);
    }
  };

  const handleMove = async (projectId: number, groupId: number | null) => {
    try {
      await moveProject(projectId, groupId);
      await loadProjects();
    } catch (err) {
      toastApiError(err, "移动项目失败");
    }
  };

  const handleProjectCreated = () => {
    void loadProjects();
    void loadGroups(true);
  };

  return (
    <MainContentFrame>
      <motion.div
        className="max-w-[1200px]"
        variants={containerVariants}
        initial="hidden"
        animate="visible"
      >
        <motion.div variants={itemVariants} className="mb-6 flex items-center justify-between">
          <div>
            <h1 className="text-3xl font-bold tracking-tight">项目管理</h1>
            <p className="mt-1 text-muted-foreground">
              按分组归类视频，分组名称与层级都可以在左侧自定义
            </p>
          </div>
          <div className="flex items-center gap-2">
            <Button variant="outline" onClick={() => router.push("/studio")}>
              <Clapperboard />
              从参考视频复刻
            </Button>
            <Button onClick={() => setShowCreate(true)}>
              <Plus />
              新建项目
            </Button>
          </div>
        </motion.div>

        <motion.div variants={itemVariants} className="mb-4 flex items-center gap-3">
          <div
            className={cn(
              "flex flex-1 items-center gap-3 rounded-xl px-4 py-3",
              "border border-border/30 bg-card/50 backdrop-blur-sm",
              "transition-[border-color,box-shadow] duration-150 focus-within:border-ring focus-within:ring-[3px] focus-within:ring-ring/50 motion-reduce:transition-none"
            )}
          >
            <Search className="h-4 w-4 text-muted-foreground" />
            <input
              type="text"
              value={search}
              onChange={(e) => setSearch(e.target.value)}
              placeholder={`在「${selectionLabel}」中搜索项目名称或描述...`}
              className="flex-1 bg-transparent text-sm outline-none placeholder:text-muted-foreground/60"
            />
          </div>
        </motion.div>

        {loading ? (
          <motion.div variants={itemVariants} className="flex items-center justify-center py-20">
            <Loader2 className="h-6 w-6 animate-spin text-muted-foreground" />
            <span className="ml-2 text-sm text-muted-foreground">加载中...</span>
          </motion.div>
        ) : filtered.length === 0 ? (
          <motion.div variants={itemVariants} className="mt-2">
            <div
              onClick={() => setShowCreate(true)}
              className={cn(
                "flex cursor-pointer flex-col items-center justify-center rounded-xl border border-dashed border-border/40 p-16 text-center",
                "bg-card/20 transition-colors hover:border-border/60"
              )}
            >
              <div className="mb-4 flex h-14 w-14 items-center justify-center rounded-xl bg-blue-500/10">
                <Plus className="h-7 w-7 text-blue-400" />
              </div>
              <p className="text-sm text-muted-foreground">
                {projects.length === 0
                  ? "还没有项目，点击创建第一个视频"
                  : selection === "all"
                    ? "没有找到匹配的项目"
                    : `「${selectionLabel}」下还没有项目，点击创建一个`}
              </p>
            </div>
          </motion.div>
        ) : (
          <motion.div
            variants={itemVariants}
            className="grid grid-cols-1 gap-5 md:grid-cols-2 xl:grid-cols-3"
          >
            {filtered.map((project, idx) => (
              <ProjectCard
                key={project.id}
                project={project}
                index={idx}
                groups={groups}
                deleting={deletingId === project.id}
                onOpen={() => router.push(`/projects/${project.id}`)}
                onDelete={() => void handleDelete(project)}
                onMove={(groupId) => void handleMove(project.id, groupId)}
              />
            ))}
          </motion.div>
        )}
      </motion.div>

      <CreateProjectDialog
        open={showCreate}
        groupId={defaultGroupId}
        onClose={() => setShowCreate(false)}
        onCreated={handleProjectCreated}
      />

    </MainContentFrame>
  );
}
