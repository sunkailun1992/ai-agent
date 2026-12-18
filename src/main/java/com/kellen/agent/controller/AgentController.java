package com.kellen.agent.controller;

import com.kellen.agent.dto.AgentChatRequest;
import com.kellen.agent.dto.AgentModelResponse;
import com.kellen.agent.service.AiChatClientProvider;
import com.kellen.agent.service.PatientAnalysisAgentService;
import com.kellen.http.sse.SseHeartbeat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

/**
 * Agent 执行层 HTTP 接口。
 */
@RestController
@RequestMapping("/api/agents")
public class AgentController {

    private final AiChatClientProvider aiChatClientProvider;
    private final PatientAnalysisAgentService patientAnalysisAgentService;

    public AgentController(AiChatClientProvider aiChatClientProvider,
                           PatientAnalysisAgentService patientAnalysisAgentService) {
        this.aiChatClientProvider = aiChatClientProvider;
        this.patientAnalysisAgentService = patientAnalysisAgentService;
    }

    /**
     * 查询 Agent 执行层默认模型。
     *
     * @return 默认模型信息。
     */
    @GetMapping(value = "/model", produces = MediaType.APPLICATION_JSON_VALUE)
    public AgentModelResponse model(@RequestParam(value = "provider", required = false) String provider) {
        AiChatClientProvider.CurrentClient currentClient = aiChatClientProvider.selection(provider);
        return new AgentModelResponse(currentClient.provider(), currentClient.model(), aiChatClientProvider.supportedProviders());
    }

    /**
     * 患者分析 Agent 流式接口。
     *
     * <p>收到请求就回响应头和第一行心跳（{@code :keep-alive} 注释，没有数据），之后每 15 秒一行，直到流结束
     * （服务间熔断设计稿“流式对话”）：调用方 ai 等响应头最多 8 秒、正文最多 45 秒没数据就断开，模型想得久时靠心跳分清“在想”和“卡死”。
     * 客户端按 SSE 标准忽略注释，只读 data 的旧调用方不受影响。</p>
     *
     * @param request 调用请求。
     * @param protocol 调用方要求的内部 SSE 协议，可空以兼容只消费 data 的旧调用方。
     * @return 带心跳与明确错误事件的 SSE 文本流，异常正文仅使用固定友好文案。
     */
    @PostMapping(value = "/patient-analysis/stream", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<Flux<ServerSentEvent<String>>> patientAnalysis(@RequestBody AgentChatRequest request,
            @RequestHeader(value = "X-AI-Stream-Protocol", required = false) String protocol) {
        if (protocol != null && !"typed-sse-v1".equals(protocol)) {
            throw new ResponseStatusException(HttpStatus.NOT_ACCEPTABLE, "AI_AGENT_STREAM_PROTOCOL_UNSUPPORTED");
        }
        // 在 Servlet 入口捕获服务流的可信身份、灰度与父 trace，不能延迟到订阅线程再读请求上下文。
        Flux<ServerSentEvent<String>> events = patientAnalysisAgentService.stream(request)
                .map(text -> ServerSentEvent.builder(text).build())
                .onErrorResume(error -> Flux.just(ServerSentEvent.<String>builder()
                        .event("error").data("\n[AI Agent 调用失败] 请稍后重试").build()));
        // 取记忆、取附件、打开模型的流都在订阅时同步做，加起来可能好几秒，所以订阅换到 boundedElastic，接口线程这边先发心跳。
        // 下游要数据（request）时直接往上传，不排到这个订阅线程上：它可能正被模型 SDK 的阻塞读占着（同 StreamingCancellationAdvisor）。
        Flux<ServerSentEvent<String>> prepared = events.subscribeOn(Schedulers.boundedElastic(), false);
        return ResponseEntity.ok().header("X-AI-Stream-Protocol", "typed-sse-v1").body(SseHeartbeat.keepAlive(prepared));
    }
}
