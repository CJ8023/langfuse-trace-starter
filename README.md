# langfuse-trace-spring-boot-starter

Langchain4j 应用接入 [Langfuse](https://langfuse.com)（LLM 可观测平台）的 **Spring Boot Starter**。
从 `langchain4j-ddd-service` 的 `shared.observation` 包抽取、解耦后封装为独立组件，
**开箱即用、可整体迁移到相同版本基线（Spring Boot 3.5.x / langchain4j 1.18.1 / langgraph4j 1.8.24）的其他项目**。

- 坐标：`com.cj:langfuse-trace-spring-boot-starter:2.0.1`
- 代码包：`com.langfuse.trace.*`

---

## 目录

- [背景](#背景)
- [适配版本](#适配版本)
- [Langfuse v3 / v4 双写兼容](#langfuse-v3--v4-双写兼容)
- [技术实现](#技术实现)
  - [整体架构](#整体架构)
  - [核心类职责](#核心类职责)
  - [trace 上下文三通道](#trace-上下文三通道)
  - [跨线程传播三层](#跨线程传播三层)
  - [流式桥接：观测与事件协议解耦](#流式桥接观测与事件协议解耦)
  - [自动装配机制](#自动装配机制)
- [使用方式](#使用方式)
  - [1. 引入依赖](#1-引入依赖)
  - [2. 配置 yml](#2-配置-yml)
  - [3. 流式响应接入（SSE 薄封装）](#3-流式响应接入sse-薄封装)
  - [4. 图编排（langgraph4j，可选）](#4-图编排langgraph4j可选)
  - [5. 提示词模板关联（可选 SPI）](#5-提示词模板关联可选-spi)
  - [6. 验证](#6-验证)
- [常见问题](#常见问题)
- [发版检查清单](#发版检查清单)

---

## 背景

Langfuse 官方通过 **OTLP + OpenTelemetry 语义约定**接入 trace。langchain4j 应用直接接入需要大量样板代码：

1. HTTP 层：为每个请求创建 HTTP observation、回传 `X-Trace-Id`，并按业务端点打 `langfuse.trace.tags`；
2. 模型层：注册 `ChatModelListener` 产出 `gen_ai.*` 语义 span，并写 `langfuse.trace.name/input/output`（v3 兼容；v4 列表列另写根 observation）、关联提示词模板版本；
3. 线程传播：langchain4j 流式模型在独立 executor 线程、RAG/图节点在 `boundedElastic` 线程执行——**MDC 与 OTel Context 必须手动跨线程投影**，否则 trace 断链、命名模式丢失；
4. 图编排：langgraph4j 每个节点需开启 span observation（HITL 审批等异步 resume 场景尤其关键）；
5. 流式响应：SSE 事件流中要持续携带 trace 上下文。

本 Starter 将这些能力**组件化、参数化（配置外置）**，宿主项目只需：
- 引入依赖 + 配置 `langfuse.trace.*`；
- 流式接口套一层 SSE 薄封装；
- （可选）写入 3 个 MDC 键关联 Langfuse Prompt 模板。

> 背景细节：早期版本中 Langfuse 出现「trace 名被后到节点覆盖」「trace 消失」等问题，
> 根因即**摘要压缩线程 MDC 未投影**导致命名模式缺省为 `chat`。本组件在
> `TraceSpanSupport.TraceExecution` 中实现了 OTel Context + MDC 双投影修复（见「跨线程传播」）。

---

## 适配版本

| 依赖 | 版本 | 说明 |
|---|---|---|
| Java | **17** | 编译目标 |
| Maven | **≥ 3.6.3** | Spring Boot 3.5.x 的 compiler plugin 要求；3.3.9 会直接构建失败 |
| Spring Boot | **3.5.16**（3.5.x） | 父 POM + Actuator |
| langchain4j | **1.18.1** | BOM 统一管理，`langchain4j-observation` / `langchain4j-core`；provider spring starter 为 `1.18.1-beta28` |
| langgraph4j | **1.8.24** | 可选，与 langchain4j 1.18.1 精确匹配 |
| OpenTelemetry | **1.49.0** | `opentelemetry-exporter-otlp`，与 Spring Boot 3.5.16 BOM 对齐 |
| micrometer | — | `micrometer-tracing-bridge-otel`（版本由 Boot BOM 管理） |

> 依赖版本均在 `pom.xml` `<properties>` 显式声明，迁移时如需升级请整体对齐上述基线。

> **流式 executor 覆盖：OpenAI + Ollama**：`LangChain4jStreamingExecutorConfig` 覆盖
> `openAiStreamingChatModelTaskExecutor` 与 `ollamaStreamingChatModelTaskExecutor`（修复 provider 默认
> executor 的 MDC 未传播、gen_ai span 无法归属应用 traceId 的问题）；bean 方法各自按模型类是否存在
> 生效，并通过 `@AutoConfiguration(beforeName = ...)` 显式先于 provider 的 `AutoConfig` 注册，
> 不依赖自动装配的类名字母序。**其他 provider（xinference 等）仍需按同款 `TaskDecorator` 模式自行
> 覆盖对应流式 executor**（仿 `LangChain4jStreamingExecutorConfig` 加一个 bean 方法即可）；若想保留
> provider 原生 executor，自行声明同名 bean 即可让 starter 退避。

---

## Langfuse v3 / v4 双写兼容

Langfuse v4 改为 **observations-first 数据模型**：不再有独立 trace 实体，trace 只是同一 `trace_id`
下 observation 的逻辑分组；trace 级属性（user/session/tags 等）需要落在每个需要筛选的 span 上。
本 Starter 2.0.1 采用 **v3/v4 属性双写（超集）**：同一份 OTLP 数据同时满足两代数据模型，v3 与 v4
服务端各取所需字段；出站头 `x-langfuse-ingestion-version: 4` 可**无条件**携带（v3 服务端忽略未知头，
仍走 v3 入库；v4 服务端据此走新数据模型 + 实时入库）。对照官方
[OTel 属性映射](https://langfuse.com/integrations/native/opentelemetry#property-mapping)：

| 数据 | v3 取哪条 | v4 取哪条 | 本 Starter 写法 |
|---|---|---|---|
| 整体 Input/Output | trace 级 `langfuse.trace.input/output` | 根 observation 的 `langfuse.observation.input/output` | **两处都写**：generation 写 trace 级；`RequestTrace.recordObservationInput/Output` 写 HTTP 根 span（流式由 `Bridge.complete(input, …)` / `Bridge.output(text)` 触发） |
| operation IO | `gen_ai.prompt/completion` | 同（优先级低于 observation.input） | generation 用 `gen_ai.prompt/completion`（结构化消息，**不写** observation.input 以免盖掉消息数组） |
| trace 名 | `langfuse.trace.name`（任一 span） | 同 | `PromptRecordingConvention` 写 `模式前缀 + 模型名`；内部调用（记忆压缩等）不写，避免覆盖 |
| tags | `langfuse.tags`（1.x 线上验证） | `langfuse.trace.tags` | HTTP observation 上**两个名字都写**；不认的一方落到 `metadata.attributes`，无害 |
| session/user | `session.id` / `langfuse.user.id` | 同 | HTTP observation 上写（`X-Session-Id` / `X-User-Id`） |
| observation 类型 | 同一套 observation 类型 | 认可值 `span/generation/tool/retriever/…` | generation / tool / **retriever** / span（node）；v3 若不认 `retriever` 回落为 span，与旧行为等价 |
| prompt 关联 | `langfuse.prompt.name` + `langfuse.prompt.version`（数值） | 同 | convention + listener 写（版本号走 OTel 数值属性） |
| OTLP 头 | 忽略 | `x-langfuse-ingestion-version: 4`（不加则直连数据**延迟最多 10 分钟**，且不进 v2 API） | 宿主在 `management.otlp.tracing.headers` 配置（见下方 yml 示例），可无条件携带 |

> **v3 侧需 canary 验证一次**：v3 服务端对未知 `x-langfuse-ingestion-version` 头应为无操作（HTTP 层忽略，
> 该头由 v4 引入），建议用一条 canary trace 同时打本地 v3（docker tag 3）与一个 v4 实例确认。

> **已知边界（需宿主补齐）**：v4 建议用 OTel Baggage + `BaggageSpanProcessor` 把 user/session/tags/trace_name
> 复制到**每个** span 以支持按 observation 筛选。本 Starter 只把 trace 级属性写在 HTTP 根 span（及
> generation 的 trace 名）上——starter 手工创建的 observation 未复制这些属性；若要按 observation 维度
> 筛选，宿主可注册 Spring Boot 3.5 暴露的 `SpanProcessor` bean（`BaggageSpanProcessor` 等价实现）配合
> 在请求入口设置 baggage。v3 不受影响（trace 级属性写在任一 span 即可）。

---

---

## 技术实现

### 整体架构

```
浏览器/客户端
   │  HTTP + X-Trace-Id ←————————————（响应头回传）
   ▼
WebFlux 过滤器链
   ├─ TraceHeaderFilter         生成/传递 RequestTrace（Reactor context），X-Trace-Id 回传
   ├─ langfuseSessionFilter     X-Session-Id/X-User-Id → session.id/langfuse.user.id，路径→tags
   └─ langfuseHttpExcludePredicate   exclude-uris 边界排除 + OPTIONS 跳过
   ▼
业务 Service（Reactor 管道，traceId 自动传播）
   ├─ SseObservationStreamBridges.bridge(...)  流式调用（观测桥接，SSE 协议在业务侧）
   ├─ GenAiObservationRecorder                 工具/节点/检索手动观测
   └─ langgraph4j（GraphTracePropagation）      图节点 wrap-hook（span 树 + MDC）
   ▼
ChatModelListener（自动装配）
   └─ PromptRecordingChatModelListener + PromptRecordingConvention
        gen_ai.* span / langfuse.trace.name/input/output（v3）+ 根 observation IO（v4）/ prompt 模板版本
   ▼
micrometer-tracing-bridge-otel → opentelemetry-exporter-otlp → Langfuse OTLP 端点
```

### 核心类职责

| 类 | 职责 |
|---|---|
| `RequestTrace` | trace 上下文三通道载体：Reactor context（`apiReq`）→ RunnableConfig.metadata（`api.req`）→ 方法参数/闭包；记录 traceId / OTel Context / 模式 / 输入 / 会话 ID；`capture()` 捕获调用线程 OTel Context + MDC；`recordObservationInput/Output` 把整体 IO 写到根 observation（v4 列表列） |
| `TraceSpanSupport` | 观测执行器：`currentOrSyntheticScope`（无父 span 时合成远端父）、`reactorObservationScope`（Reactor 信号路径建 Observation.Scope）、`captureTrace`；内部 `TraceExecution` 提供 **OTel Context + MDC 双投影** |
| `TraceHeaderFilter` | WebFlux `WebFilter`：拦截请求 → `buildShell` 建 `RequestTrace` → `contextWrite(apiReq)` → 响应 `beforeCommit` 回传 `X-Trace-Id`/`traceparent`；降级链：当前 span → MDC `traceId` |
| `PromptRecordingConvention` | `DefaultChatModelConvention` 子类：写 `gen_ai.prompt/completion`、`langfuse.trace.name/input/output`（v3 兼容）、`gen_ai.usage.*`、`langfuse.prompt.name`；trace 名前缀读 MDC `langfuse.trace.mode`（缺省 `chat`）；**不写** `langfuse.observation.input/output`（会盖掉结构化消息） |
| `PromptRecordingChatModelListener` | `ChatModelListener`：`onRequest` 开启 scope + 记录 prompt 版本属性，`onResponse/onError` 关闭 |
| `InternalChatModel` | 内部 LLM 调用装饰器（记忆压缩摘要等）：委托调用期间写 `langfuse.internal-observation` MDC 标记，convention 据此把 span 名改为原因、跳过 trace 列表列；`provider/listeners/capabilities/defaultRequestParameters` 全部透传 |
| `GenAiObservationRecorder` | 手动观测：工具调用（`startTool/endTool/observeTool/abortTools`）、图节点（`startNode/endNode`）、检索（`ContentRetrieverListener`）；`langfuse.observation.type` 取 v4 认可值（tool/span/retriever） |
| `ObservationStreamBridges` | **泛型流式桥接** `bridge(Consumer<Bridge<S>>)` 返回 `Flux<S>`：`boundedElastic` 订阅 + 信号路径建 Observation.Scope；`complete()` 补全输入并写根 observation，`output()` 写整体输出；与具体事件协议解耦 |
| `GraphTracePropagation` | langgraph4j 工具类：`captureTo`（写 `RunnableConfig.metadata`）、`nodeWrapHook`（节点线程恢复 span 树 + MDC）、`nodeObservationHook`（节点 span）、`observationInput`（HITL 审批审计） |
| `LangChain4jStreamingExecutorConfig` | 覆盖 OpenAI / Ollama 流式模型的 `*StreamingChatModelTaskExecutor` bean：`TaskDecorator` 提交时捕获 OTel Context + MDC，任务内恢复；显式先于 provider `AutoConfig` 装配 |
| `LangfuseTraceProperties` | `@ConfigurationProperties(prefix = "langfuse.trace")`：排除 URI、路径前缀列表→模式+标签组合（`uriMappings`，内嵌 `uris`/`mode`/`tag`） |
| `LangfuseMdcKeys` | MDC 键常量唯一事实来源（traceId / mode / input / prompt.name / prompt.version） |
| `LangfuseTraceAutoConfiguration` | 自动装配入口：5 个 bean（见「自动装配机制」） |

### trace 上下文三通道

`RequestTrace` 通过三条通道跨异步边界传递（按场景择优）：

1. **Reactor context**（键 `apiReq`）：主请求 → 业务 Service → 流式 `Flux` 信号路径，由 Spring Boot 自动 context propagation 贯穿；
2. **RunnableConfig.metadata**（键 `api.req`）：图编排模式，`GraphTracePropagation.captureTo` 写入，节点线程内读取；
3. **方法参数/闭包**：工具回调、记忆压缩 lambda、HITL 审批 resume 等无法走前两通道的场景。

父上下文解析（`resolveTraceId`）：
- 有真实 HTTP 父 span → 复用其 traceId；
- 无（如后台任务、摘要线程）→ 由 traceId 合成远端父（`0000000000000001`），避免孤儿 span；
- 仍无 traceId → 跳过观测（防污染）。

### 跨线程传播三层

| 层 | 机制 | 场景 |
|---|---|---|
| 1. Reactor 信号路径 | Spring Boot 自动 context propagation | 主流程、流式 `Flux` 内 |
| 2. 模型 executor 线程 | `LangChain4jStreamingExecutorConfig` 的 `TaskDecorator`（bean 名 `openAiStreamingChatModelTaskExecutor` / `ollamaStreamingChatModelTaskExecutor`） | 流式 LLM 调用线程 |
| 3. 业务自建线程 | `TraceExecution` / `GraphTracePropagation.nodeWrapHook` 的 **OTel Context + MDC 双投影** | `boundedElastic`、图节点线程 |

`TraceExecution.execute()` 关键实现（阶段一修复的核心）：

```java
Map<String, String> previous = MDC.getCopyOfContextMap();
try (Scope ignored = captured.makeCurrent()) {
    captured.toMdc();          // 投影 mode/input/traceId 到 MDC
    return supplier.get();
} finally {
    if (previous == null) MDC.clear();
    else MDC.setContextMap(previous);   // 还原调用线程 MDC，避免污染
}
```

### 流式桥接：观测与事件协议解耦

`ObservationStreamBridges` 只负责 **trace 上下文传播**，不感知业务事件协议：

```java
public static <S> Flux<S> bridge(Consumer<Bridge<S>> starter)
public static final class Bridge<S> {
    public FluxSink<S> sink();
    public String traceId();
    public RequestTrace requestTrace();
    public void complete(String input, String conversationId);  // 入口补全 + MDC 投影 + 根 observation input
    public void output(String text);                            // 整体输出写根 observation（v4 trace Output）
}
```

SSE 事件协议（`delta/done/error`、`SseEvent`/`SseEventFlux`）留在业务侧薄封装
（如 `SseObservationStreamBridges`），调用方式：

```java
Flux<StreamEvent> flux = SseObservationStreamBridges.bridge(bridge -> {
    bridge.complete(input, conversationId);
    chatModel.chat(chatRequest, handler -> handler
            .onPartialResponse(text -> bridge.delta(text))
            .onCompleteResponse(resp -> bridge.done(resp, conversationId))
            .onError(err -> bridge.error(err)));
});
```

### 自动装配机制

通过 `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports` 注册：

```text
com.langfuse.trace.LangfuseTraceAutoConfiguration
com.langfuse.trace.LangChain4jStreamingExecutorConfig
```

`LangfuseTraceAutoConfiguration` 装配 5 个 bean：

| Bean | 条件 | 作用 |
|---|---|---|
| `observationChatModelListener` | `@ConditionalOnClass(ChatModelListener)` + `@ConditionalOnMissingBean` | 模型级 gen_ai 观测 |
| `genAiObservationRecorder` | 同上 | 工具/节点/检索手动观测 |
| `langfuseHttpExcludePredicate` | — | HTTP observation 排除（exclude-uris + OPTIONS） |
| `langfuseSessionFilter` | — | `ObservationFilter`：HTTP observation 上写 `session.id` / `langfuse.user.id` / `langfuse.trace.tags` |
| `traceHeaderFilter` | `@ConditionalOnWebApplication(type = REACTIVE)` + `@ConditionalOnMissingBean` | `X-Trace-Id` / `traceparent` 回传 |

`LangChain4jStreamingExecutorConfig` 以 `@AutoConfiguration(beforeName = ...)` 先于 provider 的 `AutoConfig`
注册，并按 bean 方法上的 `@ConditionalOnClass(name = "dev.langchain4j.model.openai.OpenAiChatModel")` /
`...OllamaChatModel` 条件生效（未引入对应 provider 时自动跳过）；langgraph4j 为 optional 依赖，未引入时相关类不加载。

---

## 使用方式

### 1. 引入依赖

```xml
<dependency>
    <groupId>com.cj</groupId>
    <artifactId>langfuse-trace-spring-boot-starter</artifactId>
    <version>2.0.1</version>
</dependency>
```

> Starter 已传递：`spring-boot-starter-webflux`、`spring-boot-starter-actuator`、`micrometer-tracing-bridge-otel`、
> `opentelemetry-exporter-otlp`、`langchain4j-observation`、`langchain4j-core`（langgraph4j 为 optional）。
> 宿主无需重复声明上述依赖，但需要自己引入 `spring-boot-starter-webflux` 之前的业务栈（Web 应用本身）。

### 2. 配置 yml

```yaml
management:
  tracing:
    sampling:
      probability: 1.0          # 生产可按需调低

langfuse:
  trace:
    # 不追踪的 URI（路径边界匹配：精确命中或其子路径；高频管理端点，无 AI 语义）
    exclude-uris:
      - /api/health
      - /actuator
    # 请求路径前缀列表 → 模式+标签组合（LLM trace 名前缀 + Langfuse tags；同一模式可对应多个 uri，最长前缀匹配，未命中不设前缀/标签）
    uri-mappings:
      - uris:
          - /api/chat
        mode: chat
        tag: chat
      - uris:
          - /api/rag
        mode: rag
        tag: rag
      - uris:
          - /api/agent
        mode: agent
        tag: agent
      - uris:
          - /api/graph
        mode: workflow
        tag: graph
      - uris:
          - /api/structured
        mode: structured     # 仅设模式，不设标签
```

OTLP 导出端点按环境配置（在宿主的 application-dev/prod.yml，Spring Boot 3.5 使用 `management.otlp.tracing.*`）：

```yaml
management:
  tracing:
    enabled: true                # 关闭 tracing 用 management.tracing.enabled=false
  otlp:
    tracing:
      endpoint: ${LANGFUSE_OTLP_ENDPOINT:http://localhost:3000/api/public/otel/v1/traces}
      headers:
        Authorization: Basic ${LANGFUSE_AUTH:}
        # Langfuse v4：走 v4 数据模型 + 实时入库（不加此头直连 OTLP 的数据最多延迟 10 分钟）。
        # 可无条件携带：v3 服务端忽略未知头，仍按 v3 入库，故 v3/v4 共用一份配置
        x-langfuse-ingestion-version: "4"
```

> `uri-mappings` **无内置默认值，必须由调用方配置**；
> 未配置的路径 trace 名前缀/tags 不设置（`modeForPath`/`tagForPath` 返回 null）。

### 3. 流式响应接入（SSE 薄封装）

Starter 的桥接是泛型的，与 SSE 协议解耦。宿主在自己的 `shared.stream` 包实现薄封装：

```java
public final class SseObservationStreamBridges {
    public static Flux<StreamEvent> bridge(Consumer<Bridge> starter) {
        return ObservationStreamBridges.<StreamEvent>bridge(b -> starter.accept(new Bridge(b)));
    }
    public static final class Bridge {
        private final ObservationStreamBridges.Bridge<StreamEvent> delegate;
        public FluxSink<StreamEvent> sink() { return delegate.sink(); }
        public String traceId() { return delegate.traceId(); }
        public RequestTrace requestTrace() { return delegate.requestTrace(); }
        public void complete(String input, String conversationId) { delegate.complete(input, conversationId); }
        public void delta(String text) { /* sink().next(EVENT_DELTA, ...) */ }
        public void done(ChatResponse r, String conversationId) {
            delegate.output(r.aiMessage().text());   // v4：整体输出写根 observation
            /* sink().next(EVENT_DONE, ...); sink().complete(); */
        }
        public void error(Throwable t) { /* sink().next(EVENT_ERROR, ...); sink().error(t) */ }
    }
}
```

Service 中调用（完整示例见上方「流式桥接」小节）。

### 4. 图编排（langgraph4j，可选）

引入 `langgraph4j-core` 后，图节点自动获得 span + MDC 传播：

```java
// 运行时（如 GraphRunBridge）：把 RequestTrace 写入 RunnableConfig.metadata
RunnableConfig config = GraphTracePropagation.captureTo(
        RunnableConfig.builder().threadId(threadId), requestTrace).build();

// 组装图（如 WorkflowSupport）：注册两个 wrap-hook，注意顺序——先节点观测再上下文恢复
graph.addWrapCallNodeHook(GraphTracePropagation.nodeObservationHook(recorder));
graph.addWrapCallNodeHook(GraphTracePropagation.nodeWrapHook());
```

### 5. 提示词模板关联（可选 SPI）

Starter 通过 **MDC 键 SPI** 与宿主的 Langfuse Prompt 服务解耦（无编译期依赖）。宿主在请求内写入：

```java
MDC.put(LangfuseMdcKeys.LANGKFUSE_PROMPT_NAME_KEY, name);      // "langfuse.prompt.name"
MDC.put(LangfuseMdcKeys.LANGKFUSE_PROMPT_VERSION_KEY, version); // "langfuse.prompt.version"
```

`PromptRecordingConvention` / `PromptRecordingChatModelListener` 会自动将其写入 OTel 属性，
Langfuse 侧即可看到本次 LLM 调用使用的提示词模板名与版本。

### 6. 验证

1. 启动后访问业务端点，响应头应携带 `X-Trace-Id`；
2. 控制台日志按 `%X{traceId:-}` 渲染，同一次请求所有线程日志 traceId 一致（含流式 executor、图节点、摘要压缩线程）；
3. Langfuse 控制台 trace 列表的 Input/Output：v3 读 generation 上的 `langfuse.trace.input/output`，v4 读**根 observation**（HTTP span）——输入由 `Bridge.complete` 写入，输出由 `Bridge.output`（或 `RequestTrace.recordObservationOutput`）写入；按 `langfuse.trace.name` 前缀与 `tags` 能筛选到 LLM span、工具 span、节点 span；
4. 流式接口的 SSE 事件序列完整（delta/done/error），且单条 trace 内包含完整调用链；
5. v4 实例数据实时可见（未配 `x-langfuse-ingestion-version: 4` 时可能延迟至 10 分钟）；v3 实例不受该头影响、也无 4xx。

---

## 常见问题

| 现象 | 原因与处理 |
|---|---|
| trace 名被后到节点覆盖为 `chat xxx` | 跨线程 MDC 未投影，`langfuse.trace.mode` 缺省 `chat`。确认使用本组件的 `TraceExecution`/`nodeWrapHook`（已内置双投影）承载异步调用 |
| 某些节点无 TOOL/节点 span | OTLP 导出侧独立问题（span 关联丢失），先确认同一 traceId 下 span 是否已创建（`GenAiObservationRecorder` 有日志） |
| 图节点线程 trace 断链 | 确认已注册 `nodeWrapHook` 且顺序在 `nodeObservationHook` 之后 |
| `X-Trace-Id` 未回传 | 确认 `traceHeaderFilter` bean 存在（`@ConditionalOnWebApplication(REACTIVE)`）且非 `@ConditionalOnMissingBean` 冲突 |
| 升级版本后编译失败 | 严格对齐「适配版本」基线；langchain4j/langgraph4j 为强版本耦合；Maven 需 ≥ 3.6.3 |
| 非 OpenAI/Ollama provider 流式 trace 断链 | 当前 starter 覆盖 OpenAI 与 Ollama 流式 executor 的 MDC/OTel 传播；其他 provider 参照 `LangChain4jStreamingExecutorConfig` 的同款 `TaskDecorator` 模式加一个同名 bean 方法 |
| 浏览器读不到 `X-Trace-Id` / `traceparent` | CORS 默认不暴露自定义响应头，宿主需在 CORS 配置中 `exposedHeaders("X-Trace-Id", "traceparent")` |
| `traceparent` 有时不返回 | 仅在有真实 HTTP span（spanId 可用）时返回；只有 MDC traceId 的降级路径不发，避免输出非法值 |
| OTLP 数据在 v4 中延迟约 10 分钟/不进 v2 API | OTLP 导出头缺 `x-langfuse-ingestion-version: 4`（见「使用方式 2」）；v3 服务端忽略该头，可无条件携带 |
| v3 中 trace 列表 Input/Output 为空 | generation 上应写 `langfuse.trace.input/output`（本组件默认写；内部调用按设计不写）；确认 MDC `langfuse.trace.input` 或消息列表非空 |
| v4 trace 列表 Input/Output 为空 | 整体 IO 要写根 observation：流式 `Bridge.complete(input…)` + `Bridge.output(text)`；同步接口用 `RequestTrace.recordObservationInput/Output` |
| v4 中 tags 筛选不生效 | 1.x 只写 `langfuse.tags`，2.0.1 起双写 `langfuse.trace.tags`；且只写在 HTTP 根 span 上，按 observation 维度筛选需宿主按官方 Baggage 方案复制到所有 span |
| v4 中 retriever 观测被识别为普通 span | `langfuse.observation.type` 必须取认可值（`retriever` 而非 `retrieval`）；2.0.1 已修正 |

---

## 发版检查清单

- [ ] `pom.xml` `<version>` 升版
- [ ] README 顶部「坐标」与「引入依赖」两处版本号同步
- [ ] `mvn -B clean test` 全绿（需 Maven ≥ 3.6.3）
- [ ] 宿主 OTLP 导出头含 `x-langfuse-ingestion-version: 4`（v4 实时入库/新数据模型；v3 服务端忽略该头，可共用配置）
- [ ] `git tag <tag>` 并推送

