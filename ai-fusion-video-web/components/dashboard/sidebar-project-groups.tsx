"use client";

import { useMemo, useState } from "react";
import { usePathname, useRouter, useSearchParams } from "next/navigation";
import { ChevronRight, Folder, FolderOpen, Pencil, Plus, Trash2 } from "lucide-react";
import { cn } from "@/lib/utils";
import { Button } from "@/components/ui/button";
import { useConfirm } from "@/components/ui/confirm-dialog";
import { toastApiError } from "@/lib/api/toast-api-error";
import type { ProjectGroupNode } from "@/lib/api/project-group";
import { useProjectGroupStore } from "@/lib/store/project-group-store";
import {
  PROJECT_GROUP_QUERY_KEY,
  UNGROUPED_SELECTION,
  projectsHref,
} from "@/lib/project-group-selection";
import { ProjectGroupDialog } from "./project-group-dialog";

interface TreeNode extends ProjectGroupNode {
  children: TreeNode[];
}

/** 按 parentId 组装成树；父节点不可见的孤儿节点提升为顶层，避免数据消失。 */
function buildTree(groups: ProjectGroupNode[]): TreeNode[] {
  const nodes = new Map<number, TreeNode>();
  groups.forEach((group) => nodes.set(group.id, { ...group, children: [] }));
  const roots: TreeNode[] = [];
  nodes.forEach((node) => {
    const parent = node.parentId === null ? null : nodes.get(node.parentId);
    if (parent) parent.children.push(node);
    else roots.push(node);
  });
  const sortNodes = (list: TreeNode[]) => {
    list.sort((a, b) => a.sortOrder - b.sortOrder || a.id - b.id);
    list.forEach((node) => sortNodes(node.children));
  };
  sortNodes(roots);
  return roots;
}

interface SidebarProjectGroupsProps {
  /** 侧边栏收起时只显示图标，分组树没有空间，直接隐藏 */
  collapsed?: boolean;
  onNavigate?: () => void;
}

/**
 * 侧边栏里的项目分组树。
 * <p>
 * 「项目列表」是模块入口，这里只补「未分组」和各层分组：点节点等于给项目页带上
 * `?group=` 参数，所以它既是导航也是筛选，不再有第二棵并排的树。
 * 分组的新建、重命名、删除都在节点上完成。
 */
