package com.cartethyia.easyorange.payment.dto.assembler;

import static org.assertj.core.api.Assertions.assertThat;

import com.cartethyia.easyorange.common.result.PageResult;
import com.cartethyia.easyorange.payment.adapter.inbound.web.assembler.PaymentViewAssembler;
import com.cartethyia.easyorange.payment.adapter.inbound.web.response.PaymentResponse;
import com.cartethyia.easyorange.payment.domain.aggregate.Payment;
import com.cartethyia.easyorange.payment.testsupport.TestPayments;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName("PaymentViewAssembler 测试")
class PaymentViewAssemblerTest {

    private final PaymentViewAssembler assembler = new PaymentViewAssembler();

    @Nested
    @DisplayName("toPaymentResponse")
    class ToPaymentResponseTests {

        @Test
        @DisplayName("聚合根转响应，字段映射正确")
        void toPaymentResponse_mapsFields() {
            PaymentResponse response = assembler.toPaymentResponse(TestPayments.full());

            assertThat(response.id()).isEqualTo("1001");
            assertThat(response.paymentNo()).isEqualTo("PAY123");
            assertThat(response.orderId()).isEqualTo("2001");
            assertThat(response.userId()).isEqualTo("3001");
            assertThat(response.amount()).isEqualByComparingTo("100.00");
            assertThat(response.paymentMethod()).isEqualTo("WECHAT");
            assertThat(response.paymentMethodDesc()).isNotBlank();
            assertThat(response.status()).isEqualTo("SUCCESS");
            assertThat(response.statusDesc()).isNotBlank();
            assertThat(response.transactionId()).isEqualTo("TXN_1");
            assertThat(response.refundReason()).isEqualTo("用户退款");
            assertThat(response.refundTime()).isNotNull();
            assertThat(response.createTime()).isNotNull();
            assertThat(response.updateTime()).isNotNull();
        }

        @Test
        @DisplayName("聚合根为空返回 null")
        void toPaymentResponse_null_returnsNull() {
            assertThat(assembler.toPaymentResponse(null)).isNull();
        }
    }

    @Nested
    @DisplayName("toPageResult")
    class ToPageResultTests {

        @Test
        @DisplayName("分页结果转换保留分页元数据")
        void toPageResult_mapsPage() {
            PageResult<Payment> page = PageResult.of(List.of(TestPayments.full()), 25L, 2, 10);

            PageResult<PaymentResponse> result = assembler.toPageResult(page);

            assertThat(result.records()).hasSize(1);
            assertThat(result.records().get(0).id()).isEqualTo("1001");
            assertThat(result.total()).isEqualTo(25L);
            assertThat(result.current()).isEqualTo(2);
            assertThat(result.size()).isEqualTo(10);
        }
    }
}
