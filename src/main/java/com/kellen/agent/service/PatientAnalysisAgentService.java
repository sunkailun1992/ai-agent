package com.kellen.agent.service;

import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.TrafficGovernanceContext;

import com.kellen.agent.config.AgentProperties;
import com.kellen.agent.dto.AgentChatRequest;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import com.kellen.agent.dto.MediaInput;
import com.kellen.agent.memory.MemoryAgentClient;
import com.kellen.agent.security.AgentRequestIdentity;
import com.kellen.rpc.memory.MemoryRetrievalRpcDTO;
import com.kellen.rpc.memory.MemoryRetrievalRpcRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.MimeType;
import org.springframework.util.MimeTypeUtils;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;

import java.net.MalformedURLException;
import java.net.URI;
import java.util.List;
import java.util.function.Supplier;

/**
 * 患者分析 Agent。
 *
 * <p>该 Agent 只负责模型执行。调用方需要提前完成用户鉴权、文件授权、
 * 展示历史和审计落库；患者记忆由本服务通过 ai-memory RPC 召回。</p>
 */
@Service
public class PatientAnalysisAgentService {

    private static final Logger log = LoggerFactory.getLogger(PatientAnalysisAgentService.class);

    private final AiChatClientProvider aiChatClientProvider;
    private final AiPromptProvider promptProvider;
    private final AiModelCallObserver modelCallObserver;
    private final MemoryAgentClient memoryAgentClient;
    private final AgentProperties.AttachmentProperties attachment;

    /**
     * 给 Spring 用：取附件的超时取 {@code ai.agent.attachment.*}。
     *
     * @param aiChatClientProvider 模型客户端
     * @param promptProvider       Prompt 来源
     * @param modelCallObserver    模型调用观测
     * @param memoryAgentClient    ai-memory 客户端
     * @param properties           Agent 配置
     */
    @Autowired
    public PatientAnalysisAgentService(AiChatClientProvider aiChatClientProvider,
                                       AiPromptProvider promptProvider,
                                       AiModelCallObserver modelCallObserver,
                                       MemoryAgentClient memoryAgentClient,
                                       AgentProperties properties) {
        this(aiChatClientProvider, promptProvider, modelCallObserver, memoryAgentClient, properties.attachment());
    }

    /**
     * 不经 Spring 构造时用：取附件用缺省超时，连接 5 秒、读 15 秒。
     *
     * @param aiChatClientProvider 模型客户端
     * @param promptProvider       Prompt 来源
     * @param modelCallObserver    模型调用观测
     * @param memoryAgentClient    ai-memory 客户端
     */
    public PatientAnalysisAgentService(AiChatClientProvider aiChatClientProvider,
                                       AiPromptProvider promptProvider,
                                       AiModelCallObserver modelCallObserver,
                                       MemoryAgentClient memoryAgentClient) {
        this(aiChatClientProvider, promptProvider, modelCallObserver, memoryAgentClient,
                AgentProperties.AttachmentProperties.DEFAULTS);
    }

    private PatientAnalysisAgentService(AiChatClientProvider aiChatClientProvider,
                                        AiPromptProvider promptProvider,
                                        AiModelCallObserver modelCallObserver,
                                        MemoryAgentClient memoryAgentClient,
                                        AgentProperties.AttachmentProperties attachment) {
        this.aiChatClientProvider = aiChatClientProvider;
        this.promptProvider = promptProvider;
        this.modelCallObserver = modelCallObserver;
        this.memoryAgentClient = memoryAgentClient;
        this.attachment = attachment;
    }

    /**
     * 流式执行患者分析。
     *
     * @param request Agent 请求。
     * @return 模型输出文本流。
     */
    public Flux<String> stream(AgentChatRequest request) {
        // 灰度凭证、流量治理上下文（发布版本、泳道）与链路都只在接口线程上；取记忆在另一个线程上做，这里先取好再带过去。
        CanaryContext.Snapshot canary = CanaryContext.get();
        TrafficGovernanceContext.Snapshot traffic = TrafficGovernanceContext.get();
        Context parent = Context.current();
        AgentRequestIdentity identity = AgentRequestIdentity.current(request);
        return Flux.defer(() -> {
            // 订阅线程可能已属于另一请求，observer 必须在原入口 Context 下装配后立即恢复。
            try (Scope ignored = parent.makeCurrent()) {
                String message = requiredText(request.message(), "message");
                AiChatClientProvider.CurrentClient currentClient = aiChatClientProvider.selection(request.provider());
                return modelCallObserver.observePromptStream(currentClient.provider(), currentClient.model(), "patient_analysis",
                        () -> systemPrompt(request.systemPrompt()), prompt -> {
                    ChatClient.ChatClientRequestSpec spec = currentClient.chatClient()
                            .prompt()
                            .system(prompt.template())
                            .user(user -> {
                                user.text(CanaryContext.callWith(canary, () -> withTraffic(traffic, () -> userText(request, message, identity))));
                                media(request.effectiveAttachments()).forEach(item -> user.media(item.mimeType(), item.resource()));
                            });
                    return spec.stream().chatResponse();
                }).mapNotNull(response -> response.getResult() == null ? null : response.getResult().getOutput().getText())
                        .filter(StringUtils::hasLength)
                        .doOnError(exception -> log.warn("患者分析 Agent 调用失败，由 HTTP 边界返回固定错误事件"));
            }
        });
    }

