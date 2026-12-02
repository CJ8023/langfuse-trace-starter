package com.langfuse.trace;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.query.Query;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 手工观测发射器：tool/retrieval/node 的 span 属性、异常收尾、登记表清理。
 * 重点回归：同步工具异常路径不再依赖「用另一个键去查表」的隐式契约——异常后登记表必须为空，
 * 否则单例 map 随请求累积泄漏、对应 observation 永不 stop。
 */
class GenAiObservationRecorderTest {

    private static final String TRACE_ID = "0123456789abcdef0123456789abcdef";

    private final TestObservationHandler handler = new TestObservationHandler();
    private final ObservationRegistry registry = ObservationRegistry.create();
    private final GenAiObservationRecorder recorder = new GenAiObservationRecorder(registry);

    {
        registry.observationConfig().observationHandler(handler);
    }

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    // ---------- 工具 ----------

    @Test
    void observeTool记录工具输入输出并清理登记() {
        withSpan(() -> {
            String result = recorder.observeTool(toolRequest(), () -> "sunny");
            assertThat(result).isEqualTo("sunny");
        });

        Observation.Context ctx = handler.single("tool");
        assertThat(ctx.getContextualName()).isEqualTo("tool weather");
        assertThat(TestObservationHandler.hca(ctx, "gen_ai.tool.name")).isEqualTo("weather");
        assertThat(TestObservationHandler.hca(ctx, "langfuse.observation.input")).isEqualTo("{\"city\":\"Hangzhou\"}");
        assertThat(TestObservationHandler.hca(ctx, "langfuse.observation.output")).isEqualTo("sunny");
        assertThat(recorder.activeToolCount()).isZero();
    }

    @Test
    void observeTool异常时记录error且不残留() {
        assertThatThrownBy(() -> withSpan(() -> recorder.observeTool(toolRequest(), () -> {
            throw new IllegalStateException("boom");
        }))).isInstanceOf(IllegalStateException.class);

        Observation.Context ctx = handler.single("tool");
        assertThat(ctx.getError()).isInstanceOf(IllegalStateException.class);
        assertThat(recorder.activeToolCount()).isZero();
    }

    @Test
    void 带载体的工具启动与收尾按trace前缀配对() {
        RequestTrace trace = RequestTrace.shell(null, TRACE_ID, "sess-1", "agent");

        recorder.startTool(toolRequest(), trace);
        assertThat(recorder.activeToolCount()).isEqualTo(1);

        recorder.endTool(toolRequest(), "sunny", trace);
        assertThat(recorder.activeToolCount()).isZero();
        assertThat(TestObservationHandler.hca(handler.single("tool"), "langfuse.observation.output")).isEqualTo("sunny");
    }

    @Test
    void abortTools回收该请求在途工具观测() {
        RequestTrace trace = RequestTrace.shell(null, TRACE_ID, "sess-1", "agent");
        recorder.startTool(toolRequest(), trace);
        recorder.startTool(otherToolRequest(), trace);

        recorder.abortTools(trace);

        assertThat(recorder.activeToolCount()).isZero();
    }

    @Test
    void 无当前span且无载体时跳过观测() {
        recorder.startTool(toolRequest(), null);
        assertThat(recorder.activeToolCount()).isZero();
        assertThat(handler.contexts()).isEmpty();
    }

    // ---------- 检索 / 节点 ----------

    @Test
    void retrieval记录查询与命中文档() {
        withSpan(() -> {
            Observation observation = recorder.startRetrieval(Query.from("杭州天气"));
            recorder.endRetrieval(observation, List.of(Content.from("晴，25 度")));
        });

        Observation.Context ctx = handler.single("retrieval");
        // v4 认可类型名 retriever（retrieval 会被回落为 span）
        assertThat(TestObservationHandler.hca(ctx, "langfuse.observation.type")).isEqualTo("retriever");
        assertThat(TestObservationHandler.hca(ctx, "retrieval.query")).isEqualTo("杭州天气");
        assertThat(TestObservationHandler.hca(ctx, "retrieval.document")).contains("晴，25 度");
    }

    @Test
    void node记录state快照作为输入输出() {
        withSpan(() -> {
            Observation observation = recorder.startNode("retrieve", Map.of("query", "杭州"));
            recorder.endNode(observation, Map.of("documents", 3), null);
        });

        Observation.Context ctx = handler.single("span");
        assertThat(ctx.getContextualName()).isEqualTo("node.retrieve");
        assertThat(TestObservationHandler.hca(ctx, "langfuse.observation.input")).contains("杭州");
        assertThat(TestObservationHandler.hca(ctx, "langfuse.observation.output")).contains("documents");
    }

    // ---------- 脚手架 ----------

    /** 在有效的 OTel 当前 span 内执行（模拟框架标准链路下的业务线程） */
    private void withSpan(Runnable action) {
        SdkTracerProvider provider = SdkTracerProvider.builder().build();
        Tracer tracer = provider.get("test");
        Span span = tracer.spanBuilder("HTTP /api/chat").startSpan();
        try (Scope ignored = span.makeCurrent()) {
            action.run();
        } finally {
            span.end();
            provider.close();
        }
    }

    private ToolExecutionRequest toolRequest() {
        return ToolExecutionRequest.builder()
                .id("call-1")
                .name("weather")
                .arguments("{\"city\":\"Hangzhou\"}")
                .build();
    }

    private ToolExecutionRequest otherToolRequest() {
        return ToolExecutionRequest.builder()
                .id("call-2")
                .name("time")
                .arguments("{}")
                .build();
    }
}
