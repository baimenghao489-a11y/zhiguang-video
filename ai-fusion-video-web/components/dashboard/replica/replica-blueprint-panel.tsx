"use client";

import { useState } from "react";
import { ChevronDown, Film } from "lucide-react";
import { cn } from "@/lib/utils";
import type { ReplicaBlueprint, ReplicaNode } from "@/lib/api/replica";

function formatSeconds(value: number | null | undefined) {
  if (value == null) return "--";
  if (value < 60) return `${value.toFixed(1)}s`;
  const m = Math.floor(value / 60);
  const s = Math.round(value % 60);
  return `${m}m${s.toString().padStart(2, "0")}s`;
}

/** 蓝图里的单个镜头，原片与新片共用。 */
function NodeRow({ node }: { node: ReplicaNode }) {
  const [open, setOpen] = useState(false);
  const language = node.shotLanguage;
  const tags = [
    language?.shotType,
    language?.cameraAngle,
    language?.cameraMovement,
    language?.transition,
  ].filter(Boolean);
  return (
    <div className="rounded-xl border border-border/40 bg-background/40">
      <button
        type="button"
        onClick={() => setOpen((value) => !value)}
        className="flex w-full items-start gap-3 px-3 py-2.5 text-left"
      >
        <span className="mt-0.5 flex h-6 w-6 shrink-0 items-center justify-center rounded-md bg-muted text-[11px] font-medium text-muted-foreground">
          {node.order}
        </span>
        <div className="min-w-0 flex-1">
          <div className="flex items-center gap-2">
            <span className="text-xs font-medium">
              {formatSeconds(node.startSec)} - {formatSeconds(node.endSec)}
            </span>
            {node.role && (
              <span className="rounded-full bg-primary/10 px-1.5 py-0.5 text-[10px] text-primary">
                {node.role}
              </span>
            )}
          </div>
          <p className="mt-0.5 line-clamp-2 text-xs text-muted-foreground">
            {node.summary || "未填写画面描述"}
          </p>
          {tags.length > 0 && (
            <div className="mt-1 flex flex-wrap gap-1">
              {tags.map((tag) => (
                <span key={tag} className="rounded bg-muted/70 px-1.5 py-0.5 text-[10px] text-muted-foreground">
                  {tag}
                </span>
              ))}
            </div>
          )}
        </div>
        <ChevronDown className={cn("mt-1 h-3.5 w-3.5 shrink-0 text-muted-foreground transition-transform", open && "rotate-180")} />
      </button>
      {open && (
        <div className="border-t border-border/30 px-3 py-2.5 text-xs">
          {node.dialogue && node.dialogue.length > 0 && (
            <div className="mb-2">
              <p className="mb-1 text-[10px] font-medium text-muted-foreground">台词</p>
              {node.dialogue.map((line, index) => (
                <p key={index} className="text-muted-foreground">
                  {line.speaker ? `${line.speaker}：` : ""}
                  {line.text}
                </p>
              ))}
            </div>
          )}
          {node.generation?.videoPrompt && (
            <div>
              <p className="mb-1 text-[10px] font-medium text-muted-foreground">镜头提示词</p>
              <p className="whitespace-pre-wrap text-muted-foreground">
                {node.generation.videoPrompt}
              </p>
            </div>
          )}
          {node.elementRefs.length > 0 && (
            <div className="mt-2 flex flex-wrap gap-1">
              {node.elementRefs.map((ref) => (
                <span key={ref} className="rounded bg-primary/10 px-1.5 py-0.5 text-[10px] text-primary">
                  {ref}
                </span>
              ))}
            </div>
          )}
        </div>
      )}
    </div>
  );
}

export function ReplicaBlueprintPanel({
  title,
  blueprint,
  tone = "original",
  emptyText,
}: {
  title: string;
  blueprint: ReplicaBlueprint | null;
  tone?: "original" | "adapted" | "draft";
  emptyText?: string;
}) {
  if (!blueprint) {
    return (
      <div className="flex h-full min-h-[160px] flex-col items-center justify-center rounded-2xl border border-dashed border-border/40 p-6 text-center">
        <Film className="mb-2 h-7 w-7 text-muted-foreground/40" />
        <p className="text-sm text-muted-foreground">{emptyText ?? "还没有剧本"}</p>
      </div>
    );
  }
  const plan = blueprint.generationPlan;
  const toneClass =
    tone === "adapted"
      ? "bg-emerald-500/10 text-emerald-600"
      : tone === "draft"
        ? "bg-amber-500/10 text-amber-600"
        : "bg-muted text-muted-foreground";
  return (
    <div className="flex h-full min-h-0 flex-col rounded-2xl border border-border/40 bg-card/30">
      <div className="shrink-0 border-b border-border/30 px-4 py-3">
        <div className="flex items-center justify-between gap-2">
          <h3 className="text-sm font-semibold">{title}</h3>
          <span className={cn("rounded-full px-2 py-0.5 text-[10px]", toneClass)}>
            {blueprint.nodes.length} 个镜头
          </span>
        </div>
        {blueprint.meta?.summary && (
          <p className="mt-1 line-clamp-3 text-[11px] leading-relaxed text-muted-foreground">
            {blueprint.meta.summary}
          </p>
        )}
        {blueprint.meta?.adaptationNotes && (
          <p className="mt-1 rounded-lg bg-emerald-500/5 px-2 py-1 text-[10px] text-emerald-700 dark:text-emerald-400">
            {blueprint.meta.adaptationNotes}
          </p>
        )}
        {plan && (
          <div className="mt-2 flex flex-wrap gap-1.5 text-[10px] text-muted-foreground">
            <span className="rounded bg-muted/70 px-1.5 py-0.5">
              {plan.mode === "whole_film" ? "整片直出" : `${plan.units.length} 镜逐镜生成`}
            </span>
            <span className="rounded bg-muted/70 px-1.5 py-0.5">≤ {plan.maxDurationSec}s / 段</span>
            <span className="rounded bg-muted/70 px-1.5 py-0.5">{plan.resolution}</span>
            {plan.generateAudio && <span className="rounded bg-muted/70 px-1.5 py-0.5">含音频</span>}
          </div>
        )}
      </div>
      {blueprint.beats.length > 0 && (
        <div className="shrink-0 border-b border-border/20 px-4 py-2">
          <div className="flex flex-wrap gap-1">
            {blueprint.beats.map((beat) => (
              <span key={beat.id} className="rounded-full border border-border/40 px-2 py-0.5 text-[10px] text-muted-foreground">
                {beat.name}
              </span>
            ))}
          </div>
        </div>
      )}
      <div className="min-h-0 flex-1 space-y-2 overflow-y-auto p-3">
        {blueprint.nodes.map((node) => (
          <NodeRow key={node.nodeKey} node={node} />
        ))}
      </div>
    </div>
  );
}
