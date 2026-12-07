import type {
  AssistantMcpToolReferenceOption,
  AssistantSkillReferenceOption,
} from "@/lib/api/ai-assistant";

export interface AssistantProjectReference {
  id: number;
  name: string;
  description?: string;
}

/** 复刻任务里的可替换原始要素（角色/场景/道具），可在输入框用 @ 引用。 */
export interface AssistantElementReference {
  id: number;
  name: string;
  type: string;
  description?: string;
}

export type AssistantReferencePickerMode = "capability" | "project";

export interface AssistantReferenceTrigger {
  mode: AssistantReferencePickerMode;
  query: string;
  start: number;
  end: number;
}

export type AssistantCapabilityReference =
  | { kind: "skill"; value: AssistantSkillReferenceOption }
  | { kind: "mcp"; value: AssistantMcpToolReferenceOption };

export type AssistantReferencePickerItem =
  | AssistantCapabilityReference
  | { kind: "project"; value: AssistantProjectReference }
  | { kind: "element"; value: AssistantElementReference };
