package com.cartethyia.easyorange.payment.testsupport;

import com.cartethyia.easyorange.payment.domain.aggregate.Payment;
import com.cartethyia.easyorange.payment.domain.aggregate.PaymentReconstructSpec;
import com.cartethyia.easyorange.payment.domain.enums.PaymentMethod;
import com.cartethyia.easyorange.payment.domain.enums.PaymentStatus;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Payment 聚合根测试夹具单点 — 重建 spec 的底座值全仓只此一份，新增 spec 组件只改这里。
 * <p>
 * 变体按各测试实际依赖的状态分档：{@link #withStatus} 空附属字段（最小合法聚合）、
 * {@link #successful} 带网关交易号的支付成功态、{@link #full} 全字段满配（响应对账/装配断言用）。
 */
public final class TestPayments {

    public static final String ID = "1001";
    public static final String PAYMENT_NO = "PAY123";
    public static final String ORDER_ID = "2001";
    public static final String USER_ID = "3001";
    public static final BigDecimal AMOUNT = new BigDecimal("100.00");

    private TestPayments() {}

    /** 最小合法聚合：附属字段全空，只有状态可变。 */
    public static Payment withStatus(PaymentStatus status) {
        return Payment.from(spec(status, null, null, null, null, null, null, 0));
    }

    /** 支付成功态：带网关交易号（查询/展示路径需要非空 transactionId）。 */
    public static Payment successful() {
        return Payment.from(spec(PaymentStatus.SUCCESS, "TXN_1", null, null, null, null, null, 0));
    }

    /** 全字段满配 — 装配器断言逐字段时用，改动字段值需同步对应断言。 */
    public static Payment full() {
        return Payment.from(spec(
                PaymentStatus.SUCCESS,
                "TXN_1",
                "用户退款",
                LocalDateTime.of(2026, 1, 1, 10, 0),
                "attach",
                LocalDateTime.of(2026, 1, 1, 9, 0),
                LocalDateTime.of(2026, 1, 1, 9, 30),
                3));
    }

    /** 自定义 ID / 单号的变体（查询侧断言回显一致性用），其余同最小聚合。 */
    public static Payment withIdentity(String id, String paymentNo, PaymentStatus status) {
        return Payment.from(new PaymentReconstructSpec(
                id,
                paymentNo,
                ORDER_ID,
                USER_ID,
                AMOUNT,
                BigDecimal.ZERO,
                PaymentMethod.WECHAT,
                status,
                null,
                null,
                null,
                null,
                null,
                null,
                0));
    }

    private static PaymentReconstructSpec spec(
            PaymentStatus status,
            String transactionId,
            String refundReason,
            LocalDateTime refundTime,
            String attach,
            LocalDateTime createTime,
            LocalDateTime updateTime,
            int version) {
        return new PaymentReconstructSpec(
                ID,
                PAYMENT_NO,
                ORDER_ID,
                USER_ID,
                AMOUNT,
                BigDecimal.ZERO,
                PaymentMethod.WECHAT,
                status,
                transactionId,
                refundReason,
                refundTime,
                attach,
                createTime,
                updateTime,
                version);
    }
}
