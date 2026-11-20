package com.langfuse.trace;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 响应头回传：W3C traceparent 仅在 traceId/spanId 均合法时输出，flags 取真实采样位；
 * MDC 降级（只有 traceId）不发 traceparent，避免输出 {@code 00-<traceId>-null-01} 这类非法值
 * （HITL resume 原样回传时会被 W3C 传播器丢弃，导致续写新 trace）。
 */
class TraceHeaderFilterTest {

    private static final String TRACE_ID = "0123456789abcdef0123456789abcdef";
    private static final String SPAN_ID = "0123456789abcdef";

    private final LangfuseTraceProperties properties = new LangfuseTraceProperties();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    // ---------- 纯函数 ----------

    @Test
    void traceparent按W3C格式拼接() {
        assertThat(TraceHeaderFilter.traceparent(TRACE_ID, SPAN_ID, true))
                .isEqualTo("00-" + TRACE_ID + "-" + SPAN_ID + "-01");
        assertThat(TraceHeaderFilter.traceparent(TRACE_ID, SPAN_ID, null))
                .isEqualTo("00-" + TRACE_ID + "-" + SPAN_ID + "-01");
    }

    @Test
    void 未采样时flags为00() {
        assertThat(TraceHeaderFilter.traceparent(TRACE_ID, SPAN_ID, false))
                .isEqualTo("00-" + TRACE_ID + "-" + SPAN_ID + "-00");
    }

    @Test
    void spanId缺失时不输出traceparent() {
        assertThat(TraceHeaderFilter.traceparent(TRACE_ID, null, null)).isNull();
        assertThat(TraceHeaderFilter.traceparent(TRACE_ID, "", null)).isNull();
        assertThat(TraceHeaderFilter.traceparent(TRACE_ID, "not-hex", null)).isNull();
    }

    @Test
    void traceId非法时不输出traceparent() {
        assertThat(TraceHeaderFilter.traceparent(null, SPAN_ID, true)).isNull();
        assertThat(TraceHeaderFilter.traceparent("abc", SPAN_ID, true)).isNull();
    }

    // ---------- 过滤器行为 ----------

    @Test
    void 有当前span时回传两个头且traceparent合法() {
        MockServerWebExchange exchange = request();
        filter(tracer(TRACE_ID, SPAN_ID, true)).filter(exchange, complete()).block();

        assertThat(exchange.getResponse().getHeaders().getFirst("X-Trace-Id")).isEqualTo(TRACE_ID);
        assertThat(exchange.getResponse().getHeaders().getFirst("traceparent"))
                .isEqualTo("00-" + TRACE_ID + "-" + SPAN_ID + "-01");
    }

    @Test
    void 未采样span回传flags为0() {
        MockServerWebExchange exchange = request();
        filter(tracer(TRACE_ID, SPAN_ID, false)).filter(exchange, complete()).block();

        assertThat(exchange.getResponse().getHeaders().getFirst("traceparent"))
                .isEqualTo("00-" + TRACE_ID + "-" + SPAN_ID + "-00");
    }

    @Test
    void 仅MDC降级时只回传traceId不发非法traceparent() {
        MDC.put(LangfuseMdcKeys.TRACE_ID_KEY, TRACE_ID);
        MockServerWebExchange exchange = request();
        filter(noTracer()).filter(exchange, complete()).block();

        assertThat(exchange.getResponse().getHeaders().getFirst("X-Trace-Id")).isEqualTo(TRACE_ID);
        assertThat(exchange.getResponse().getHeaders().containsKey("traceparent")).isFalse();
    }

    @Test
    void 无span且无MDC时不回传任何头() {
        MockServerWebExchange exchange = request();
        filter(noTracer()).filter(exchange, complete()).block();

        assertThat(exchange.getResponse().getHeaders().containsKey("X-Trace-Id")).isFalse();
        assertThat(exchange.getResponse().getHeaders().containsKey("traceparent")).isFalse();
    }

    // ---------- 测试脚手架 ----------

    private MockServerWebExchange request() {
        return MockServerWebExchange.from(MockServerHttpRequest.get("/api/chat/stream"));
    }

    /** 触发 beforeCommit：MockServerHttpResponse#setComplete 会在提交阶段执行回调 */
    private WebFilterChain complete() {
        return exchange -> exchange.getResponse().setComplete();
    }

    private TraceHeaderFilter filter(ObjectProvider<Tracer> tracerProvider) {
        return new TraceHeaderFilter(tracerProvider, properties);
    }

    private ObjectProvider<Tracer> noTracer() {
        return provider(null);
    }

    private ObjectProvider<Tracer> tracer(String traceId, String spanId, boolean sampled) {
        TraceContext traceContext = mock(TraceContext.class);
        when(traceContext.traceId()).thenReturn(traceId);
        when(traceContext.spanId()).thenReturn(spanId);
        when(traceContext.sampled()).thenReturn(sampled);
        Span span = mock(Span.class);
        when(span.context()).thenReturn(traceContext);
        Tracer tracer = mock(Tracer.class);
        when(tracer.currentSpan()).thenReturn(span);
        return provider(tracer);
    }

    private ObjectProvider<Tracer> provider(Tracer tracer) {
        return new ObjectProvider<>() {
            @Override
            public Tracer getObject(Object... args) {
                return tracer;
            }

            @Override
            public Tracer getObject() {
                return tracer;
            }
        };
    }
}
