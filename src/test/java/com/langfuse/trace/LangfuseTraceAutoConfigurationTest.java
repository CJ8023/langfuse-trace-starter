package com.langfuse.trace;

import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation.Context;
import io.micrometer.observation.ObservationFilter;
import io.micrometer.observation.ObservationPredicate;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.server.reactive.observation.ServerRequestObservationContext;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 自动装配：5 个 bean 的条件装配、HTTP observation 排除（exclude-uris 前缀 + OPTIONS）、
 * 会话/用户/标签属性写入；非 reactive 环境不装配响应头过滤器。
 */
class LangfuseTraceAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(LangfuseTraceAutoConfiguration.class))
            .withBean(ObservationRegistry.class, ObservationRegistry::create);

    @Test
    void 装配核心bean且非reactive环境不装配响应头过滤器() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(PromptRecordingChatModelListener.class);
            assertThat(context).hasSingleBean(GenAiObservationRecorder.class);
            assertThat(context).hasSingleBean(ObservationPredicate.class);
            assertThat(context).hasSingleBean(ObservationFilter.class);
            // 响应头过滤器仅 reactive WebFlux 生效
            assertThat(context).doesNotHaveBean(TraceHeaderFilter.class);
        });
    }

    @Test
    void 排除前缀与OPTIONS请求不观测() {
        runner.withPropertyValues(
                        "langfuse.trace.exclude-uris[0]=/api/health",
                        "langfuse.trace.exclude-uris[1]=/actuator")
                .run(context -> {
                    ObservationPredicate predicate = context.getBean(ObservationPredicate.class);
                    assertThat(predicate.test("http.server.requests", httpContext("POST", "/api/chat/stream", Map.of())))
                            .isTrue();
                    assertThat(predicate.test("http.server.requests", httpContext("GET", "/api/health", Map.of())))
                            .isFalse();
                    assertThat(predicate.test("http.server.requests", httpContext("GET", "/actuator/health", Map.of())))
                            .isFalse();
                    // 前缀边界：/api/health-check 不是 /api/health 的子路径，不应误排除
                    assertThat(predicate.test("http.server.requests", httpContext("GET", "/api/health-check", Map.of())))
                            .isTrue();
                    // CORS 预检无业务语义，不观测
                    assertThat(predicate.test("http.server.requests", httpContext("OPTIONS", "/api/chat", Map.of())))
                            .isFalse();
                });
    }

    @Test
    void 会话用户标签属性写入HTTPobservation() {
        runner.withPropertyValues(
                        "langfuse.trace.uri-mappings[0].uris[0]=/api/chat",
                        "langfuse.trace.uri-mappings[0].mode=chat",
                        "langfuse.trace.uri-mappings[0].tag=chat")
                .run(context -> {
                    ObservationFilter filter = context.getBean(ObservationFilter.class);
                    ServerRequestObservationContext observationContext = httpContext("POST", "/api/chat/stream",
                            Map.of("X-Session-Id", "sess-1", "X-User-Id", "user-1"));

                    filter.map(observationContext);

                    assertThat(highCardinality(observationContext, "session.id")).isEqualTo("sess-1");
                    assertThat(highCardinality(observationContext, "langfuse.user.id")).isEqualTo("user-1");
                    // v4 名 + v3 兼容名双写
                    assertThat(highCardinality(observationContext, "langfuse.trace.tags")).isEqualTo("chat");
                    assertThat(highCardinality(observationContext, "langfuse.tags")).isEqualTo("chat");
                });
    }

    // ---------- 脚手架 ----------

    private ServerRequestObservationContext httpContext(String method, String path, Map<String, String> headers) {
        MockServerHttpRequest.BaseBuilder<?> builder = switch (method) {
            case "GET" -> MockServerHttpRequest.get(path);
            case "OPTIONS" -> MockServerHttpRequest.options(path);
            default -> MockServerHttpRequest.post(path);
        };
        headers.forEach(builder::header);
        return new ServerRequestObservationContext(builder.build(), new MockServerHttpResponse(), new HashMap<>());
    }

    private static String highCardinality(Context context, String key) {
        for (KeyValue kv : context.getHighCardinalityKeyValues()) {
            if (key.equals(kv.getKey())) {
                return kv.getValue();
            }
        }
        return null;
    }
}
