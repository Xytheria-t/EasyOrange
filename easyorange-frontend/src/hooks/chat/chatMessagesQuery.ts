import { messageApi } from '@/api/messageApi';
import type { ChatMessage } from '@/types/message';
import { normalizeChatMessages } from '@/utils/message';

export const CHAT_PAGE_SIZE = 50;

/**
 * 聊天消息的 query key 与取数函数 —— 唯一来源。
 *
 * <p>同 key 的取数必须都走 {@link fetchChatMessages}：消费方 {@code staleTime} 都是 Infinity，
 * 缓存新鲜时页面自己的 queryFn 不执行，谁漏了 {@link normalizeChatMessages}，
 * 原始 {@code ConversationVO} 就直接进组件 —— status 为 undefined（自己发的消息一个勾
 * 都不显示）、type 是数字而非 'TEXT'。
 */
export const chatMessagesQueryKey = (targetUserId: string) => ['chat', 'messages', targetUserId] as const;

export async function fetchChatMessages(targetUserId: string | null): Promise<ChatMessage[]> {
    if (!targetUserId) {
        return [];
    }
    const response = await messageApi.getConversationMessages(targetUserId);
    return normalizeChatMessages(response.data ?? []).slice(-CHAT_PAGE_SIZE);
}
