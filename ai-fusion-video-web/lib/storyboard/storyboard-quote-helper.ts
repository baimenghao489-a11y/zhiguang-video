"use client";

import { useAssistantStore } from "@/lib/store/assistant-store";

export interface StoryboardQuotePayload {
  /** 场次号-镜头号，如 "1-2" */
  shotCode: string;
  /** 镜头标题/描述，用于辅助识别 */
  shotTitle?: string;
  /** 分镜条目 ID */
  itemId: number;
}

/**
 * 生成分镜引用文案
 * 格式：【分镜 1-2 标题】
 */
export function buildStoryboardQuote(payload: StoryboardQuotePayload): string {
  const titlePart = payload.shotTitle ? ` ${payload.shotTitle.trim()}` : "";
  return `【分镜 ${payload.shotCode}${titlePart}】`;
}

/**
 * 将分镜引用插入到助手输入框
 * 流程：打开助手 -> 插入引用文本 -> 聚焦输入框
 */
export function quoteStoryboardToAssistant(payload: StoryboardQuotePayload) {
  const store = useAssistantStore.getState();
  const quoteText = buildStoryboardQuote(payload);

  // 1. 打开助手（如果已打开则保持当前模式）
  if (store.mode === "collapsed") {
    store.openAssistant();
  }

  // 2. 插入文本到当前草稿
  const conversationId = store.selectedConversationId;
  const currentDraft = conversationId
    ? store.conversationStates[conversationId]?.draft ?? ""
    : store.newDraft;

  // 插入到末尾，前面加空格（如果已有内容）
  const prefix = currentDraft && !currentDraft.endsWith(" ") && !currentDraft.endsWith("\n")
    ? " "
    : "";
  const newDraft = currentDraft + prefix + quoteText + " ";

  store.setDraft(conversationId ?? null, newDraft);

  // 3. 聚焦输入框（稍等一帧让 DOM 更新）
  requestAnimationFrame(() => {
    const textarea = document.querySelector<HTMLTextAreaElement>(
      'textarea[data-assistant-interactive="true"]'
    );
    if (textarea) {
      textarea.focus();
      // 光标移到末尾
      const len = textarea.value.length;
      textarea.setSelectionRange(len, len);
    }
  });
}
