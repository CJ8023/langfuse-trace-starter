package com.langfuse.trace;

import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.bsc.langgraph4j.RunnableConfig;
import org.bsc.langgraph4j.hook.NodeHook;
import org.bsc.langgraph4j.state.AgentState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 图编排 trace 传播：节点线程恢复 HTTP span + mode/input（含出栈复原），
 * 节点观测 hook 产出 span 并裁剪 HITL 审批入参。
 */
class GraphTracePropagationTest {

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void nodeWrapHook在节点内恢复span与MDC并复原() throws Exception {
        try (SdkTracerProvider provider = SdkTracerProvider.builder().build()) {
            Tracer tracer = provider.get("test");
            Span httpSpan = tracer.spanBuilder("HTTP /api/graph/stream").startSpan();
            String traceId = httpSpan.getSpanContext().getTraceId();
            RequestTrace requestTrace;
            try (Scope ignored = httpSpan.makeCurrent()) {
                MDC.put(LangfuseMdcKeys.LANGKFUSE_MODE_KEY, "workflow");
                requestTrace = RequestTrace.capture();
            }
            // 模拟节点线程：调用线程本身没有 MDC 残留
            MDC.clear();

            RunnableConfig config = GraphTracePropagation.captureTo(
                    RunnableConfig.builder().threadId("thread-1"), requestTrace).build();
            AgentState state = new AgentState(Map.of("query", "杭州天气"));

            AtomicReference<String> seenTraceId = new AtomicReference<>();
            AtomicReference<String> seenMode = new AtomicReference<>();
            NodeHook.WrapCall<AgentState> hook = GraphTracePropagation.nodeWrapHook();
            hook.applyWrap("retrieve", state, config, (s, c) -> {
                seenTraceId.set(Span.current().getSpanContext().getTraceId());
                seenMode.set(MDC.get(LangfuseMdcKeys.LANGKFUSE_MODE_KEY));
                return CompletableFuture.completedFuture(Map.of("documents", 3));
            }).get(5, TimeUnit.SECONDS);

            assertThat(seenTraceId.get()).isEqualTo(traceId);
            assertThat(seenMode.get()).isEqualTo("workflow");
            // 出栈复原：调用线程 MDC 不被节点内投影污染
            assertThat(MDC.get(LangfuseMdcKeys.LANGKFUSE_MODE_KEY)).isNull();
            httpSpan.end();
        }
    }

    @Test
    void 无载体metadata时直通() throws Exception {
        RunnableConfig config = RunnableConfig.builder().threadId("thread-1").build();
        AgentState state = new AgentState(Map.of("query", "杭州"));
        AtomicBoolean called = new AtomicBoolean();

        GraphTracePropagation.<AgentState>nodeWrapHook()
                .applyWrap("retrieve", state, config, (s, c) -> {
                    called.set(true);
                    return CompletableFuture.completedFuture(Map.of());
                })
                .get(5, TimeUnit.SECONDS);

        assertThat(called).isTrue();
    }

    @Test
    void 节点观测hook记录state快照作为输入输出() throws Exception {
        TestObservationHandler handler = new TestObservationHandler();
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(handler);
        GenAiObservationRecorder recorder = new GenAiObservationRecorder(registry);

        try (SdkTracerProvider provider = SdkTracerProvider.builder().build()) {
            Tracer tracer = provider.get("test");
            Span httpSpan = tracer.spanBuilder("HTTP /api/graph/stream").startSpan();
            RequestTrace requestTrace;
            try (Scope ignored = httpSpan.makeCurrent()) {
                requestTrace = RequestTrace.capture();
            }
            RunnableConfig config = GraphTracePropagation.captureTo(
                    RunnableConfig.builder().threadId("thread-1"), requestTrace).build();
            AgentState state = new AgentState(Map.of("query", "杭州天气"));

            // 与真实注册顺序一致：wrap 链中先恢复上下文，再开启节点观测
            GraphTracePropagation.<AgentState>nodeWrapHook()
                    .applyWrap("retrieve", state, config, (s, c) ->
                            GraphTracePropagation.<AgentState>nodeObservationHook(recorder)
                                    .applyWrap("retrieve", s, c, (s2, c2) ->
                                            CompletableFuture.completedFuture(Map.of("documents", 3))))
                    .get(5, TimeUnit.SECONDS);

            var context = handler.single("span");
            assertThat(context.getContextualName()).isEqualTo("node.retrieve");
            assertThat(TestObservationHandler.hca(context, "langfuse.observation.input")).contains("杭州天气");
            assertThat(TestObservationHandler.hca(context, "langfuse.observation.output")).contains("documents");
            httpSpan.end();
        }
    }

    @Test
    void HITL审批节点只记录待审内容与决策() throws Exception {
        TestObservationHandler handler = new TestObservationHandler();
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(handler);
        GenAiObservationRecorder recorder = new GenAiObservationRecorder(registry);

        try (SdkTracerProvider provider = SdkTracerProvider.builder().build()) {
            Tracer tracer = provider.get("test");
            Span httpSpan = tracer.spanBuilder("HTTP /api/graph/stream").startSpan();
            RequestTrace requestTrace;
            try (Scope ignored = httpSpan.makeCurrent()) {
                requestTrace = RequestTrace.capture();
            }
            RunnableConfig config = GraphTracePropagation.captureTo(
                    RunnableConfig.builder().threadId("thread-1"), requestTrace).build();
            AgentState state = new AgentState(Map.of(
                    "audit", Map.of("action", "delete", "target", "doc-1"),
                    "decision", "approved",
                    "irrelevant", "x".repeat(2000)));

            GraphTracePropagation.<AgentState>nodeWrapHook()
                    .applyWrap("approval", state, config, (s, c) ->
                            GraphTracePropagation.<AgentState>nodeObservationHook(recorder)
                                    .applyWrap("approval", s, c, (s2, c2) ->
                                            CompletableFuture.completedFuture(Map.of("decision", "approved"))))
                    .get(5, TimeUnit.SECONDS);

            String input = TestObservationHandler.hca(handler.single("span"), "langfuse.observation.input");
            assertThat(input).contains("audit").contains("approved").doesNotContain("irrelevant");
            httpSpan.end();
        }
    }
}
