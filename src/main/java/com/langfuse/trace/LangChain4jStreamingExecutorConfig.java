package com.langfuse.trace;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.Map;

/**
 * 覆盖 langchain4j 各 provider starter 的流式 executor，注入 MDC + OTel context 传播装饰器。
 *
 * <p><b>背景</b>：各 streaming ChatModel 的 LLM 调用（含 {@code ChatModelListener.onRequest}）
 * 在其专用 executor 线程（openai → {@code LangChain4j-OpenAI-N}）上执行。provider starter 默认的
 * {@code *TaskExecutorWithContextPropagation} 虽挂 {@code ContextPropagatingTaskDecorator}，但实测
 * MDC 未传播到该线程（ContextRegistry 捕获时机不可靠），导致 LLM gen_ai span 无法归属应用 traceId。</p>
 *
 * <p><b>修复</b>：注册与 provider starter 同名的 executor bean（provider 侧声明
 * {@code @ConditionalOnMissingBean(name = ...)}），注入 {@link #tracePropagationDecorator()}，
 * 在提交时显式捕获 OTel Context 与 MDC、任务内恢复——LLM listener 从 MDC 读到 traceId
 * 合成父上下文，与 HTTP span 同 trace。</p>
 *
 * <p><b>装配顺序</b>：provider 的 AutoConfig 靠 {@code @ConditionalOnMissingBean} 退避，因此本类
 * 必须<b>先于</b>它们注册；用 {@link AutoConfiguration#beforeName()} 显式声明，不依赖自动装配
 * 兜底的类名字母序（provider 换包名/换模块即失效，且冲突时报 BeanDefinitionOverrideException）。</p>
 *
 * <p><b>条件装配</b>：每个 bean 方法各自按 provider 模型类是否存在决定是否注册（类级条件曾导致
 * 只支持 openai、ollama 整类被跳过）；用户自定义同名 bean 时本类退避。</p>
 */
@Slf4j
@AutoConfiguration(beforeName = {
        "dev.langchain4j.openai.spring.AutoConfig",
        "dev.langchain4j.ollama.spring.AutoConfig"})
public class LangChain4jStreamingExecutorConfig {

    /** openai 流式 chat model（条件探测用类名，不加载类） */
    private static final String OPEN_AI_CHAT_MODEL = "dev.langchain4j.model.openai.OpenAiChatModel";

    /** ollama 流式 chat model（条件探测用类名，不加载类） */
    private static final String OLLAMA_CHAT_MODEL = "dev.langchain4j.model.ollama.OllamaChatModel";

    /** bean 名必须与 provider starter 的 {@code @Qualifier}/{@code @Bean} 名一致 */
    private static final String OPEN_AI_TASK_EXECUTOR = "openAiStreamingChatModelTaskExecutor";

    private static final String OLLAMA_TASK_EXECUTOR = "ollamaStreamingChatModelTaskExecutor";

    @Bean(name = OPEN_AI_TASK_EXECUTOR)
    @ConditionalOnClass(name = OPEN_AI_CHAT_MODEL)
    @ConditionalOnMissingBean(name = OPEN_AI_TASK_EXECUTOR)
    public AsyncTaskExecutor openAiStreamingChatModelTaskExecutor() {
        return streamingExecutor("LangChain4j-OpenAI-");
    }

    @Bean(name = OLLAMA_TASK_EXECUTOR)
    @ConditionalOnClass(name = OLLAMA_CHAT_MODEL)
    @ConditionalOnMissingBean(name = OLLAMA_TASK_EXECUTOR)
    public AsyncTaskExecutor ollamaStreamingChatModelTaskExecutor() {
        return streamingExecutor("LangChain4j-Ollama-");
    }

    /** 构建带线程前缀的流式 executor：提交时捕获、任务内恢复 MDC + OTel Context */
    private AsyncTaskExecutor streamingExecutor(String threadNamePrefix) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix(threadNamePrefix);
        executor.setQueueCapacity(0);
        executor.setTaskDecorator(tracePropagationDecorator());
        log.info("langchain4j streaming executor overridden with MDC+OTel context propagation: {}", threadNamePrefix);
        return executor;
    }

    /**
     * 任务装饰器：在提交线程（boundedElastic，MDC/OTel context 已由 Spring 自动 context
     * propagation 恢复）捕获 OTel Context 与 MDC 副本，任务在模型 executor 线程执行前恢复——
     * 模型 executor 非 Reactor 线程，自动传播覆盖不到，需显式装饰。
     */
    private static TaskDecorator tracePropagationDecorator() {
        return task -> {
            Context otelCtx = Context.current();
            Map<String, String> mdc = MDC.getCopyOfContextMap();
            return () -> {
                Map<String, String> previous = MDC.getCopyOfContextMap();
                try (Scope scope = otelCtx.makeCurrent()) {
                    if (mdc != null) {
                        MDC.setContextMap(mdc);
                    }
                    task.run();
                } finally {
                    if (previous != null) {
                        MDC.setContextMap(previous);
                    } else {
                        MDC.clear();
                    }
                }
            };
        };
    }
}
