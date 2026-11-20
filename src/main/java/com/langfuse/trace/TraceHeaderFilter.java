package com.langfuse.trace;

import io.micrometer.observation.Observation;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.opentelemetry.context.Context;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.regex.Pattern;

/**
 * 链路追踪 Filter：唯一职责——把框架 HTTP observation 的 traceId/spanId 经响应头回传给
 * 客户端（前端桥接、Langfuse 排查、HITL 恢复续写同 trace）。
 *
 * <p>回传两个响应头：</p>
 * <ul>
 *   <li>{@code X-Trace-Id}：traceId（前端桥接与排查用）</li>
 *   <li>{@code traceparent}：{@code 00-{traceId}-{httpSpanId}-{traceFlags}}（flags 取真实采样位；
 *       spanId 不可得时不发，避免非法值）——HITL 场景（graph 编排）
 *       主请求中断后，前端 resume 时把该值原样作为入站 {@code traceparent} 带回，框架
 *       {@code HttpWebHandlerAdapter} 自动复用同一 trace_id，主请求 + resume 合并为一条
 *       trace（与 Dify 一次 workflow_run 一条 trace 的标准对齐）</li>
 * </ul>
 *
 * <p>HTTP span 由框架标准链路创建：{@code HttpWebHandlerAdapter} 自动创建 HTTP observation
 * （入站 traceparent 提取，无则 OTel 生成），经 {@code ObservationPredicate}
 * （见 {@link LangfuseTraceAutoConfiguration}）排除非业务端点；traceId 跨线程传播、MDC 写入、
 * gen_ai span 归属均由 Spring Boot 自动 context propagation 完成——本类不再创建 span、不写 MDC、
 * 不做 Reactor context 注入。</p>
 *
 * <p>beforeCommit 时读取 traceId：经 {@code Mono.deferContextual} 取到 Reactor Context 里的
 * HTTP observation，回调内 {@code openScope()} 恢复 OTel span current 后读取——兼容 SSE
 * 场景（graph 等事件在 boundedElastic 线程产生、回调线程无当前 span）；scope 为空则降级读 MDC。</p>
 */
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class TraceHeaderFilter implements WebFilter {

    /** 响应头名：把 traceId 回传给客户端（前端桥接与排查用） */
    private static final String X_TRACE_ID = "X-Trace-Id";

    /** 响应头名：W3C traceparent，resume 续写同 trace 用 */
    private static final String TRACEPARENT = "traceparent";

    /** W3C 合法性校验：traceId 32 位、spanId 16 位小写十六进制 */
    private static final Pattern TRACE_ID_PATTERN = Pattern.compile("[0-9a-f]{32}");

    private static final Pattern SPAN_ID_PATTERN = Pattern.compile("[0-9a-f]{16}");

    private final ObjectProvider<Tracer> tracerProvider;
    private final LangfuseTraceProperties traceProperties;

    public TraceHeaderFilter(ObjectProvider<Tracer> tracerProvider, LangfuseTraceProperties traceProperties) {
        this.tracerProvider = tracerProvider;
        this.traceProperties = traceProperties;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        // 订阅时从 Reactor Context 取 HTTP observation（frame 内 HTTP observation 已写入 context），
        // 供 beforeCommit 恢复 scope 后读取 traceId/spanId（见 TraceSpanSupport.reactorObservationScope）。
        return Mono.deferContextual(ctxView -> {
            Observation observation = ctxView.getOrDefault(
                    io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor.KEY, null);
            // 建壳：HTTP observation scope 内捕获当前 OTel Context（父 span）+ traceId + sessionId，
            // 经 contextWrite 写入 Reactor context 通道（RequestTrace.REACTOR_KEY），供下游消费。
            RequestTrace requestTrace = buildShell(exchange, observation);
            exchange.getResponse().beforeCommit(() -> {
                SpanContext sc;
                if (observation != null) {
                    try (Observation.Scope ignored = observation.openScope()) {
                        sc = currentSpanContext();
                    }
                } else {
                    sc = currentSpanContext();
                }
                if (sc != null) {
                    exchange.getResponse().getHeaders().set(X_TRACE_ID, sc.traceId());
                    // W3C traceparent 仅在 spanId 可用时输出：MDC 降级路径只有 traceId，
                    // 拼出来会是 00-<traceId>-null-01 这类非法值，resume 原样回传时会被丢弃。
                    String traceparent = traceparent(sc.traceId(), sc.spanId(), sc.sampled());
                    if (traceparent != null) {
                        exchange.getResponse().getHeaders().set(TRACEPARENT, traceparent);
                    }
                }
                return Mono.empty();
            });
            return chain.filter(exchange)
                    .contextWrite(ctx -> ctx.put(RequestTrace.REACTOR_KEY, requestTrace));
        });
    }

    /** 建壳：observation scope 内捕获当前 OTel Context（不可变值，可跨线程 makeCurrent 恢复）与 traceId */
    private RequestTrace buildShell(ServerWebExchange exchange, Observation observation) {
        Context otelContext = null;
        String traceId = null;
        if (observation != null) {
            try (Observation.Scope ignored = observation.openScope()) {
                var sc = io.opentelemetry.api.trace.Span.current().getSpanContext();
                if (sc.isValid() && sc.isSampled()) {
                    otelContext = Context.current();
                    traceId = sc.getTraceId();
                }
            }
        }
        if (traceId == null) {
            traceId = MDC.get(LangfuseMdcKeys.TRACE_ID_KEY);
        }
        String sessionId = exchange.getRequest().getHeaders().getFirst("X-Session-Id");
        return RequestTrace.shell(otelContext, traceId, sessionId,
                traceProperties.modeForPath(exchange.getRequest().getPath().value()));
    }

    /** 当前线程的 HTTP span context：优先当前 span，降级 MDC 取 traceId（spanId 不可得时不发 traceparent） */
    private SpanContext currentSpanContext() {
        Tracer tracer = tracerProvider.getIfAvailable();
        Span span = tracer == null ? null : tracer.currentSpan();
        if (span != null) {
            return new SpanContext(span.context().traceId(), span.context().spanId(), span.context().sampled());
        }
        String traceId = MDC.get(LangfuseMdcKeys.TRACE_ID_KEY);
        if (traceId != null && TRACE_ID_PATTERN.matcher(traceId).matches()) {
            return new SpanContext(traceId, null, null);
        }
        return null;
    }

    /**
     * 拼 W3C {@code traceparent}：{@code 00-{traceId}-{spanId}-{flags}}。
     * 只在 traceId(32 hex)/spanId(16 hex) 均合法时返回，否则返回 null（宁可不发，也不发非法值，
     * 非法值会被 W3C 传播器丢弃，导致 HITL resume 新建 trace）。
     */
    static String traceparent(String traceId, String spanId, Boolean sampled) {
        if (traceId == null || !TRACE_ID_PATTERN.matcher(traceId).matches()) {
            return null;
        }
        if (spanId == null || !SPAN_ID_PATTERN.matcher(spanId).matches()) {
            return null;
        }
        return "00-" + traceId + "-" + spanId + "-" + (Boolean.FALSE.equals(sampled) ? "00" : "01");
    }

    /** 可空 spanId/采样位的 span context（降级 MDC 时无 spanId，采样位未知） */
    private record SpanContext(String traceId, String spanId, Boolean sampled) {
    }
}
