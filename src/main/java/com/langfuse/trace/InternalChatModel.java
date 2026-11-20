package com.langfuse.trace;

import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.ChatRequestOptions;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.slf4j.MDC;

import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 内部 LLM 调用装饰器：在委托 ChatModel 调用外包一个「带原因的观测标记」（MDC）。
 *
 * <p>供记忆压缩摘要等内部调用使用——观测层（{@link PromptRecordingConvention}）据此把该调用
 * 标记为内部：span 名 = 原因（如 {@code summary}）、不写 trace 列表列（langfuse.trace.*），
 * 与用户面普通调用区分。调用方不直接碰 MDC，标记逻辑收敛在本类；try/finally 保证标记不泄漏。</p>
 *
 * <p><b>透明装饰器</b>：{@link ChatModel} 的 {@code provider()/listeners()/supportedCapabilities()/
 * defaultRequestParameters()} 都是接口 default 实现，不覆写就会把值"遮蔽"成默认值（OTHER/空集），
 * 一旦本装饰器交给 {@code AiServices}，能力探测（工具调用、结构化输出）会失真；{@code chat}
 * 的 options 重载若不覆写也会绕过标记。故两个 chat 入口 + 全部元信息方法均显式委托。</p>
 */
public class InternalChatModel implements ChatModel {

    private final ChatModel delegate;
    private final String reason;

    public InternalChatModel(ChatModel delegate, String reason) {
        this.delegate = delegate;
        this.reason = reason;
    }

    /** 同步调用入口：委托期间标记为内部调用 */
    @Override
    public ChatResponse chat(ChatRequest request) {
        return withMarker(() -> delegate.chat(request));
    }

    /** options 重载入口：不覆写会被接口 default 实现绕过（标记失效） */
    @Override
    public ChatResponse chat(ChatRequest request, ChatRequestOptions options) {
        return withMarker(() -> delegate.chat(request, options));
    }

    /**
     * 直接委托、不设标记：{@code doChat} 按接口契约不触发 listener，标记没有消费方。
     */
    @Override
    public ChatResponse doChat(ChatRequest request) {
        return delegate.doChat(request);
    }

    // ---------- 元信息透传：装饰器对调用方保持透明 ----------

    @Override
    public ChatRequestParameters defaultRequestParameters() {
        return delegate.defaultRequestParameters();
    }

    @Override
    public List<ChatModelListener> listeners() {
        return delegate.listeners();
    }

    @Override
    public ModelProvider provider() {
        return delegate.provider();
    }

    @Override
    public Set<Capability> supportedCapabilities() {
        return delegate.supportedCapabilities();
    }

    /**
     * 标记期间可见，结束后复原原值（支持嵌套包装：外层已设标记时不会被清空）。
     */
    private <T> T withMarker(Supplier<T> call) {
        String previous = MDC.get(LangfuseMdcKeys.INTERNAL_OBSERVATION_KEY);
        MDC.put(LangfuseMdcKeys.INTERNAL_OBSERVATION_KEY, reason);
        try {
            return call.get();
        } finally {
            if (previous == null) {
                MDC.remove(LangfuseMdcKeys.INTERNAL_OBSERVATION_KEY);
            } else {
                MDC.put(LangfuseMdcKeys.INTERNAL_OBSERVATION_KEY, previous);
            }
        }
    }
}
