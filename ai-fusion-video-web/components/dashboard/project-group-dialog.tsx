"use client";

import { useEffect, useState } from "react";
import { Loader2 } from "lucide-react";
import { Button } from "@/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
import { toastApiError } from "@/lib/api/toast-api-error";
import type { ProjectGroupNode } from "@/lib/api/project-group";
import { useProjectGroupStore } from "@/lib/store/project-group-store";

interface ProjectGroupDialogProps {
  open: boolean;
  /** 编辑已有分组；为 null 表示新建 */
  group: ProjectGroupNode | null;
  /** 新建时的父分组；null 表示顶层 */
  parentId: number | null;
  /** 父分组名称，用于文案 */
  parentName?: string;
  onClose: () => void;
}

/**
 * 新建 / 重命名项目分组。
 * <p>
 * 分组名称完全自定义，仅要求非空；层级通过树上的「新建子分组」表达，不在这里选上级。
 * 保存后由分组仓库统一刷新，侧边栏与项目卡片会一起更新。
 */
export function ProjectGroupDialog({
  open,
  group,
  parentId,
  parentName,
  onClose,
}: ProjectGroupDialogProps) {
  const [name, setName] = useState("");
  const [saving, setSaving] = useState(false);
  const createGroup = useProjectGroupStore((state) => state.create);
  const updateGroup = useProjectGroupStore((state) => state.update);

  useEffect(() => {
    if (!open) return;
    setName(group?.name ?? "");
  }, [open, group]);

  const editing = group !== null;

  const handleSubmit = async () => {
    const trimmed = name.trim();
    if (!trimmed) return;
    setSaving(true);
    try {
      if (editing) {
        await updateGroup({
          id: group.id,
          name: trimmed,
          parentId: group.parentId,
          description: group.description,
          sortOrder: group.sortOrder,
        });
      } else {
        await createGroup({ name: trimmed, parentId });
      }
      onClose();
    } catch (err) {
      toastApiError(err, editing ? "重命名分组失败" : "新建分组失败");
    } finally {
      setSaving(false);
    }
  };

  return (
    <Dialog open={open} onOpenChange={(next) => !next && onClose()}>
      <DialogContent className="sm:max-w-[420px]">
        <DialogHeader>
          <DialogTitle>{editing ? "重命名分组" : "新建分组"}</DialogTitle>
          <DialogDescription>
            {editing
              ? "分组名称自定义，改名不会影响组内项目"
              : parentName
                ? `将在「${parentName}」下创建子分组`
                : "创建一个顶层分组，用来归类同一品类或系列的视频"}
          </DialogDescription>
        </DialogHeader>

        <div className="space-y-1.5">
          <label className="text-xs font-medium text-muted-foreground">分组名称</label>
          <Input
            value={name}
            onChange={(e) => setName(e.target.value)}
            placeholder="例如：牧鲜典益生菌"
            autoFocus
            onKeyDown={(e) => {
              if (e.key === "Enter") void handleSubmit();
            }}
          />
        </div>

        <DialogFooter>
          <Button type="button" variant="outline" onClick={onClose}>
            取消
          </Button>
          <Button type="button" onClick={() => void handleSubmit()} disabled={saving || !name.trim()}>
            {saving ? <Loader2 className="animate-spin" /> : null}
            {editing ? "保存" : "创建"}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
