package com.langfuse.trace;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 流式 executor 覆盖：任务内恢复 OTel Context + MDC（模型线程非 Reactor 线程，自动传播覆盖不到）；
 * 装配声明显式先于 provider 自带 AutoConfig，避免依赖自动装配字母序；ollama 与 openai 同款覆盖。
 */
class LangChain4jStreamingExecutorConfigTest {

    private final LangChain4jStreamingExecutorConfig config = new LangChain4jStreamingExecutorConfig();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void 任务内恢复OTel上下文与MDC() throws Exception {
        ThreadPoolTaskExecutor executor = (ThreadPoolTaskExecutor) config.openAiStreamingChatModelTaskExecutor();
        executor.initialize();
        SdkTracerProvider provider = SdkTracerProvider.builder().build();
        try {
            Tracer tracer = provider.get("test");
            Span span = tracer.spanBuilder("HTTP /api/chat/stream").startSpan();
            try (Scope ignored = span.makeCurrent()) {
                String expectedTraceId = span.getSpanContext().getTraceId();
                MDC.put(LangfuseMdcKeys.LANGKFUSE_MODE_KEY, "agent");

                AtomicReference<String> seenTraceId = new AtomicReference<>();
                AtomicReference<String> seenMode = new AtomicReference<>();
                executor.submit(() -> {
                    seenTraceId.set(Span.current().getSpanContext().getTraceId());
                    seenMode.set(MDC.get(LangfuseMdcKeys.LANGKFUSE_MODE_KEY));
                }).get(5, TimeUnit.SECONDS);

                assertThat(seenTraceId.get()).isEqualTo(expectedTraceId);
                assertThat(seenMode.get()).isEqualTo("agent");
            } finally {
                span.end();
            }
        } finally {
            provider.close();
            executor.shutdown();
        }
    }

    @Test
    void ollama同款覆盖且线程前缀正确() {
        AsyncTaskExecutor executor = config.ollamaStreamingChatModelTaskExecutor();
        assertThat(executor).isInstanceOf(ThreadPoolTaskExecutor.class);
        assertThat(((ThreadPoolTaskExecutor) executor).getThreadNamePrefix()).isEqualTo("LangChain4j-Ollama-");
    }

    @Test
    void 装配声明显式先于provider的AutoConfig() {
        AutoConfiguration annotation = LangChain4jStreamingExecutorConfig.class.getAnnotation(AutoConfiguration.class);
        assertThat(annotation).as("必须是 @AutoConfiguration 才能参与排序").isNotNull();
        assertThat(annotation.beforeName())
                .contains("dev.langchain4j.openai.spring.AutoConfig", "dev.langchain4j.ollama.spring.AutoConfig");
    }
}
