package com.cartethyia.easyorange.order.application.dto;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import lombok.Builder;

/**
 * 订单视图对象 — 状态字段为 String code（与 {@code OrderStatus.code} 一致）。
 */
@Builder
public record OrderVO(
        String id,
        String orderNo,
        String buyerId,
        String buyerUsername,
        String sellerId,
        String sellerUsername,
        List<OrderItemVO> items,
        BigDecimal totalAmount,
        Boolean singleItem,
        String status,
        String statusDesc,
        String address,
        String phone,
        String remark,
        String cancelReason,
        LocalDateTime createTime,
        LocalDateTime updateTime) {

    @Builder
    public record OrderItemVO(
            String itemId,
            String productId,
            String productName,
            String productImage,
            BigDecimal unitPrice,
            Integer quantity,
            BigDecimal subtotal) {}
}
