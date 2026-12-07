"use client";

import { useMemo, useState } from "react";
import {
  AlertTriangle,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  Info,
  Loader2,
  RefreshCw,
  Sparkles,
  XCircle,
} from "lucide-react";
import { Button } from "@/components/ui/button";
import { cn } from "@/lib/utils";
import type {
  CheckIssue,
  CheckReport,
  CheckSeverity,
  ShotCheck,
} from "@/lib/api/reference-reverse";

interface CheckReportPanelProps {
  report: CheckReport | null;
  checking: boolean;
  autofixing: boolean;
  /** 异步任务当前阶段，如「规则检查」「调用模型补全」；任务未开始时为空 */
  stage?: string | null;
  /** 异步任务进度 0-100，仅用于给用户时间预期 */
  progress?: number;
  /** 重新执行规则检查 */
  onRecheck: () => void;
  /** 调用模型自动补全 */
  onAutofix: () => void;
}

const SEVERITY_META: Record<
  CheckSeverity,
  { label: string; icon: typeof XCircle; className: string }
> = {
  error: {
    label: "阻塞",
    icon: XCircle,
    className: "text-destructive",
  },
  warn: {
    label: "警告",
    icon: AlertTriangle,
    className: "text-amber-600 dark:text-amber-500",
  },
  info: {
    label: "建议",
    icon: Info,
    className: "text-muted-foreground",
  },
};

/** 按严重级别统计单个镜头的问题数 */
function countBySeverity(issues: CheckIssue[]) {
  let error = 0;
  let warn = 0;
  for (const issue of issues) {
    if (issue.severity === "error") error += 1;
    else if (issue.severity === "warn") warn += 1;
  }
  return { error, warn };
}

