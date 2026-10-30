package com.cartethyia.easyorange.message.application.query.dto;

import java.time.LocalDateTime;
import lombok.Builder;

@Builder
public record ConversationListVO(
        String targetUserId,
        String targetUserName,
        String targetUserAvatar,
        String lastMessage,
        LocalDateTime lastMessageTime,
        Integer unreadCount) {}
