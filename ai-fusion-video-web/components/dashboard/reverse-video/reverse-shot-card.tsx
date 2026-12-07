"use client";

import { ChevronDown, Clock3, Lock } from "lucide-react";
import { cn } from "@/lib/utils";
import type { ReverseShot } from "@/lib/api/reference-reverse";

const SHOT_TYPES = ["远景", "全景", "中景", "近景", "特写"];

interface ReverseShotCardProps {
  shot: ReverseShot;
  index: number;
  expanded: boolean;
  onToggle: () => void;
  onChange: (patch: Partial<ReverseShot>) => void;
  /** 只读：反推结果已写入项目，弹窗里只用于核对，修改去分镜页 */
  readOnly?: boolean;
}

function formatRange(shot: ReverseShot) {
  if (shot.startSec === null && shot.endSec === null) return "时长未知";
  const start = shot.startSec ?? 0;
  const end = shot.endSec ?? 0;
  return `${start.toFixed(1)}s – ${end.toFixed(1)}s`;
}

/**
 * 单条反推镜头卡。
 * <p>
 * 只暴露会影响提示词质量的字段，其余字段保留在数据里随写入一起提交。
 * 只读态用于「反推结果已自动写入项目」后的核对：字段禁用但内容可完整展开查看。
 */
export function ReverseShotCard({
  shot,
  index,
  expanded,
  onToggle,
  onChange,
  readOnly = false,
}: ReverseShotCardProps) {
  const promptLength = shot.videoPrompt?.length ?? 0;
  const overLength = promptLength > 200;
  const fieldClass =
    "w-full rounded-lg border border-border/30 bg-background/70 px-3 py-2 text-sm focus:border-primary/50 focus:outline-none focus:ring-2 focus:ring-primary/20 disabled:cursor-default disabled:opacity-75";

  return (
    <div
      className={cn(
        "rounded-xl border transition-colors",
        expanded
          ? "border-border/50 bg-card/70"
          : "border-border/30 bg-card/40 hover:border-border/50"
      )}
    >
      <button
        type="button"
        onClick={onToggle}
        aria-expanded={expanded}
        className="flex w-full items-start gap-3 p-3 text-left"
      >
        <span className="mt-0.5 inline-flex h-6 min-w-6 items-center justify-center rounded-lg bg-muted/60 px-1.5 text-xs font-semibold tabular-nums">
          {index + 1}
        </span>
        <div className="min-w-0 flex-1 space-y-1">
          <p className="line-clamp-2 text-sm leading-relaxed">{shot.content}</p>
          <div className="flex flex-wrap items-center gap-2 text-[11px] text-muted-foreground">
            <span className="inline-flex items-center gap-1">
              <Clock3 className="h-3 w-3" />
              {formatRange(shot)}
            </span>
            {shot.shotType && (
              <span className="rounded-md bg-muted/60 px-1.5 py-0.5">{shot.shotType}</span>
            )}
            {shot.cameraMovement && (
              <span className="rounded-md bg-muted/60 px-1.5 py-0.5">{shot.cameraMovement}</span>
            )}
            {shot.sellingPoint && (
              <span className="rounded-md bg-primary/10 px-1.5 py-0.5 text-primary">
                {shot.sellingPoint}
              </span>
            )}
            {readOnly && (
              <span className="inline-flex items-center gap-1 rounded-md bg-muted/60 px-1.5 py-0.5">
                <Lock className="h-2.5 w-2.5" />
                已写入
              </span>
            )}
          </div>
        </div>
        <ChevronDown
          className={cn(
            "mt-1 h-4 w-4 shrink-0 text-muted-foreground transition-transform",
            expanded && "rotate-180"
          )}
        />
      </button>

      {expanded && (
        <div className="space-y-3 border-t border-border/20 p-3">
          <div className="space-y-1.5">
            <label className="text-xs font-medium text-muted-foreground">画面内容</label>
            <textarea
              value={shot.content ?? ""}
              disabled={readOnly}
              onChange={(e) => onChange({ content: e.target.value })}
              rows={2}
              className={cn(fieldClass, "resize-y")}
            />
          </div>

          <div className="grid grid-cols-2 gap-3">
            <div className="space-y-1.5">
              <label className="text-xs font-medium text-muted-foreground">景别</label>
              <div className="flex flex-wrap gap-1">
                {SHOT_TYPES.map((type) => (
                  <button
                    key={type}
                    type="button"
                    disabled={readOnly}
                    onClick={() => onChange({ shotType: type })}
                    className={cn(
                      "rounded-md px-2 py-1 text-xs transition-colors disabled:cursor-default",
                      shot.shotType === type
                        ? "bg-primary text-primary-foreground"
                        : "bg-muted/50 text-muted-foreground hover:bg-muted",
                      readOnly && shot.shotType !== type && "opacity-50"
                    )}
                  >
                    {type}
                  </button>
                ))}
              </div>
            </div>
            <div className="space-y-1.5">
              <label className="text-xs font-medium text-muted-foreground">卖点</label>
              <input
                type="text"
                value={shot.sellingPoint ?? ""}
                disabled={readOnly}
                onChange={(e) => onChange({ sellingPoint: e.target.value })}
                placeholder="如：黄金3秒钩子"
                className={fieldClass}
              />
            </div>
          </div>

          <div className="space-y-1.5">
            <div className="flex items-center justify-between">
              <label className="text-xs font-medium text-muted-foreground">视频提示词</label>
              <span
                className={cn(
                  "text-[11px] tabular-nums",
                  overLength ? "text-destructive" : "text-muted-foreground"
                )}
              >
                {promptLength} / 200
              </span>
            </div>
            <textarea
              value={shot.videoPrompt ?? ""}
              disabled={readOnly}
              onChange={(e) => onChange({ videoPrompt: e.target.value })}
              rows={5}
              className={cn(fieldClass, "resize-y leading-relaxed")}
            />
          </div>

          <div className="grid grid-cols-2 gap-3">
            <div className="space-y-1.5">
              <label className="text-xs font-medium text-muted-foreground">台词</label>
              <textarea
                value={shot.dialogue ?? ""}
                disabled={readOnly}
                onChange={(e) => onChange({ dialogue: e.target.value })}
                rows={2}
                placeholder="角色：台词"
                className={cn(fieldClass, "resize-y")}
              />
            </div>
            <div className="space-y-1.5">
              <label className="text-xs font-medium text-muted-foreground">画面字幕</label>
              <textarea
                value={shot.onScreenText ?? ""}
                disabled={readOnly}
                onChange={(e) => onChange({ onScreenText: e.target.value })}
                rows={2}
                className={cn(fieldClass, "resize-y")}
              />
            </div>
          </div>

          <div className="grid grid-cols-2 gap-3">
            <div className="space-y-1.5">
              <label className="text-xs font-medium text-muted-foreground">焦距</label>
              <input
                type="text"
                value={shot.focalLength ?? ""}
                disabled={readOnly}
                onChange={(e) => onChange({ focalLength: e.target.value })}
                placeholder="如 35mm / 50mm"
                className={fieldClass}
              />
            </div>
            <div className="space-y-1.5">
              <label className="text-xs font-medium text-muted-foreground">机位器材</label>
              <input
                type="text"
                value={shot.cameraEquipment ?? ""}
                disabled={readOnly}
                onChange={(e) => onChange({ cameraEquipment: e.target.value })}
                placeholder="如 三脚架 / 手持"
                className={fieldClass}
              />
            </div>
          </div>

          <div className="space-y-1.5">
            <label className="text-xs font-medium text-muted-foreground">声音描述</label>
            <textarea
              value={shot.sound ?? ""}
              disabled={readOnly}
              onChange={(e) => onChange({ sound: e.target.value })}
              rows={2}
              placeholder="人声的音色、语气、语速 + 环境音；有台词时必填，否则生成出来只有环境音"
              className={cn(fieldClass, "resize-y")}
            />
          </div>

          <div className="space-y-1.5">
            <label className="text-xs font-medium text-muted-foreground">负面提示词</label>
            <textarea
              value={shot.negativePrompt ?? ""}
              disabled={readOnly}
              onChange={(e) => onChange({ negativePrompt: e.target.value })}
              rows={2}
              className={cn(fieldClass, "resize-y")}
            />
          </div>
        </div>
      )}
    </div>
  );
}
