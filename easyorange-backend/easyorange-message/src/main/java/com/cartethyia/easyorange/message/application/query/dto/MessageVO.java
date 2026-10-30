package com.cartethyia.easyorange.message.application.query.dto;

import java.time.LocalDateTime;
import lombok.Builder;

/**
 * 消息列表响应项 —— 与 {@code ConversationVO} 同形状（收发方 id / 昵称 / 头像齐全），
 * 前端两个页面可共用一套渲染。
 * <p>
 * 不含 updateTime：聚合根不承载该字段（消息只有创建与已读 / 撤回这几个时间点），
 * 响应里挂一个恒为 null 的字段只会让人以为有更新时间。
 */
@Builder
public record MessageVO(
        String id,
        String senderId,
        String senderName,
        String senderAvatar,
        String receiverId,
        String receiverName,
        String receiverAvatar,
        Integer type,
        String typeDesc,
        String title,
        String content,
        Integer isRead,
        String readDesc,
        String businessId,
        Integer bizType,
        String bizTypeDesc,
        LocalDateTime createTime) {}
