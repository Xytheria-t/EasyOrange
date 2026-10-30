package com.cartethyia.easyorange.payment.adapter.inbound.web.response;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import lombok.Builder;

@Builder
public record PaymentResponse(
        String id,
        String paymentNo,
        String orderId,
        String orderNo,
        String userId,
        String username,
        BigDecimal amount,
        String paymentMethod,
        String paymentMethodDesc,
        String status,
        String statusDesc,
        String transactionId,
        String refundReason,
        LocalDateTime refundTime,
        LocalDateTime createTime,
        LocalDateTime updateTime) {}
