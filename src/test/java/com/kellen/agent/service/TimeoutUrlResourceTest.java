package com.kellen.agent.service;

import com.kellen.agent.config.AgentProperties;
import com.kellen.agent.dto.AgentChatRequest;
import com.kellen.agent.dto.MediaInput;
import com.kellen.agent.memory.MemoryAgentClient;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 取附件的连接与读超时（服务间熔断设计稿“流式对话”：连接 5 秒、读 15 秒）。回环上的附件替身答到一半或一直不答，
 * 读超时到了就以 {@link SocketTimeoutException} 结束；只有读超时会让一直不答的连接这样结束，所以按异常类型判定，
 * 外面的 5 秒只防用例卡死（读超时没生效时替身会一直等到用例结束）。
 */
class TimeoutUrlResourceTest {

    private static final Duration READ_TIMEOUT = Duration.ofMillis(300);
    private static final Duration HANG_GUARD = Duration.ofSeconds(5);

    private final CountDownLatch release = new CountDownLatch(1);
    private HttpServer server;
    private ExecutorService executor;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext("/silent", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                release.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.createContext("/stalled", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "image/png");
                exchange.sendResponseHeaders(200, 1024);
                exchange.getResponseBody().write("synthetic-partial".getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                release.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    @AfterEach
    void stop() throws InterruptedException {
        release.countDown();
        server.stop(0);
        executor.shutdownNow();
        assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void aSilentAttachmentEndsWithTheReadTimeout() {
        var resource = new TimeoutUrlResource(url("/silent"), Duration.ofSeconds(5), READ_TIMEOUT);
        assertTimeoutPreemptively(HANG_GUARD, () ->
                assertThatThrownBy(resource::getContentAsByteArray).isInstanceOf(SocketTimeoutException.class));
    }

    @Test
    void aStalledBodyEndsWithTheSameReadTimeout() {
        var resource = new TimeoutUrlResource(url("/stalled"), Duration.ofSeconds(5), READ_TIMEOUT);
        assertTimeoutPreemptively(HANG_GUARD, () ->
                assertThatThrownBy(resource::getContentAsByteArray).isInstanceOf(SocketTimeoutException.class));
    }

    @Test
    void everyConnectionCarriesBothTimeouts() throws IOException {
        var resource = new TimeoutUrlResource(url("/silent"), Duration.ofSeconds(5), Duration.ofSeconds(15));
        URLConnection connection = resource.getURL().openConnection();
        resource.customizeConnection(connection);
        assertThat(connection.getConnectTimeout()).isEqualTo(5_000);
        assertThat(connection.getReadTimeout()).isEqualTo(15_000);
    }

    /** {@link URLConnection} 把 0 当作不限：不足 1 毫秒的值要拒绝，不能截成 0。 */
    @Test
    void aSubMillisecondTimeoutIsRejectedInsteadOfBecomingUnlimited() {
        assertThatThrownBy(() -> new TimeoutUrlResource(url("/silent"), Duration.ofNanos(1), Duration.ofSeconds(15)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TimeoutUrlResource(url("/silent"), Duration.ofSeconds(5), Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * 经 Spring 建的患者分析 service 取附件时用 {@code ai.agent.attachment.*} 配的超时：读超时配成 300 毫秒，一直不答的附件
     * 以读超时结束这一轮（缺省 15 秒会先碰到外面防卡死的 5 秒）。
     */
    @Test
    void patientAnalysisReadsAttachmentsWithTheConfiguredTimeouts() {
        new ApplicationContextRunner().withUserConfiguration(ServiceConfig.class)
                .withPropertyValues("ai.agent.attachment.read-timeout=300ms").run(context -> {
                    var service = context.getBean(PatientAnalysisAgentService.class);
                    var request = new AgentChatRequest(null, "qwen", "synthetic-system", "synthetic-user", null, null, null,
                            List.of(new MediaInput(url("/silent").toString(), "image/png", null, null, "synthetic.png")),
                            "test", "trace", null, null, null, null);
                    assertTimeoutPreemptively(HANG_GUARD, () -> StepVerifier.create(service.stream(request))
                            .expectErrorSatisfies(error -> assertThat(error).hasRootCauseInstanceOf(SocketTimeoutException.class))
                            .verify());
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(AgentProperties.class)
    @Import(PatientAnalysisAgentService.class)
    static class ServiceConfig {
        @Bean AiChatClientProvider clients() {
            var clients = mock(AiChatClientProvider.class);
            when(clients.selection("qwen")).thenReturn(
                    new AiChatClientProvider.CurrentClient("qwen", "synthetic-model", ChatClient.create(mock(ChatModel.class))));
            return clients;
        }
        @Bean AiPromptProvider prompts() { return new AiPromptProvider(key -> Optional.of("synthetic-prompt")); }
        @Bean AiModelCallObserver observer() { return new AiModelCallObserver(new SimpleMeterRegistry()); }
        @Bean MemoryAgentClient memory() { return mock(MemoryAgentClient.class); }
    }

    private URL url(String path) {
        try {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path).toURL();
        } catch (java.net.MalformedURLException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
