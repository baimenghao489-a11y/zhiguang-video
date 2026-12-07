"use client";

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { AlertTriangle, Loader2 } from "lucide-react";
import { toast } from "sonner";
import { Button } from "@/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import { aiModelApi, type AiModel } from "@/lib/api/ai-model";
import { reverseVideoApi } from "@/lib/api/reference-reverse";
import { attachStoryboardTask, useStoryboardTask } from "@/lib/hooks/use-storyboard-task";
import { CheckReportPanel } from "@/components/dashboard/reverse-video/check-report-panel";

interface StoryboardCheckDialogProps {
  open: boolean;
  storyboardId: number | null;
  /** 来源项目，用于在任务中心展示与定位 */
  projectId: number;
  onClose: () => void;
  /** 自动补全写回数据库后触发，用于刷新分镜表 */
  onFixed: () => void;
}

/**
 * 分镜完整性检查弹窗。
 * <p>
 * 面向已落库的分镜：打开即提交检查任务，问题按镜头展开，
 * 可一键提交补全任务（会调用模型，耗时数分钟）。
 * <p>
 * 两个动作都走后端异步任务，且轮询在全局任务仓库里跑：关掉弹窗任务照常继续，
 * 右上角任务中心能看到阶段与最终结论；重新打开弹窗会挂回同一任务而不是重复提交。
 */
export function StoryboardCheckDialog({
  open,
  storyboardId,
  projectId,
  onClose,
  onFixed,
}: StoryboardCheckDialogProps) {
  const scope = `storyboard:${storyboardId ?? "none"}`;
  const [models, setModels] = useState<AiModel[]>([]);
  const [error, setError] = useState("");
  const task = useStoryboardTask(scope);

  /** 报告以任务记录为准：关掉弹窗再打开也能看到上一次的检查结果 */
  const report = task.task?.report ?? null;

  /** 补全需要一个对话模型；与反推一致，默认取第一个启用的对话模型 */
  const chatModelId = useMemo(
    () => models.find((m) => m.modelType === 1 && m.status === 1)?.id ?? null,
    [models]
  );

  const taskRunning = task.running;
  const taskStage = task.task?.stage ?? null;
  const taskProgress = task.task?.progress ?? 0;
  const checking = taskRunning && task.task?.kind !== "autofix";
  const autofixing = taskRunning && task.task?.kind === "autofix";

  /** 轮询到的错误同步到弹窗内的错误条 */
  useEffect(() => {
    if (task.error) setError(task.error);
  }, [task.error]);

  /**
   * 补全成功即刷新分镜表。
   * <p>
   * 以任务记录为准而不是 await 的返回：弹窗关掉再打开时任务可能已经补完，
   * 那时没人 await，表格却仍需要刷新。
   */
  const fixedRef = useRef<string | null>(null);
  useEffect(() => {
    const record = task.task;
    if (!record || record.kind !== "autofix" || record.status !== "succeeded") return;
    if (fixedRef.current === record.key) return;
    fixedRef.current = record.key;
    onFixed();
  }, [task.task, onFixed]);

  /** 记录已提交过的分镜，避免同一分镜在弹窗内重复提交 */
  const checkedRef = useRef<number | null>(null);

  const runCheck = useCallback(
    async (id: number) => {
      setError("");
      await task.run({
        kind: "check",
        storyboardId: id,
        projectId,
        label: `分镜完整性检查 · 分镜 ${id}`,
        submit: () => reverseVideoApi.submitCheckTask({ storyboardId: id }),
      });
    },
    [task, projectId]
  );

  useEffect(() => {
    if (!open || !storyboardId) {
      checkedRef.current = null;
      return;
    }
    if (checkedRef.current === storyboardId) return;
    checkedRef.current = storyboardId;

    aiModelApi
      .listByType(1)
      .then(setModels)
      .catch(() => setModels([]));

    // 已有该分镜的检查/补全任务（在跑，或几分钟内刚结束）：挂上去直接看结果，不重复提交
    if (attachStoryboardTask(scope, storyboardId)) return;
    void runCheck(storyboardId);
    // runCheck 依赖 task 对象，每次渲染都是新的，这里只按分镜变化触发
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, storyboardId]);

  /** 关闭只解除订阅，任务继续在后台跑并更新任务中心 */
  const handleClose = useCallback(() => {
    task.detach();
    setError("");
    onClose();
  }, [task, onClose]);

  const handleRecheck = () => {
    if (!storyboardId) return;
    checkedRef.current = storyboardId;
    void runCheck(storyboardId);
  };

  const handleAutofix = async () => {
    if (!storyboardId) return;
    if (!chatModelId) {
      setError("没有可用的对话模型，请先在设置里启用一个");
      return;
    }
    setError("");
    const record = await task.run({
      kind: "autofix",
      storyboardId,
      projectId,
      label: `分镜自动补全 · 分镜 ${storyboardId}`,
      submit: () =>
        reverseVideoApi.submitAutofixTask({
          modelId: chatModelId,
          storyboardId,
        }),
    });
    if (!record?.autofix) return;
    toast.success(record.autofix.notes?.trim() || "已补全缺失项");
  };

  return (
    <Dialog open={open} onOpenChange={(next) => !next && handleClose()}>
      <DialogContent className="max-h-[calc(100vh-2rem)] flex flex-col overflow-hidden sm:max-w-[860px]">
        <DialogHeader className="shrink-0">
          <DialogTitle>分镜完整性检查</DialogTitle>
          <DialogDescription>
            按提示词规范逐镜头核对必填项、台词与运镜光影。台词没写进提示词会导致人物不说话，缺必填项则无法生成
          </DialogDescription>
        </DialogHeader>

        <div className="min-h-0 flex-1 overflow-y-auto py-2">
          {/* 没有报告也没有错误，说明任务还在路上：给出阶段文案而不是空白 */}
          {!report && !error ? (
            <div className="flex items-center justify-center gap-2 py-10 text-sm text-muted-foreground">
              <Loader2 className="size-4 animate-spin" />
              {taskStage?.trim() || "正在提交检查任务…"}
            </div>
          ) : (
            <CheckReportPanel
              report={report}
              checking={checking}
              autofixing={autofixing}
              stage={taskStage}
              progress={taskProgress}
              onRecheck={handleRecheck}
              onAutofix={() => void handleAutofix()}
            />
          )}

          {error ? (
            <div className="mt-3 flex items-start gap-2 rounded-xl border border-destructive/20 bg-destructive/5 px-3 py-2 text-xs text-destructive">
              <AlertTriangle className="mt-0.5 size-3.5 shrink-0" />
              <span className="min-w-0 flex-1 break-words">{error}</span>
            </div>
          ) : null}
        </div>

        <DialogFooter className="shrink-0">
          <p className="mr-auto text-[11px] text-muted-foreground">
            任务在后台执行，关闭弹窗不会中断，可在右上角任务中心查看进度
          </p>
          <Button type="button" variant="outline" onClick={handleClose}>
            关闭
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
