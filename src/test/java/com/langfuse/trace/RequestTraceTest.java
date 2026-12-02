package com.langfuse.trace;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/** 请求级载体：capture 捕获当前 span + MDC，makeCurrent 跨线程恢复；with 补全保留 shell 的 mode。 */
class RequestTraceTest {

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void capture捕获当前span与MDC并跨线程恢复() throws Exception {
        Tracer tracer = SdkTracerProvider.builder().build().get("test");
        Span root = tracer.spanBuilder("HTTP /api/agent/stream").startSpan();
        String traceId = root.getSpanContext().getTraceId();
        MDC.put(LangfuseMdcKeys.LANGKFUSE_MODE_KEY, "agent");

        RequestTrace captured;
        try (Scope ignored = root.makeCurrent()) {
            captured = RequestTrace.capture();
        }
        assertThat(captured.traceId()).isEqualTo(traceId);
        assertThat(captured.mode()).isEqualTo("agent");
        assertThat(captured.usable()).isTrue();

        // 另一线程 makeCurrent 恢复父上下文（模拟 boundedElastic 上的摘要/图节点线程）
        CompletableFuture<SpanContext> future = CompletableFuture.supplyAsync(() -> {
            try (Scope ignored = captured.makeCurrent()) {
                return Span.current().getSpanContext();
            }
        });
        assertThat(future.get().getTraceId()).isEqualTo(traceId);
        root.end();
    }

    @Test
    void with补全保留shell的mode并携带input会话() {
        RequestTrace shell = RequestTrace.shell(null, "0123456789abcdef0123456789abcdef", "sess-1", "chat");
        RequestTrace completed = shell.with("你好", "conv-1");
        assertThat(completed.mode()).isEqualTo("chat");
        assertThat(completed.input()).isEqualTo("你好");
        assertThat(completed.conversationId()).isEqualTo("conv-1");
        assertThat(completed.sessionId()).isEqualTo("sess-1");
        assertThat(completed.traceId()).isEqualTo(shell.traceId());
    }

    @Test
    void 整体输入输出写根observation() {
        CapturingExporter exporter = new CapturingExporter();
        SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        Span http = provider.get("test").spanBuilder("HTTP POST /api/chat").startSpan();
        RequestTrace trace = RequestTrace.shell(
                Context.root().with(http), http.getSpanContext().getTraceId(), "sess-1", "chat");

        // 跨线程在请求进行中任意时刻写整体 IO（v4：trace Input/Output 读根 observation）
        trace.recordObservationInput("你好");
        trace.recordObservationOutput("回答");
        http.end();
        provider.close();

        SpanData data = exporter.spans.get(0);
        assertThat(data.getAttributes().get(AttributeKey.stringKey("langfuse.observation.input")))
                .isEqualTo("你好");
        assertThat(data.getAttributes().get(AttributeKey.stringKey("langfuse.observation.output")))
                .isEqualTo("回答");
    }

    @Test
    void 无HTTP根span时整体IO静默跳过() {
        // 非 HTTP 入口（后台任务/单测）：只有 traceId 合成父，无可写的根 span
        RequestTrace trace = RequestTrace.shell(null, "0123456789abcdef0123456789abcdef", null, "chat");
        trace.recordObservationInput("你好");
        trace.recordObservationOutput("回答");
        assertThat(trace.usable()).isTrue();
    }

    /** 记录导出 span（opentelemetry-sdk-testing 不在依赖内，测试内自带最小 exporter） */
    private static final class CapturingExporter implements SpanExporter {

        private final List<SpanData> spans = new ArrayList<>();

        @Override
        public CompletableResultCode export(Collection<SpanData> batch) {
            spans.addAll(batch);
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }
    }
}
