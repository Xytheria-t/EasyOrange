package com.cartethyia.easyorange.ai.adapter.inbound.web.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.cartethyia.easyorange.ai.adapter.inbound.web.dto.request.AutoListingRequest;
import com.cartethyia.easyorange.ai.application.dto.AutoListingResult;
import com.cartethyia.easyorange.ai.application.listing.AutoListingAppService;
import com.cartethyia.easyorange.ai.config.AiProperties;
import com.cartethyia.easyorange.ai.domain.enums.AiResultCode;
import com.cartethyia.easyorange.ai.domain.port.ChatStreamHandler;
import com.cartethyia.easyorange.ai.testsupport.PropertyBindings;
import com.cartethyia.easyorange.common.exception.BusinessException;
import com.cartethyia.easyorange.common.result.Result;
import com.cartethyia.easyorange.common.security.AuthUser;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.task.TaskExecutor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@ExtendWith(MockitoExtension.class)
@DisplayName("ListingController 测试")
class ListingControllerTest {

    @Mock
    private AutoListingAppService autoListingService;

    @Mock
    private ObjectProvider<TaskExecutor> taskExecutors;

    private ListingController controller;

    @BeforeEach
    void setUp() {
        // 取不到执行器走内联执行（与正式装配无关），单测聚焦身份归属与事件转发
        lenient().when(taskExecutors.getIfAvailable()).thenReturn(null);
        controller = new ListingController(
                autoListingService, new SseKeepalive(), PropertyBindings.bind(AiProperties.class), taskExecutors);
        setAuthUser("user-1");
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static void setAuthUser(String userId) {
        // SecurityContextUtil 显式排除 AnonymousAuthenticationToken，桩用用户名令牌（principal 约定恒为 AuthUser）
        var auth = UsernamePasswordAuthenticationToken.authenticated(new AuthUser(userId, "tester"), null, List.of());
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    @Nested
    @DisplayName("POST /api/ai/auto-listing")
    class AutoListingTests {

        @Test
        @DisplayName("图片分析 — 卖家备注随请求透传，登录身份随调用归属 trace")
        void autoListing_success() {
            var expected = new AutoListingResult(
                    "在管 iPhone 14", "99新", new BigDecimal("4500"), "手机数码", "2", "广州", "ALLOWED", "", true);
            when(autoListingService.generateListing(anyList(), eq("索尼 A7M3，快门两万次"), eq("user-1"), isNull()))
                    .thenReturn(expected);

            var imageUrls = List.of("https://example.com/img1.jpg", "https://example.com/img2.jpg");
            Result<AutoListingResult> result =
                    controller.autoListing(new AutoListingRequest(imageUrls, "索尼 A7M3，快门两万次"));

            assertThat(result.isSuccess()).isTrue();
            assertThat(result.data()).isEqualTo(expected);
            assertThat(result.data().title()).isEqualTo("在管 iPhone 14");
            verify(autoListingService).generateListing(imageUrls, "索尼 A7M3，快门两万次", "user-1", null);
        }

        @Test
        @DisplayName("识别失败 — 业务异常向上抛，由全局异常处理转成 B8002（而不是 200 + null）")
        void autoListing_serviceThrows() {
            when(autoListingService.generateListing(anyList(), any(), any(), isNull()))
                    .thenThrow(BusinessException.of(AiResultCode.AI_UNAVAILABLE));

            assertThatThrownBy(() -> controller.autoListing(
                            new AutoListingRequest(List.of("https://example.com/img.jpg"), null)))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo("B8002");
        }
    }

    @Nested
    @DisplayName("POST /api/ai/auto-listing/stream")
    class StreamTests {

        @Test
        @DisplayName("流式识别 — 登录身份与卖家备注带进流式线程，service 收到非空步骤 handler")
        void stream_passesHandlerAndIdentity() {
            var expected = new AutoListingResult(
                    "在管 iPhone 14", "99新", new BigDecimal("4500"), "手机数码", "2", "广州", "ALLOWED", "", true);
            when(autoListingService.generateListing(anyList(), eq("电池换过"), eq("user-1"), any(ChatStreamHandler.class)))
                    .thenReturn(expected);

            SseEmitter emitter =
                    controller.stream(new AutoListingRequest(List.of("https://example.com/img.jpg"), "电池换过"));

            assertThat(emitter).isNotNull();
            // 无容器 SseEmitter 上发 done / error 会静默收尾（IllegalStateException 被适配层吞掉），
            // 这里只验证身份与 handler 传递；事件协议由 SSE 适配层测试覆盖
            verify(autoListingService)
                    .generateListing(anyList(), eq("电池换过"), eq("user-1"), any(ChatStreamHandler.class));
        }

        @Test
        @DisplayName("业务异常（预算尽 / 识别失败）— 不向上抛，转 error 事件静默完成流")
        void stream_businessExceptionConvertsToErrorEvent() {
            when(autoListingService.generateListing(anyList(), any(), eq("user-1"), any(ChatStreamHandler.class)))
                    .thenThrow(BusinessException.of(AiResultCode.TOKEN_BUDGET_EXCEEDED));

            SseEmitter emitter =
                    controller.stream(new AutoListingRequest(List.of("https://example.com/img.jpg"), null));

            assertThat(emitter).isNotNull();
        }
    }
}
