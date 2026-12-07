"use client";

import { create } from "zustand";
import {
  replicaApi,
  type ReplicaChatMessage,
  type ReplicaGenerateResult,
  type ReplicaJobDetail,
} from "@/lib/api/replica";
import { getApiErrorMessage } from "@/lib/api/api-error";

export type StudioChatRole = "user" | "assistant" | "system";
export type StudioChatTone = "info" | "warn" | "error";

export interface StudioChatMessage {
  id: string;
  role: StudioChatRole;
  text: string;
  at: string;
  tone?: StudioChatTone;
  images?: string[];
  /** 助手消息正在流式输出中。 */
  streaming?: boolean;
  /** 助手推理中的思考内容（可折叠展示）。 */
  thinking?: string;
  /** 助手当前工作过程文案（生成新剧本等阶段性说明）。 */
  working?: string;
  /** 助手当前工作进度百分比（0-100）。 */
  progress?: number;
}

let seq = 0;
const nextId = () => `m${Date.now()}-${++seq}`;
const now = () =>
  new Date().toLocaleTimeString("zh-CN", { hour: "2-digit", minute: "2-digit" });

interface ReplicaStudioState {
  detail: ReplicaJobDetail | null;
  loading: boolean;
  busy: "parse" | "adapt" | "generate" | null;
  messages: StudioChatMessage[];
  error: string | null;

  load: (id: number) => Promise<void>;
  reset: () => void;
  parse: (id: number) => Promise<void>;
  send: (id: number, text: string, images?: string[]) => Promise<void>;
  generate: (id: number) => Promise<ReplicaGenerateResult | null>;
  applyDraft: (id: number) => Promise<void>;
  discardDraft: (id: number) => Promise<void>;
  pushSystem: (text: string, tone?: StudioChatTone) => void;
}

function makeMsg(
  role: StudioChatRole,
  text: string,
  tone?: StudioChatTone,
): StudioChatMessage {
  return { id: nextId(), role, text, at: now(), tone };
}

function fromWire(message: ReplicaChatMessage): StudioChatMessage {
  return {
    id: nextId(),
    role: message.role,
    text: message.text,
    at: message.at ?? "",
    tone: message.tone,
    images: message.images ?? undefined,
    thinking: message.thinking ?? undefined,
  };
}

function toWire(message: StudioChatMessage): ReplicaChatMessage {
  return {
    role: message.role,
    text: message.text,
    at: message.at,
    tone: message.tone,
    images: message.images ?? null,
    thinking: message.thinking ?? null,
  };
}

/** 把当前消息整段写回后端，刷新页面后据此恢复聊天记录。 */
async function persistConversation(id: number, messages: StudioChatMessage[]) {
  try {
    await replicaApi.saveConversation(id, messages.map(toWire));
  } catch {
    // 保存失败不打断主流程，最多在刷新时丢失最新一条
  }
}

