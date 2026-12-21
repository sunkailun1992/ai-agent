package com.kellen.agent.service;

import com.kellen.agent.controller.AgentController;
import com.kellen.agent.memory.MemoryAgentClient;
import com.kellen.agent.security.AgentRequestIdentity;
import com.kellen.rpc.memory.MemoryCandidateRpcRequest;
import com.kellen.rpc.memory.MemoryRetrievalRpcDTO;
import com.kellen.rpc.memory.MemoryRetrievalRpcRequest;
import com.kellen.rpc.memory.MemoryWriteRpcDTO;
import com.kellen.security.SecurityUser;
import com.kellen.security.oauth2.FleetAuthenticationToken;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.txn.TxnTokenRequest;
import com.kellen.security.txn.TxnTokenSession;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.TrafficGovernanceContext;
import com.kellen.traffic.CanaryGrant;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Flux;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 流式接口先回响应头和第一行心跳，再做取记忆等准备（服务间熔断设计稿“流式对话”）：ai 等响应头最多 8 秒，取记忆最多 3 秒、
 * 再加取附件和打开模型流，不能都压在响应头前面。真 Servlet SSE、控制器、患者分析 service 与 ChatClient，模型和取记忆是替身。
 * <p>取记忆的替身不放行就一直卡着，所以“先收到第一行、替身还没返回”本身就说明第一行没有等取记忆。响应头（连同第一行）
 * 要在 {@link #HEADERS_WITHIN} 内到，比 ai 等响应头的 8 秒短；其余的时限只防用例卡死。</p>
 */
@SpringBootTest(classes = PatientAnalysisHeartbeatHttpTest.Beans.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.config.name=heartbeat-isolated", "spring.cloud.nacos.config.enabled=false",
                "spring.cloud.nacos.discovery.enabled=false", "spring.cloud.nacos.config.import-check.enabled=false",
                "test.stream.heartbeat.fixture=true"})
class PatientAnalysisHeartbeatHttpTest {

    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String PARENT = "00f067aa0ba902b7";
    private static final Duration HANG_GUARD = Duration.ofSeconds(10);
    /** 比 ai 等响应头的 8 秒短：响应头晚到这个数就算失败（正常只要几毫秒）。 */
    private static final Duration HEADERS_WITHIN = Duration.ofSeconds(5);
    private static final Instant ISSUED_AT = Instant.parse("2026-01-01T00:00:00Z");
    private static final TxnTokenSession TXN_SESSION = TxnTokenSession.acquiring(
            new TxnTokenRequest("synthetic-access-token", "tenant-a", null, "https", null), request -> "synthetic-txn-token");
    private static final CanaryContext.Snapshot CANARY = new CanaryContext.Snapshot(
            new CanaryGrant("ai-agent", "canary-a", ISSUED_AT.plusSeconds(60)), "synthetic-canary-grant");
    private static final TrafficGovernanceContext.Snapshot TRAFFIC =
            new TrafficGovernanceContext.Snapshot("release-b", "lane-b", "canary-a", 30);

    @LocalServerPort int port;
    @Autowired BlockingMemory memory;
    @Autowired RequestThreads requestThreads;

    @BeforeEach void reset() {
        memory.reset();
        requestThreads.threads.clear();
    }

    @AfterEach void release() {
        memory.release();
    }

    @Test void theFirstLineArrivesWhileMemoryIsStillLoading() throws Exception {
        HttpResponse<InputStream> response = send();
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("X-AI-Stream-Protocol")).contains("typed-sse-v1");
        try (var reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            assertThat(memory.entered.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS)).as("开始取记忆").isTrue();
            String first = assertTimeoutPreemptively(HANG_GUARD, reader::readLine);
            assertThat(first).as("第一行是心跳注释").startsWith(":");
            assertThat(memory.returned).as("收到第一行时取记忆还卡着").hasValue(0);