    /** 同 {@link CanaryContext#callWith}：只在实际执行线程上同步做 action 时带上入口的流量治理上下文，做完恢复线程原有的值。 */
    private static <T> T withTraffic(TrafficGovernanceContext.Snapshot traffic, Supplier<T> action) {
        TrafficGovernanceContext.Snapshot previous = TrafficGovernanceContext.get();
        TrafficGovernanceContext.set(traffic);
        try {
            return action.get();
        } finally {
            TrafficGovernanceContext.set(previous);
        }
    }

    private AiPromptSnapshot systemPrompt(String requestedPrompt) {
        if (StringUtils.hasText(requestedPrompt)) {
            return new AiPromptSnapshot("caller", "unknown", "caller", requestedPrompt.trim());
        }
        return promptProvider.snapshot(AiPromptProvider.PATIENT_ANALYSIS_SYSTEM);
    }

    private String userText(AgentChatRequest request, String message, AgentRequestIdentity identity) {
        StringBuilder builder = new StringBuilder(message);
        MemoryRetrievalRpcDTO memory = retrieveMemory(request, message, identity);
        appendBlock(builder, "患者记忆上下文", memory.getContext());
        appendBlock(builder, "历史上下文", request.historyContext());
        appendBlock(builder, "知识库检索上下文", request.ragContext());
        appendBlock(builder, "本轮补充要求", request.instruction());
        return builder.toString();
    }

    private MemoryRetrievalRpcDTO retrieveMemory(AgentChatRequest request, String message, AgentRequestIdentity identity) {
        MemoryRetrievalRpcRequest memoryRequest = new MemoryRetrievalRpcRequest();
        memoryRequest.setCaller(StringUtils.hasText(request.caller()) ? request.caller().trim() : "ai-agent");
        memoryRequest.setPurpose("patient_analysis");
        memoryRequest.setTraceId(request.traceId());
        memoryRequest.setUserId(request.userId());
        memoryRequest.setTenantId(request.tenantId());
        memoryRequest.setSourceTenantId(request.sourceTenantId());
        memoryRequest.setPatientId(request.patientId());
        memoryRequest.setConversationId(request.conversationId());
        memoryRequest.setQuery(message);
        memoryRequest.setMaxItems(8);
        memoryRequest.setMaxTokens(1000);
        memoryRequest.setIncludeArchived(false);
        memoryRequest.setAllowSensitive(false);
        return modelCallObserver.observeStep("memory.retrieve", () -> {
            MemoryRetrievalRpcDTO response;
            if (identity == null) {
                response = new MemoryRetrievalRpcDTO();
                response.setEnabled(false); response.setContext("");
                response.setMessage("memory disabled or missing trusted identity");
            } else {
                response = memoryAgentClient.retrieve(memoryRequest, identity);
            }
            String outcome = response == null ? "error" : !response.isEnabled()
                    ? "memory retrieval failed".equals(response.getMessage()) ? "unavailable" : "disabled"
                    : response.isMatched() ? "matched" : "empty";
            var span = io.opentelemetry.api.trace.Span.current();
            span.setAttribute("business.outcome", outcome);
            if ("error".equals(outcome) || "unavailable".equals(outcome)) {
                span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR);
            }
            return response;
        });
    }

    private void appendBlock(StringBuilder builder, String title, String content) {
        if (StringUtils.hasText(content)) {
            builder.append("\n\n[").append(title).append("]\n").append(content.trim());
        }
    }

    private List<AgentMedia> media(List<MediaInput> inputs) {
        return inputs.stream()
                .filter(input -> StringUtils.hasText(input.url()) && StringUtils.hasText(input.mimeType()))
                .map(this::toMedia)
                .toList();
    }

    private AgentMedia toMedia(MediaInput input) {
        try {
            URI uri = URI.create(input.url().trim());
            if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
                throw new IllegalArgumentException("unsupported media url scheme: " + uri.getScheme());
            }
            MimeType mimeType = MimeTypeUtils.parseMimeType(input.mimeType().trim());
            return new AgentMedia(mimeType,
                    new TimeoutUrlResource(uri.toURL(), attachment.connectTimeout(), attachment.readTimeout()));
        } catch (MalformedURLException | IllegalArgumentException exception) {
            throw new IllegalArgumentException("invalid media input: " + safeName(input), exception);
        }
    }

    private String safeName(MediaInput input) {
        return StringUtils.hasText(input.originalName()) ? input.originalName().trim() : input.url();
    }

    private String requiredText(String value, String field) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value.trim();
    }

    private record AgentMedia(MimeType mimeType, TimeoutUrlResource resource) {
    }
}