export function SidebarProjectGroups({ collapsed, onNavigate }: SidebarProjectGroupsProps) {
  const router = useRouter();
  const pathname = usePathname();
  const searchParams = useSearchParams();
  const { confirm } = useConfirm();

  const groups = useProjectGroupStore((state) => state.groups);
  const overview = useProjectGroupStore((state) => state.overview);
  const removeGroup = useProjectGroupStore((state) => state.remove);

  const [collapsedNodes, setCollapsedNodes] = useState<Record<number, boolean>>({});
  const [dialog, setDialog] = useState<{
    open: boolean;
    group: ProjectGroupNode | null;
    parentId: number | null;
  }>({ open: false, group: null, parentId: null });

  const tree = useMemo(() => buildTree(groups), [groups]);
  const currentGroup = pathname === "/projects" ? searchParams.get(PROJECT_GROUP_QUERY_KEY) : null;

  if (collapsed) return null;

  const toggle = (id: number) =>
    setCollapsedNodes((current) => ({ ...current, [id]: !current[id] }));

  const go = (selection: string) => {
    router.push(projectsHref(selection));
    onNavigate?.();
  };

  const handleDelete = async (group: ProjectGroupNode) => {
    // 非空分组的删除一定会被后端拒绝，先讲清前置条件，不发无效请求
    if (group.totalProjectCount > 0) {
      await confirm({
        title: "无法删除分组",
        description: `「${group.name}」下还有 ${group.totalProjectCount} 个项目，请先把项目移动到其他分组或未分组。`,
        confirmText: "知道了",
      });
      return;
    }
    const ok = await confirm({
      title: "删除分组",
      description: `确定删除分组「${group.name}」吗？该分组下没有项目。`,
      variant: "destructive",
      confirmText: "确定删除",
    });
    if (!ok) return;
    try {
      await removeGroup(group.id);
      if (currentGroup === String(group.id)) go("all");
    } catch (err) {
      toastApiError(err, "删除分组失败");
    }
  };

  const renderNode = (node: TreeNode, depth: number) => {
    const active = currentGroup === String(node.id);
    const hasChildren = node.children.length > 0;
    const isCollapsed = collapsedNodes[node.id] === true;
    return (
      <li key={node.id}>
        <div
          className={cn(
            "group/row flex items-center gap-1 rounded-xl pr-1 transition-colors",
            active ? "bg-foreground/6 font-medium text-foreground" : "hover:bg-foreground/3"
          )}
          style={{ paddingLeft: `${depth * 12 + 6}px` }}
        >
          <button
            type="button"
            onClick={() => hasChildren && toggle(node.id)}
            aria-label={isCollapsed ? "展开子分组" : "收起子分组"}
            className={cn(
              "flex size-4 shrink-0 items-center justify-center rounded text-muted-foreground",
              !hasChildren && "pointer-events-none opacity-0"
            )}
          >
            <ChevronRight
              className={cn("size-3.5 transition-transform", !isCollapsed && "rotate-90")}
            />
          </button>
          <button
            type="button"
            onClick={() => go(String(node.id))}
            title={node.name}
            className="flex min-w-0 flex-1 items-center gap-2 py-2 text-left text-sm"
          >
            {isCollapsed && hasChildren ? (
              <Folder className="size-4 shrink-0 text-amber-400" />
            ) : (
              <FolderOpen className="size-4 shrink-0 text-amber-400" />
            )}
            <span className="min-w-0 flex-1 truncate">{node.name}</span>
            <span className="shrink-0 text-[11px] tabular-nums text-muted-foreground">
              {node.totalProjectCount}
            </span>
          </button>
          <div className="flex shrink-0 items-center opacity-0 transition-opacity group-hover/row:opacity-100 focus-within:opacity-100">
            <Button
              type="button"
              variant="ghost"
              size="icon-xs"
              title="新建子分组"
              aria-label="新建子分组"
              onClick={() => setDialog({ open: true, group: null, parentId: node.id })}
            >
              <Plus />
            </Button>
            <Button
              type="button"
              variant="ghost"
              size="icon-xs"
              title="重命名"
              aria-label="重命名分组"
              onClick={() => setDialog({ open: true, group: node, parentId: node.parentId })}
            >
              <Pencil />
            </Button>
            <Button
              type="button"
              variant="ghost"
              size="icon-xs"
              title="删除分组"
              aria-label="删除分组"
              onClick={() => void handleDelete(node)}
            >
              <Trash2 />
            </Button>
          </div>
        </div>
        {hasChildren && !isCollapsed ? (
          <ul>{node.children.map((child) => renderNode(child, depth + 1))}</ul>
        ) : null}
      </li>
    );
  };

  return (
    <div className="mt-2">
      <div className="flex items-center justify-between px-3 pb-1 pt-2">
        <span className="text-[11px] font-medium uppercase tracking-wider text-muted-foreground">
          分组
        </span>
        <Button
          type="button"
          variant="ghost"
          size="icon-xs"
          title="新建顶层分组"
          aria-label="新建顶层分组"
          onClick={() => setDialog({ open: true, group: null, parentId: null })}
        >
          <Plus />
        </Button>
      </div>

      <ul className="space-y-0.5">
        {tree.map((node) => renderNode(node, 0))}
        <li>
          <button
            type="button"
            onClick={() => go(UNGROUPED_SELECTION)}
            className={cn(
              "flex w-full items-center gap-2 rounded-xl px-3 py-2 text-left text-sm transition-colors",
              currentGroup === UNGROUPED_SELECTION
                ? "bg-foreground/6 font-medium text-foreground"
                : "text-muted-foreground hover:bg-foreground/3 hover:text-foreground"
            )}
          >
            <Folder className="size-4 shrink-0" />
            <span className="min-w-0 flex-1 truncate">未分组</span>
            <span className="shrink-0 text-[11px] tabular-nums">{overview.ungroupedCount}</span>
          </button>
        </li>
      </ul>

      {tree.length === 0 && overview.totalCount === 0 && (
        <p className="px-3 pt-1 text-[11px] leading-relaxed text-muted-foreground/70">
          还没有项目，建好后用左侧「+」按品类分组
        </p>
      )}

      <ProjectGroupDialog
        open={dialog.open}
        group={dialog.group}
        parentId={dialog.parentId}
        parentName={
          dialog.parentId === null
            ? undefined
            : groups.find((group) => group.id === dialog.parentId)?.name
        }
        onClose={() => setDialog({ open: false, group: null, parentId: null })}
      />
    </div>
  );
}