            memory.release();
            List<String> rest = assertTimeoutPreemptively(HANG_GUARD, () -> reader.lines().toList());
            assertThat(eventLines(rest)).as("放开后正文照常").containsExactly("data:synthetic-output");
        }
        assertThat(memory.returned).hasValue(1);
    }

    @Test void identityAndTraceSurviveTheThreadSwitch() throws Exception {
        memory.release();
        HttpResponse<InputStream> response = send();
        assertThat(response.statusCode()).isEqualTo(200);
        try (var reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            List<String> lines = assertTimeoutPreemptively(HANG_GUARD, () -> reader.lines().toList());
            assertThat(eventLines(lines)).containsExactly("data:synthetic-output");
        }
        assertThat(memory.calls).hasSize(1);
        MemoryCall call = memory.calls.get(0);
        assertThat(call.identity().userId()).isEqualTo("user-a");
        assertThat(call.identity().tenantId()).isEqualTo("tenant-a");
        assertThat(call.identity().txnSession()).as("事务令牌会话取自本请求的认证结果").isSameAs(TXN_SESSION);
        assertThat(call.traceId()).as("链路编号是请求带来的").isEqualTo(TRACE);
        assertThat(call.canary()).as("灰度是请求带来的").isEqualTo(CANARY);
        assertThat(call.traffic()).as("发布版本、泳道等流量治理上下文是请求带来的（经 Dubbo 附件传给 ai-memory）").isEqualTo(TRAFFIC);
        assertThat(requestThreads.threads).hasSize(1);
        assertThat(call.thread()).as("取记忆不在接口线程上").isNotSameAs(requestThreads.threads.get(0));
    }

    private HttpResponse<InputStream> send() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/agents/patient-analysis/stream"))
                .timeout(HEADERS_WITHIN).header("Content-Type", "application/json").header("Accept", "text/event-stream")
                .header("X-AI-Stream-Protocol", "typed-sse-v1")
                .POST(HttpRequest.BodyPublishers.ofString("{\"provider\":\"qwen\",\"message\":\"synthetic-message\","
                        + "\"systemPrompt\":\"synthetic-system\",\"userId\":\"user-a\",\"tenantId\":\"tenant-a\","
                        + "\"sourceTenantId\":\"tenant-a\",\"patientId\":\"patient-a\"}"))
                .build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofInputStream());
    }

    /** 去掉心跳注释和事件之间的空行；注释只能是心跳。 */
    private static List<String> eventLines(List<String> lines) {
        assertThat(lines).filteredOn(line -> line.startsWith(":")).allMatch(":keep-alive"::equals);
        return lines.stream().filter(line -> !line.isEmpty() && !line.startsWith(":")).toList();
    }

    private static FleetAuthenticationToken authentication() {
        Jwt jwt = Jwt.withTokenValue("synthetic-access-token").header("alg", "RS256").claim("user_id", "user-a")
                .issuedAt(ISSUED_AT).expiresAt(ISSUED_AT.plusSeconds(300)).build();
        SecurityUser user = SecurityUser.builder().userId("user-a").username("user-a").tenantId("tenant-a").deptId("dept-a")
                .dataScope("SELF").dataScopeDeptIds(List.of()).authorities(List.of()).enabled(true)
                .tenantIds(List.of("tenant-a")).build();
        return new FleetAuthenticationToken(jwt, SecurityContextResult.ok(user), List.of(), "user-a", TXN_SESSION);
    }

    record MemoryCall(AgentRequestIdentity identity, String traceId, CanaryContext.Snapshot canary,
                      TrafficGovernanceContext.Snapshot traffic, Thread thread) {
    }

    /** 取记忆的替身：记下调用时线程上的身份、链路、灰度与流量治理上下文，放行前一直卡着。 */
    static class BlockingMemory implements MemoryAgentClient {
        final List<MemoryCall> calls = new CopyOnWriteArrayList<>();
        final AtomicInteger returned = new AtomicInteger();
        volatile CountDownLatch entered = new CountDownLatch(1);
        volatile CountDownLatch gate = new CountDownLatch(1);

        void reset() {
            calls.clear();
            returned.set(0);
            entered = new CountDownLatch(1);
            gate = new CountDownLatch(1);
        }

        void release() {
            gate.countDown();
        }

        @Override public MemoryRetrievalRpcDTO retrieve(MemoryRetrievalRpcRequest request) {
            throw new UnsupportedOperationException("患者分析带着已验证的身份取记忆");
        }

        @Override public MemoryRetrievalRpcDTO retrieve(MemoryRetrievalRpcRequest request, AgentRequestIdentity identity) {
            CountDownLatch gate = this.gate;
            calls.add(new MemoryCall(identity, Span.current().getSpanContext().getTraceId(), CanaryContext.get(),
                    TrafficGovernanceContext.get(), Thread.currentThread()));
            entered.countDown();
            try {
                gate.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("取记忆的替身被中断", interrupted);
            }
            returned.incrementAndGet();
            var response = new MemoryRetrievalRpcDTO();
            response.setEnabled(true);
            response.setContext("");
            return response;
        }

        @Override public MemoryWriteRpcDTO submitCandidate(MemoryCandidateRpcRequest request) {
            throw new UnsupportedOperationException();
        }
    }

    /** 记下接口线程：每个请求第一次经过过滤器的线程。 */
    static class RequestThreads {
        final List<Thread> threads = new CopyOnWriteArrayList<>();
    }

    static class FakeModel implements ChatModel {
        @Override public ChatResponse call(Prompt prompt) { throw new UnsupportedOperationException(); }
        @Override public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("synthetic-output")))));
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "test.stream.heartbeat.fixture", havingValue = "true")
    @ImportAutoConfiguration({TomcatServletWebServerAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class})
    @Import(AgentController.class)
    static class Beans {
        @Bean BlockingMemory memory() { return new BlockingMemory(); }
        @Bean RequestThreads requestThreads() { return new RequestThreads(); }
        @Bean(destroyMethod = "close") SdkTracerProvider telemetry() { return SdkTracerProvider.builder().build(); }
        @Bean AiChatClientProvider clients() {
            var clients = mock(AiChatClientProvider.class);
            when(clients.selection("qwen")).thenReturn(
                    new AiChatClientProvider.CurrentClient("qwen", "synthetic-model", ChatClient.create(new FakeModel())));
            return clients;
        }
        @Bean PatientAnalysisAgentService patient(AiChatClientProvider clients, SdkTracerProvider telemetry, BlockingMemory memory) {
            return new PatientAnalysisAgentService(clients, new AiPromptProvider(key -> Optional.of("synthetic-prompt")),
                    new AiModelCallObserver(new SimpleMeterRegistry(), telemetry.get("heartbeat-http-test")), memory);
        }

        /** 代替资源服务器与灰度入口：在接口线程上放好本请求的身份、灰度（含流量治理上下文）和上游链路，请求结束清掉。 */
        @Bean Filter syntheticTrustedCaller(RequestThreads requestThreads) {
            return (request, response, chain) -> {
                if (((HttpServletRequest) request).getDispatcherType() == DispatcherType.REQUEST) {
                    requestThreads.threads.add(Thread.currentThread());
                }
                SecurityContextHolder.getContext().setAuthentication(authentication());
                CanaryContext.set(CANARY);
                TrafficGovernanceContext.set(TRAFFIC);
                var parent = Span.wrap(SpanContext.createFromRemoteParent(TRACE, PARENT, TraceFlags.getSampled(), TraceState.getDefault()));
                try (Scope ignored = parent.makeCurrent()) {
                    chain.doFilter(request, response);
                } finally {
                    TrafficGovernanceContext.clear();
                    CanaryContext.clear();
                    SecurityContextHolder.clearContext();
                }
            };
        }
    }
}
