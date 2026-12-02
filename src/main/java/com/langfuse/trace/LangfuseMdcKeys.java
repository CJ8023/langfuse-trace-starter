package com.langfuse.trace;

/**
 * MDC 键常量（观察层与业务层共享的唯一事实来源）。
 *
 * <p>从原 {@code TraceContextConfig} 拆出：starter 内的 convention/listener 读取，
 * 业务侧（TraceHeaderFilter 建壳、LangfusePromptService 提示词关联）写入。两端引用同一
 * 常量，避免字符串漂移。</p>
 */
public final class LangfuseMdcKeys {

    /** MDC 键：与日志 pattern {@code %X{traceId:-}} 对齐（micrometer-tracing 在 observation scope 打开时写入） */
    public static final String TRACE_ID_KEY = "traceId";

    /** MDC 键：请求模式标记（chat/rag/agent/workflow），由各模式入口写入，经 TaskDecorator 传播到 LLM 线程；LLM trace 命名前缀用 */
    public static final String LANGKFUSE_MODE_KEY = "langfuse.trace.mode";

    /** MDC 键：用户原始 query（v3 trace 级 input 的来源 + 日志/跨线程透传；v4 列表列另由根
     *  observation 承载，见 {@link RequestTrace#recordObservationInput}） */
    public static final String LANGKFUSE_INPUT_KEY = "langfuse.trace.input";

    /** MDC 键：本次请求使用的 Langfuse 提示词名称（PromptRecordingConvention 读取，关联 generation 到模板） */
    public static final String LANGKFUSE_PROMPT_NAME_KEY = "langfuse.prompt.name";

    /** MDC 键：本次请求使用的 Langfuse 提示词版本（PromptRecordingChatModelListener 读，写 OTel 数值 span 属性） */
    public static final String LANGKFUSE_PROMPT_VERSION_KEY = "langfuse.prompt.version";

    /** MDC 键：内部 LLM 调用标记——值 = 调用原因（记忆压缩摘要 "summary" 等）。convention 据此：
     *  span 名 = 原因、不写 trace 列表列（langfuse.trace.*）、gen_ai 详情保留。null/空 = 非内部调用 */
    public static final String INTERNAL_OBSERVATION_KEY = "langfuse.internal-observation";

    private LangfuseMdcKeys() {
    }
}
