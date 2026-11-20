package com.langfuse.trace;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.ChatRequestOptions;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 内部 LLM 装饰器：委托调用期间设置带原因的观测标记（MDC），调用结束后清理，不泄漏；
 * 且必须对调用方透明——元信息（provider/listeners/capabilities/defaultRequestParameters）
 * 与两个 chat 入口都透传，否则 AiServices 能力探测失真、options 重载绕过标记。
 */
class InternalChatModelTest {

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void 委托调用期间设置原因标记并清理() {
        ChatModel delegate = mock(ChatModel.class);
        when(delegate.chat(any(ChatRequest.class))).thenAnswer(inv -> {
            // 委托调用执行期间标记应可见（观测层据此识别内部调用）
            assertThat(MDC.get(LangfuseMdcKeys.INTERNAL_OBSERVATION_KEY)).isEqualTo("summary");
            return response();
        });

        InternalChatModel model = new InternalChatModel(delegate, "summary");
        ChatResponse response = model.chat(request());

        assertThat(response.aiMessage().text()).isEqualTo("摘要");
        // 调用结束后标记已清理，不污染后续调用
        assertThat(MDC.get(LangfuseMdcKeys.INTERNAL_OBSERVATION_KEY)).isNull();
        verify(delegate).chat(any(ChatRequest.class));
    }

    @Test
    void options重载调用期间标记同样可见() {
        ChatModel delegate = mock(ChatModel.class);
        when(delegate.chat(any(ChatRequest.class), any(ChatRequestOptions.class))).thenAnswer(inv -> {
            assertThat(MDC.get(LangfuseMdcKeys.INTERNAL_OBSERVATION_KEY)).isEqualTo("summary");
            return response();
        });

        InternalChatModel model = new InternalChatModel(delegate, "summary");
        ChatResponse response = model.chat(request(), ChatRequestOptions.EMPTY);

        assertThat(response.aiMessage().text()).isEqualTo("摘要");
        assertThat(MDC.get(LangfuseMdcKeys.INTERNAL_OBSERVATION_KEY)).isNull();
    }

    @Test
    void 元信息透传不遮蔽委托模型() {
        ChatModel delegate = mock(ChatModel.class);
        ChatModelListener listener = mock(ChatModelListener.class);
        ChatRequestParameters parameters = mock(ChatRequestParameters.class);
        when(delegate.provider()).thenReturn(ModelProvider.OPEN_AI);
        when(delegate.listeners()).thenReturn(List.of(listener));
        when(delegate.supportedCapabilities()).thenReturn(Set.of(Capability.RESPONSE_FORMAT_JSON_SCHEMA));
        when(delegate.defaultRequestParameters()).thenReturn(parameters);

        InternalChatModel model = new InternalChatModel(delegate, "summary");

        assertThat(model.provider()).isEqualTo(ModelProvider.OPEN_AI);
        assertThat(model.listeners()).containsExactly(listener);
        assertThat(model.supportedCapabilities()).containsExactly(Capability.RESPONSE_FORMAT_JSON_SCHEMA);
        assertThat(model.defaultRequestParameters()).isSameAs(parameters);
    }

    @Test
    void doChat直接委托不设置标记() {
        ChatModel delegate = mock(ChatModel.class);
        when(delegate.doChat(any(ChatRequest.class))).thenAnswer(inv -> {
            // doChat 不触发 listener，标记无消费方，按契约原样透传
            assertThat(MDC.get(LangfuseMdcKeys.INTERNAL_OBSERVATION_KEY)).isNull();
            return response();
        });

        new InternalChatModel(delegate, "summary").doChat(request());

        verify(delegate).doChat(any(ChatRequest.class));
    }

    @Test
    void 嵌套调用复原外层标记而非清空() {
        ChatModel delegate = mock(ChatModel.class);
        when(delegate.chat(any(ChatRequest.class))).thenReturn(response());
        MDC.put(LangfuseMdcKeys.INTERNAL_OBSERVATION_KEY, "outer");

        new InternalChatModel(delegate, "summary").chat(request());

        assertThat(MDC.get(LangfuseMdcKeys.INTERNAL_OBSERVATION_KEY)).isEqualTo("outer");
    }

    private ChatRequest request() {
        return ChatRequest.builder().messages(List.of(UserMessage.from("hi"))).build();
    }

    private ChatResponse response() {
        return ChatResponse.builder().aiMessage(AiMessage.from("摘要")).build();
    }
}