export const useReplicaStudioStore = create<ReplicaStudioState>()((set, get) => ({
  detail: null,
  loading: false,
  busy: null,
  messages: [],
  error: null,

  load: async (id) => {
    set({ loading: true, error: null });
    try {
      const detail = await replicaApi.get(id);
      set({ detail });
      // 只在尚未有本地消息时用后端记录恢复，避免轮询 load 覆盖刚发出的消息
      if (get().messages.length === 0 && detail.conversation?.length) {
        set({ messages: detail.conversation.map(fromWire) });
      }
    } catch (err) {
      set({ error: getApiErrorMessage(err) });
    } finally {
      set({ loading: false });
    }
  },

  reset: () =>
    set({ detail: null, loading: false, busy: null, messages: [], error: null }),

  pushSystem: (text, tone = "info") =>
    set((state) => ({
      messages: [...state.messages, makeMsg("system", text, tone)],
    })),

  parse: async (id) => {
    set({ busy: "parse" });
    const push = get().pushSystem;
    push("开始解析参考视频，我会抽帧理解分镜结构…");
    try {
      await replicaApi.parse(id);
      await get().load(id);
      // 解析是异步任务，POST 返回时后台仍在抽帧/反推，进度与剧本片段由 SSE 实时推送；
      // 完成后由终态触发 load 刷新。这里不能提前报「解析完成」。
      await persistConversation(id, get().messages);
    } catch (err) {
      push(getApiErrorMessage(err), "error");
      await persistConversation(id, get().messages);
    } finally {
      set({ busy: null });
    }
  },

  send: async (id, text, images) => {
    const trimmed = text.trim();
    if (!trimmed && !images?.length) return;
    const userMsg = makeMsg("user", trimmed);
    if (images?.length) userMsg.images = images;
    const assistantId = nextId();
    const assistantMsg: StudioChatMessage = {
      id: assistantId,
      role: "assistant",
      text: "",
      at: now(),
      streaming: true,
      thinking: "",
    };
    set((state) => ({
      messages: [...state.messages, userMsg, assistantMsg],
      busy: "adapt",
    }));

    const patchAssistant = (patch: Partial<StudioChatMessage>) =>
      set((state) => ({
        messages: state.messages.map((m) =>
          m.id === assistantId ? { ...m, ...patch } : m,
        ),
      }));

    const dropAssistant = () =>
      set((state) => ({
        messages: state.messages.filter((m) => m.id !== assistantId),
      }));

    let finalized = false;
    let errored = false;

    replicaApi.chatStream(
      id,
      { instruction: trimmed, imageUrls: images?.length ? images : undefined },
      {
        onEvent: (event) => {
          if (event.type === "thinking") {
            patchAssistant({ thinking: event.delta ?? "", streaming: true });
          } else if (event.type === "progress") {
            patchAssistant({
              working: event.message ?? "",
              progress: event.progress ?? undefined,
              streaming: true,
            });
          } else if (event.type === "reply") {
            // 回复开始后不清空思考内容，保留给用户事后展开查看
            patchAssistant({ text: event.delta ?? "", working: "", streaming: true });
          } else if (event.type === "draft") {
            // 草稿一生成就把预览内容推到「新剧本」标签页，done 之前即可看到
            set((state) => ({
              detail: state.detail
                ? {
                    ...state.detail,
                    draftBlueprint: event.draft ?? state.detail.draftBlueprint,
                    draftSummary: event.summary ?? state.detail.draftSummary,
                  }
                : state.detail,
            }));
          } else if (event.type === "done") {
            finalized = true;
            set({ busy: null });
            if (event.detail?.conversation?.length) {
              // 服务端已落库「用户消息 + 助手回复」，以服务端为准回填；
              // 但思考内容不落库，这里把本地刚生成的思考带回到最后一条助手消息，避免答完思考就消失
              const thinking = get().messages.find((m) => m.id === assistantId)?.thinking ?? "";
              const restored = event.detail.conversation.map(fromWire);
              if (thinking) {
                for (let i = restored.length - 1; i >= 0; i--) {
                  if (restored[i].role === "assistant") {
                    restored[i].thinking = thinking;
                    break;
                  }
                }
              }
              set({ detail: event.detail, messages: restored });
            } else {
              set({ detail: event.detail ?? get().detail });
              patchAssistant({
                text: "已按你的想法更新剧本，可继续补充细节，或点「生成视频」。",
                streaming: false,
                working: "",
              });
              void persistConversation(id, get().messages);
            }
          } else if (event.type === "error") {
            errored = true;
            set({ busy: null });
            dropAssistant();
            get().pushSystem(event.message || "生成新剧本失败", "error");
            void persistConversation(id, get().messages);
          }
        },
        onError: (err) => {
          if (finalized || errored) return;
          errored = true;
          set({ busy: null });
          dropAssistant();
          get().pushSystem(err.message || getApiErrorMessage(err), "error");
          void persistConversation(id, get().messages);
        },
        onComplete: () => {
          if (!finalized && !errored) {
            set({ busy: null });
            patchAssistant({
              text: "生成已结束，但未收到完整结果，请刷新页面查看。",
              streaming: false,
              working: "",
            });
            void persistConversation(id, get().messages);
          }
        },
      },
    );
  },

  generate: async (id) => {
    set({ busy: "generate" });
    try {
      const result = await replicaApi.generate(id);
      get().pushSystem(result.message || "已开始逐段生成视频。", "info");
      await get().load(id);
      await persistConversation(id, get().messages);
      return result;
    } catch (err) {
      get().pushSystem(getApiErrorMessage(err), "error");
      await persistConversation(id, get().messages);
      return null;
    } finally {
      set({ busy: null });
    }
  },

  applyDraft: async (id) => {
    set({ busy: "adapt" });
    try {
      await replicaApi.applyDraft(id);
      const detail = await replicaApi.get(id);
      set({ detail });
      get().pushSystem("已采纳新剧本，现在可以生成视频了。", "info");
      await persistConversation(id, get().messages);
    } catch (err) {
      get().pushSystem(getApiErrorMessage(err), "error");
      await persistConversation(id, get().messages);
    } finally {
      set({ busy: null });
    }
  },

  discardDraft: async (id) => {
    set({ busy: "adapt" });
    try {
      await replicaApi.discardDraft(id);
      const detail = await replicaApi.get(id);
      set({ detail });
      get().pushSystem("已放弃本次新剧本草稿。", "info");
      await persistConversation(id, get().messages);
    } catch (err) {
      get().pushSystem(getApiErrorMessage(err), "error");
      await persistConversation(id, get().messages);
    } finally {
      set({ busy: null });
    }
  },
}));
