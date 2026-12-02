package com.langfuse.trace;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 回归：{@code ChatModelDocumentation.start(...)} 内部已启动 observation，listener 不得再 {@code start()}。
 * 重复 start 会让 tracing handler 再建一个 span 并把首个 span 当父——首个 span 永不 end、不会导出，
 * Langfuse 里的 generation 就挂在一个不存在的 parent 上（trace 树断链）。
 */
class PromptRecordingChatModelListenerTest {

    private final TestObservationHandler handler = new TestObservationHandler();
    private final ObservationRegistry registry = ObservationRegistry.create();
    private final PromptRecordingChatModelListener listener = new PromptRecordingChatModelListener(registry);

    {
        registry.observationConfig().observationHandler(handler);
    }

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void 一次模型调用只启动并收尾一个observation() {
        Map<Object, Object> attributes = new HashMap<>();
        ChatRequest chatRequest = ChatRequest.builder()
                .modelName("agnes-2.0-flash")
                .messages(List.of(UserMessage.from("你好")))
                .build();

        listener.onRequest(new ChatModelRequestContext(chatRequest, ModelProvider.OPEN_AI, attributes));
        listener.onResponse(new ChatModelResponseContext(
                ChatResponse.builder().aiMessage(AiMessage.from("回答")).build(),
                chatRequest, ModelProvider.OPEN_AI, attributes));

        // onStart 只应发生一次（重复 start 会让同一 context 进 onStart 两次）
        assertThat(handler.contexts()).hasSize(1);
        assertThat(TestObservationHandler.hca(handler.contexts().get(0), "langfuse.observation.type"))
                .isEqualTo("generation");
        assertThat(TestObservationHandler.hca(handler.contexts().get(0), "gen_ai.prompt")).isNotNull();
    }
}
