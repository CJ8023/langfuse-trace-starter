package com.langfuse.trace;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import dev.langchain4j.observation.context.ChatModelObservationContext;
import io.micrometer.common.KeyValue;
import io.micrometer.common.KeyValues;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Langfuse v3/v4 双写回归：generation 写结构化 gen_ai.prompt/completion、trace 名
 * （{@code langfuse.trace.name}）与 v3 兼容的 trace 级 input/output；整体 IO 另由根 observation
 * 承载（见 RequestTraceTest，v4 列表列读它）。内部调用不写 trace 级属性，避免覆盖请求 trace。
 */
class PromptRecordingConventionTest {

    private final PromptRecordingConvention convention = new PromptRecordingConvention();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    private ChatModelObservationContext context(String responseText) {
        ChatModelRequestContext req = mock(ChatModelRequestContext.class);
        ChatRequest chatRequest = mock(ChatRequest.class);
        when(req.chatRequest()).thenReturn(chatRequest);
        when(chatRequest.messages()).thenReturn(List.of(UserMessage.from("你好")));
        when(chatRequest.modelName()).thenReturn("agnes-2.0-flash");
        when(chatRequest.parameters()).thenReturn(null);

        ChatModelResponseContext resp = mock(ChatModelResponseContext.class);
        ChatResponse chatResponse = mock(ChatResponse.class);
        when(resp.chatResponse()).thenReturn(chatResponse);
        when(chatResponse.aiMessage()).thenReturn(AiMessage.from(responseText));
        when(chatResponse.metadata()).thenReturn(ChatResponseMetadata.builder().build());

        return new ChatModelObservationContext(req, resp, null);
    }

    @Test
    void 外部调用写结构化详情与trace级属性() {
        KeyValues kvs = convention.getHighCardinalityKeyValues(context("回答"));
        assertThat(hasKey(kvs, "langfuse.observation.type")).isTrue();
        assertThat(hasKey(kvs, "langfuse.trace.name")).isTrue();
        assertThat(hasKey(kvs, "gen_ai.prompt")).isTrue();
        assertThat(hasKey(kvs, "gen_ai.completion")).isTrue();
        // v3 兼容：trace 级 input/output 保留（v4 列表列读根 observation，双写不冲突）
        assertThat(hasKey(kvs, "langfuse.trace.input")).isTrue();
        assertThat(hasKey(kvs, "langfuse.trace.output")).isTrue();
    }

    @Test
    void 内部调用不写trace级属性但保留gen_ai详情() {
        MDC.put(LangfuseMdcKeys.INTERNAL_OBSERVATION_KEY, "summary");
        KeyValues kvs = convention.getHighCardinalityKeyValues(context("摘要"));

        assertThat(hasKey(kvs, "langfuse.trace.name")).isFalse();
        assertThat(hasKey(kvs, "langfuse.trace.input")).isFalse();
        assertThat(hasKey(kvs, "langfuse.trace.output")).isFalse();
        // gen_ai 详情与 observation.type 保留：trace 详情仍可见该内部 generation
        assertThat(hasKey(kvs, "gen_ai.prompt")).isTrue();
        assertThat(hasKey(kvs, "gen_ai.completion")).isTrue();
        assertThat(hasKey(kvs, "langfuse.observation.type")).isTrue();
    }

    @Test
    void 外部调用span名为chat前缀() {
        // 外部调用为默认名（chat 前缀 + 模型名）；模型名解析依赖 mock 链，不断言完整串
        String name = convention.getContextualName(context("回答"));
        assertThat(name).startsWith("chat ");
        assertThat(name).isNotEqualTo("summary");
    }

    @Test
    void 内部调用span名为summary() {
        MDC.put(LangfuseMdcKeys.INTERNAL_OBSERVATION_KEY, "summary");
        assertThat(convention.getContextualName(context("摘要"))).isEqualTo("summary");
    }

    private static boolean hasKey(KeyValues kvs, String key) {
        for (KeyValue kv : kvs) {
            if (key.equals(kv.getKey())) {
                return true;
            }
        }
        return false;
    }
}