export function CheckReportPanel({
  report,
  checking,
  autofixing,
  stage,
  progress = 0,
  onRecheck,
  onAutofix,
}: CheckReportPanelProps) {
  const [expanded, setExpanded] = useState<Set<string>>(new Set());

  const problemShots = useMemo<ShotCheck[]>(() => {
    if (!report?.shots) return [];
    return report.shots.filter((shot) => (shot.issues?.length ?? 0) > 0);
  }, [report]);

  const toggle = (key: string) => {
    setExpanded((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  };

  if (!report && !checking && !autofixing) {
    return null;
  }

  const hasBlocking = (report?.errorCount ?? 0) > 0;
  const allPass = report ? report.errorCount === 0 && report.warnCount === 0 : false;

  return (
    <section className="rounded-xl border border-border/30 bg-card/50 p-4 backdrop-blur-sm">
      {/* 顶部：结论 + 操作 */}
      <header className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex min-w-0 items-center gap-2">
          {checking ? (
            <>
              <Loader2 className="size-4 shrink-0 animate-spin text-muted-foreground" />
              <span className="text-sm text-muted-foreground">
                {stage?.trim() || "正在检查分镜完整性…"}
              </span>
            </>
          ) : autofixing ? (
            <>
              <Loader2 className="size-4 shrink-0 animate-spin text-muted-foreground" />
              <span className="text-sm text-muted-foreground">
                {stage?.trim() || "正在调用模型补全…"}
              </span>
            </>
          ) : hasBlocking ? (
            <>
              <XCircle className="size-4 shrink-0 text-destructive" />
              <span className="text-sm font-medium text-destructive">
                {report?.errorCount} 项阻塞问题，生成视频前必须修复
              </span>
            </>
          ) : allPass ? (
            <>
              <CheckCircle2 className="size-4 shrink-0 text-emerald-600 dark:text-emerald-500" />
              <span className="text-sm font-medium text-emerald-700 dark:text-emerald-400">
                全部 {report?.totalShots} 个镜头通过检查
              </span>
            </>
          ) : (
            <>
              <AlertTriangle className="size-4 shrink-0 text-amber-600 dark:text-amber-500" />
              <span className="text-sm font-medium text-amber-700 dark:text-amber-400">
                {report?.warnCount} 项警告，不阻塞但会影响成片质量
              </span>
            </>
          )}
        </div>

        <div className="flex shrink-0 items-center gap-2">
          <Button
            type="button"
            variant="ghost"
            size="sm"
            disabled={checking || autofixing}
            onClick={onRecheck}
          >
            <RefreshCw className={cn(checking && "animate-spin")} />
            重新检查
          </Button>
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={checking || autofixing || allPass}
            onClick={onAutofix}
          >
            {autofixing ? <Loader2 className="animate-spin" /> : <Sparkles />}
            {autofixing ? "补全中…" : "自动补全"}
          </Button>
        </div>
      </header>

      {/* 任务进度：补全要等模型返回，用阶段文案 + 细进度条给出时间预期 */}
      {checking || autofixing ? (
        <div className="mt-3 space-y-1.5">
          <div className="h-1 w-full overflow-hidden rounded-full bg-muted">
            <div
              className={cn(
                "h-full rounded-full bg-primary/70 transition-[width] duration-500 ease-out",
                progress <= 0 && "animate-pulse"
              )}
              style={{ width: `${Math.min(100, Math.max(progress, 8))}%` }}
            />
          </div>
          <p className="text-[11px] text-muted-foreground">
            任务在后台执行，关闭弹窗或切换页面都不会中断，可在右上角任务中心查看进度；补全逐镜头调用模型，通常 1–3 分钟
          </p>
        </div>
      ) : null}

      {/* 汇总数字 */}
      {report ? (
        <dl className="mt-3 grid grid-cols-4 gap-2 text-center">
          {[
            { label: "镜头", value: report.totalShots, tone: "text-foreground" },
            { label: "通过", value: report.passShots, tone: "text-emerald-600 dark:text-emerald-500" },
            { label: "阻塞", value: report.errorCount, tone: "text-destructive" },
            { label: "警告", value: report.warnCount, tone: "text-amber-600 dark:text-amber-500" },
          ].map((item) => (
            <div
              key={item.label}
              className="rounded-lg border border-border/20 bg-background/70 px-2 py-2"
            >
              <dt className="text-[11px] text-muted-foreground">{item.label}</dt>
              <dd className={cn("text-lg font-semibold tabular-nums", item.tone)}>
                {item.value}
              </dd>
            </div>
          ))}
        </dl>
      ) : null}

      {/* 全局问题 */}
      {report?.globalIssues?.length ? (
        <ul className="mt-3 space-y-1.5">
          {report.globalIssues.map((issue, i) => (
            <IssueRow key={`global-${i}`} issue={issue} />
          ))}
        </ul>
      ) : null}

      {/* 逐镜头问题 */}
      {problemShots.length > 0 ? (
        <div className="mt-3 space-y-1.5">
          {problemShots.map((shot) => {
            const key = `${shot.itemId ?? "new"}-${shot.shotNumber}`;
            const isOpen = expanded.has(key);
            const { error, warn } = countBySeverity(shot.issues);
            return (
              <div
                key={key}
                className="overflow-hidden rounded-lg border border-border/20 bg-background/70"
              >
                <button
                  type="button"
                  onClick={() => toggle(key)}
                  className="flex w-full items-center gap-2 px-3 py-2 text-left transition-colors hover:bg-muted/40"
                >
                  {isOpen ? (
                    <ChevronDown className="size-3.5 shrink-0 text-muted-foreground" />
                  ) : (
                    <ChevronRight className="size-3.5 shrink-0 text-muted-foreground" />
                  )}
                  <span className="shrink-0 text-xs font-medium tabular-nums">
                    镜 {shot.shotNumber}
                  </span>
                  <span className="min-w-0 flex-1 truncate text-xs text-muted-foreground">
                    {shot.summary || "（无画面描述）"}
                  </span>
                  <span className="flex shrink-0 items-center gap-2 text-[11px]">
                    {error > 0 ? (
                      <span className="text-destructive">阻塞 {error}</span>
                    ) : null}
                    {warn > 0 ? (
                      <span className="text-amber-600 dark:text-amber-500">警告 {warn}</span>
                    ) : null}
                  </span>
                </button>
                {isOpen ? (
                  <ul className="space-y-1.5 border-t border-border/20 px-3 py-2">
                    {shot.issues.map((issue, i) => (
                      <IssueRow key={`${key}-${i}`} issue={issue} />
                    ))}
                  </ul>
                ) : null}
              </div>
            );
          })}
        </div>
      ) : null}

      {report && !hasBlocking && problemShots.length === 0 && report.globalIssues?.length === 0 ? (
        <p className="mt-3 text-xs text-muted-foreground">
          必填项、台词与规范校验全部通过，可直接写入分镜并生成视频。
        </p>
      ) : null}
    </section>
  );
}

function IssueRow({ issue }: { issue: CheckIssue }) {
  const meta = SEVERITY_META[issue.severity] ?? SEVERITY_META.info;
  const Icon = meta.icon;
  return (
    <li className="flex items-start gap-2 text-xs">
      <Icon className={cn("mt-0.5 size-3.5 shrink-0", meta.className)} />
      <div className="min-w-0 flex-1">
        <p className="break-words text-foreground">
          <span className="text-muted-foreground">{issue.label}：</span>
          {issue.message}
        </p>
        {issue.suggestion ? (
          <p className="mt-0.5 break-words text-muted-foreground">{issue.suggestion}</p>
        ) : null}
      </div>
    </li>
  );
}
