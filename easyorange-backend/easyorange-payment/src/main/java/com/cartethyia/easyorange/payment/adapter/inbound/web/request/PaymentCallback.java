package com.cartethyia.easyorange.payment.adapter.inbound.web.request;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.NotBlank;
import java.math.BigDecimal;

/**
 * 支付渠道回调入参 — 验签字段与业务字段同体，由 {@code CallbackSignatureVerifier} 校验后转
 * {@code PaymentCallbackCommand}。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PaymentCallback(
        @NotBlank(message = "支付单号不能为空") String paymentNo,
        @NotBlank(message = "渠道交易流水号不能为空") String transactionId,
        BigDecimal amount,
        String paymentMethod,
        String attach,
        String sign) {}
