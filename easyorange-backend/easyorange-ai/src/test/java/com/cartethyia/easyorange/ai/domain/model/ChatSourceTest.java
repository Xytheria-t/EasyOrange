package com.cartethyia.easyorange.ai.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 来源类型 JSON 形态守卫 —— 对齐前端 {@code parseSources} 判的小写字面量（理由见 {@link ChatSource.Type}）。 */
class ChatSourceTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @DisplayName("序列化下发小写 type，与前端字面量对齐")
    void serializesLowercaseType() throws Exception {
        var source = new ChatSource(ChatSource.Type.PRODUCT, "product-1", "iPhone 15");

        String json = mapper.writeValueAsString(source);

        assertThat(json).contains("\"type\":\"product\"");
        assertThat(mapper.readTree(json).get("type").asText()).isEqualTo("product");
    }

    @Test
    @DisplayName("知识库来源同样下发小写")
    void serializesKnowledgeLowercase() throws Exception {
        var source = new ChatSource(ChatSource.Type.KNOWLEDGE, "doc-1", "退款规则");

        assertThat(mapper.writeValueAsString(source)).contains("\"type\":\"knowledge\"");
    }

    @Test
    @DisplayName("反序列化接受小写 code")
    void deserializesLowercaseCode() throws Exception {
        var source = mapper.readValue("{\"type\":\"product\",\"id\":\"p1\"}", ChatSource.class);

        assertThat(source.type()).isEqualTo(ChatSource.Type.PRODUCT);
    }

    @Test
    @DisplayName("未知来源类型显式拒绝，不静默降级")
    void rejectsUnknownCode() {
        assertThatThrownBy(() -> ChatSource.Type.fromCode("banner"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("banner");
    }
}
