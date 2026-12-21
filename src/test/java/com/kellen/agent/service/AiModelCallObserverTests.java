package com.kellen.agent.service;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import com.kellen.agent.config.AgentProperties;
import com.kellen.agent.dto.AgentChatRequest;
import com.kellen.agent.memory.MemoryAgentClient;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.time.Duration;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 观测真实流终态、父上下文及取消行为；仅在测试中建立 SDK。
 * <p>虚拟时间的用例（{@code StepVerifier.withVirtualTime}）会换掉进程里全局的 Reactor 调度器工厂，并停掉已缓存的
 * parallel、boundedElastic，verify 结束后换回。所以本类的方法不能并行跑（本仓库没开 JUnit 并行）；被测代码每次现取
 * {@code Schedulers.*}、不缓存调度器，换回以后照常可用。</p>
 */
class AiModelCallObserverTests {

    /** 虚拟时间下的用例只防卡死：期望的结束没来就判失败，不能一直等。 */
    private static final Duration HANG_GUARD = Duration.ofSeconds(10);

    @Test void concurrentStreamsKeepReportedUsageAndParentsSeparate() {
        var exporter = InMemorySpanExporter.create();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var observer = new AiModelCallObserver(new SimpleMeterRegistry(), provider.get("test"));
            Span firstParent = provider.get("test").spanBuilder("first").startSpan();
            Span secondParent = provider.get("test").spanBuilder("second").startSpan();
            Flux<ChatResponse> first;
            Flux<ChatResponse> second;
            try (Scope ignored = firstParent.makeCurrent()) {
                first = observer.observeStream("qwen", "model", "patient_analysis", () -> Flux.just(response(1, 2))
                        .delayElements(Duration.ofMillis(5)));
            }
            try (Scope ignored = secondParent.makeCurrent()) {
                second = observer.observeStream("qwen", "model", "patient_analysis", () -> Flux.just(response(3, 4))
                        .delayElements(Duration.ofMillis(5)));
            }
            Flux.merge(first, second).collectList().block();
            assertThat(models(exporter)).hasSize(2);
            for (var span : models(exporter)) {
                boolean firstTrace = span.getTraceId().equals(firstParent.getSpanContext().getTraceId());
                assertThat(span.getAttributes().get(AttributeKey.longKey("gen_ai.usage.output_tokens")))
                        .isEqualTo(firstTrace ? 2L : 4L);
                var execution = exporter.getFinishedSpanItems().stream()
                        .filter(item -> item.getSpanId().equals(span.getParentSpanId())).findFirst().orElseThrow();
                assertThat(execution.getName()).isEqualTo("ai.agent.execution");
                assertThat(execution.getParentSpanId()).isEqualTo((firstTrace ? firstParent : secondParent).getSpanContext().getSpanId());
            }
            assertThat(Span.current().getSpanContext().isValid()).isFalse();
            firstParent.end();
            secondParent.end();
        }
    }

    @Test void terminalLogUsesControlledFieldsAndNeverTheResponseBody() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(AiModelCallObserver.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        var exporter = InMemorySpanExporter.create();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var observer = new AiModelCallObserver(new SimpleMeterRegistry(), provider.get("test"));
            observer.observeCall("qwen", "model", "patient_analysis", () -> response(7, 13));
            var event = appender.list.get(0);
            var fields = event.getKeyValuePairs().stream().collect(java.util.stream.Collectors.toMap(pair -> pair.key, pair -> pair.value));
            assertThat(fields).containsEntry("event", "ai.model.call").containsEntry("ai_input_tokens", 7L)
                    .containsEntry("ai_output_tokens", 13L).containsEntry("ai_usage_available", true);
            assertThat(fields.keySet()).doesNotContain("ai_input", "ai_output", "nativeUsage", "message");
            assertThat(fields.toString()).doesNotContain("SYNTHETIC_PRIVATE_ANSWER");
            assertThat(event.getThrowableProxy()).isNull();
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private List<io.opentelemetry.sdk.trace.data.SpanData> models(InMemorySpanExporter exporter) {
        return exporter.getFinishedSpanItems().stream().filter(span -> span.getName().equals("ai.model.call")).toList();
    }

    private ChatResponse response(int input, int output) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage("SYNTHETIC_PRIVATE_ANSWER"))),
                ChatResponseMetadata.builder().usage(new DefaultUsage(input, output, input + output)).build());
    }

    @Test void actualResponseMetadataSurvivesWithoutRetainingContent() {
        var exporter = InMemorySpanExporter.create();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var observer = new AiModelCallObserver(new SimpleMeterRegistry(), provider.get("test"));
            var response = new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                    .content("SYNTHETIC_PRIVATE_ANSWER")
                    .properties(Map.of("reasoningContent", "SYNTHETIC_PRIVATE_REASONING")).build())),
                    ChatResponseMetadata.builder().model("reported-model").usage(new DefaultUsage(7, 13, 20)).build());
            assertThat(observer.observeCall("qwen", "requested-model", "patient_analysis", () -> response))
                    .isSameAs(response);
            var span = models(exporter).get(0);
            assertThat(span.getAttributes().get(AttributeKey.stringKey("gen_ai.request.model"))).isEqualTo("requested-model");
            assertThat(span.getAttributes().get(AttributeKey.stringKey("gen_ai.response.model"))).isEqualTo("reported-model");
            assertThat(span.getAttributes().get(AttributeKey.longKey("gen_ai.usage.input_tokens"))).isEqualTo(7L);
            assertThat(span.getAttributes().get(AttributeKey.longKey("gen_ai.usage.output_tokens"))).isEqualTo(13L);
            assertThat(span.getAttributes().get(AttributeKey.booleanKey("fleet.ai.reasoning.present"))).isTrue();
            assertThat(span.toString()).doesNotContain("SYNTHETIC_PRIVATE");
        }
    }

    @Test void streamUsesFinalCumulativeUsageOnceAndKeepsMissingUsageUnknown() {
        var exporter = InMemorySpanExporter.create();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var observer = new AiModelCallObserver(new SimpleMeterRegistry(), provider.get("test"));
            var response = new ChatResponse(List.of(new Generation(new AssistantMessage("synthetic"))),
                    ChatResponseMetadata.builder().usage(new DefaultUsage(7, 13, 20)).build());
            observer.observeStream("qwen", "model", "patient_analysis", () -> Flux.just(response, response)).blockLast();
            observer.observeCall("qwen", "model", "patient_analysis", () -> "no metadata");
            assertThat(models(exporter).get(0).getAttributes()
                    .get(AttributeKey.longKey("gen_ai.usage.output_tokens"))).isEqualTo(13L);
            assertThat(models(exporter).get(1).getAttributes()
                    .get(AttributeKey.booleanKey("fleet.ai.usage.available"))).isFalse();
            assertThat(models(exporter).get(1).getAttributes()
                    .get(AttributeKey.longKey("gen_ai.usage.input_tokens"))).isNull();
        }
    }

    @Test void successErrorAndCancellationAreDistinctAndContainNoContent() {
        var exporter = InMemorySpanExporter.create();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var registry = new SimpleMeterRegistry();
            var observer = new AiModelCallObserver(registry, provider.get("test"));
            assertThat(observer.observeStream("qwen", "test-model", "patient_analysis", () -> Flux.just("private-body"))
                    .collectList().block()).containsExactly("private-body");
            observer.observeStream("qwen", "test-model", "patient_analysis",
                    () -> Flux.error(new IllegalArgumentException("private-exception")))
                    .onErrorResume(error -> Flux.empty()).blockLast();
            var subscription = observer.observeStream("qwen", "test-model", "patient_analysis", Flux::never).subscribe();
            subscription.dispose();
            assertThat(models(exporter)).hasSize(3);
            assertThat(models(exporter)).extracting(s -> s.getAttributes().get(AttributeKey.stringKey("outcome")))
                    .containsExactly("success", "failure", "cancelled");
            assertThat(models(exporter).get(1).getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
            assertThat(models(exporter).toString()).doesNotContain("private-body", "private-exception");
            for (String outcome : new String[]{"success", "failure", "cancelled"}) {
                assertThat(registry.get("ai.agent.model.call").tag("outcome", outcome).timer().count()).isEqualTo(1);
            }
        }
    }

    @Test void reusedWorkerKeepsEachCapturedParentAndRestoresContext() {
        var exporter = InMemorySpanExporter.create();
        var worker = reactor.core.scheduler.Schedulers.newSingle("observer-test");
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var tracer = provider.get("test");
            var observer = new AiModelCallObserver(new SimpleMeterRegistry(), tracer);
            for (int i = 0; i < 2; i++) {
                Span parent = tracer.spanBuilder("parent-" + i).startSpan();
                Flux<String> execution;
                try (Scope ignored = parent.makeCurrent()) {
                    execution = observer.observeStream("qwen", "test-model", "patient_analysis",
                            () -> Flux.just(Span.current().getSpanContext().getTraceId()));
                }
                assertThat(execution.subscribeOn(worker).blockLast()).isEqualTo(parent.getSpanContext().getTraceId());
                parent.end();
            }
            assertThat(reactor.core.publisher.Mono.fromCallable(() -> Span.current().getSpanContext().isValid())
                    .subscribeOn(worker).block()).isFalse();
        } finally {
            worker.dispose();
        }
    }

    /** 模型想得久：60 秒没有返回不算卡住（设计稿验收第 9 条），缺省时限 180 秒只限两次返回的间隔。 */
    @Test void sixtySilentSecondsAreFine() {
        var exporter = InMemorySpanExporter.create();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var registry = new SimpleMeterRegistry();
            var observer = new AiModelCallObserver(registry, provider.get("test"));
            StepVerifier.withVirtualTime(() -> observer.observeStream("qwen", "test-model", "patient_analysis",
                            () -> Flux.concat(Mono.delay(Duration.ofSeconds(60)).thenReturn("first"),
                                    Mono.delay(Duration.ofSeconds(60)).thenReturn("second"))))
                    .expectSubscription()
                    .expectNoEvent(Duration.ofSeconds(60)).expectNext("first")
                    .expectNoEvent(Duration.ofSeconds(60)).expectNext("second")
                    .expectComplete()
                    .verify(HANG_GUARD);
            assertThat(registry.get("ai.agent.model.call").tag("outcome", "success").timer().count()).isEqualTo(1);
            assertThat(registry.find("ai.agent.model.call").tag("outcome", "failure").timer()).isNull();
        }
    }

    /** 缺省时限：开头或两次返回之间连续 180 秒没有任何返回，就取消模型调用并以 TimeoutException 结束，记 failure。 */
    @Test void threeSilentMinutesEndTheCall() {
        var exporter = InMemorySpanExporter.create();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var registry = new SimpleMeterRegistry();
            var observer = new AiModelCallObserver(registry, provider.get("test"));
            var cancelled = new AtomicInteger();
            StepVerifier.withVirtualTime(() -> observer.observeStream("qwen", "test-model", "patient_analysis",
                            () -> Flux.just("first").concatWith(Flux.<String>never()).doOnCancel(cancelled::incrementAndGet)))
                    .expectNext("first")
                    .expectNoEvent(Duration.ofSeconds(179))
                    .thenAwait(Duration.ofSeconds(1))
                    .expectError(TimeoutException.class)
                    .verify(HANG_GUARD);
            StepVerifier.withVirtualTime(() -> observer.observeStream("qwen", "test-model", "patient_analysis",
                            () -> Flux.<String>never().doOnCancel(cancelled::incrementAndGet)))
                    .expectSubscription()
                    .expectNoEvent(Duration.ofSeconds(179))
                    .thenAwait(Duration.ofSeconds(1))
                    .expectError(TimeoutException.class)
                    .verify(HANG_GUARD);
            assertThat(cancelled).as("模型的流必须收到取消，不能只是下游不再等").hasValue(2);
            assertThat(registry.get("ai.agent.model.call").tag("outcome", "failure").timer().count()).isEqualTo(2);
            assertThat(registry.find("ai.agent.model.call").tag("outcome", "cancelled").timer()).isNull();
            assertThat(models(exporter)).extracting(span -> span.getAttributes().get(AttributeKey.stringKey("outcome")))
                    .containsExactly("failure", "failure");
        }
    }

    /** 超时那行 WARN 记在这次模型调用的 span 下：计时线程上原本没有这次调用的链路，日志要能按 trace 找到。 */
    @Test void theIdleTimeoutWarningIsLoggedUnderTheModelSpan() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(AiModelCallObserver.class);
        var current = new CopyOnWriteArrayList<SpanContext>();
        var appender = new ch.qos.logback.core.AppenderBase<ch.qos.logback.classic.spi.ILoggingEvent>() {
            @Override protected void append(ch.qos.logback.classic.spi.ILoggingEvent event) {
                if (event.getKeyValuePairs() != null && event.getKeyValuePairs().stream()
                        .anyMatch(pair -> "event".equals(pair.key) && "ai.model.idle_timeout".equals(pair.value))) {
                    current.add(Span.current().getSpanContext());
                }
            }
        };
        appender.start();
        logger.addAppender(appender);
        var exporter = InMemorySpanExporter.create();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var observer = new AiModelCallObserver(new SimpleMeterRegistry(), provider.get("test"));
            StepVerifier.withVirtualTime(() -> observer.observeStream("qwen", "test-model", "patient_analysis", Flux::<String>never))
                    .expectSubscription()
                    .thenAwait(Duration.ofSeconds(180))
                    .expectError(TimeoutException.class)
                    .verify(HANG_GUARD);
            var model = models(exporter);
            assertThat(model).hasSize(1);
            assertThat(current).singleElement().satisfies(context -> {
                assertThat(context.getTraceId()).isEqualTo(model.get(0).getTraceId());
                assertThat(context.getSpanId()).isEqualTo(model.get(0).getSpanId());
            });
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    /** 时限可调：给测试或 Nacos 改的值照用。 */
    @Test void theIdleLimitFollowsTheConfiguredValue() {
        var exporter = InMemorySpanExporter.create();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var observer = new AiModelCallObserver(new SimpleMeterRegistry(), provider.get("test"), Duration.ofSeconds(20));
            StepVerifier.withVirtualTime(() -> observer.observeStream("qwen", "test-model", "patient_analysis", Flux::<String>never))
                    .expectSubscription()
                    .expectNoEvent(Duration.ofSeconds(19))
                    .thenAwait(Duration.ofSeconds(1))
                    .expectError(TimeoutException.class)
                    .verify(HANG_GUARD);
        }
    }

    /** 经 Spring 建的观测服务用 {@code ai.agent.model-idle-timeout} 配的值，不是缺省的 180 秒。 */
    @Test void springUsesTheConfiguredIdleLimit() {
        new ApplicationContextRunner().withUserConfiguration(ObserverConfig.class)
                .withPropertyValues("ai.agent.model-idle-timeout=20s").run(context -> {
                    var observer = context.getBean(AiModelCallObserver.class);
                    StepVerifier.withVirtualTime(() -> observer.observeStream("qwen", "test-model", "patient_analysis",
                                    Flux::<String>never))
                            .expectSubscription()
                            .expectNoEvent(Duration.ofSeconds(19))
                            .thenAwait(Duration.ofSeconds(1))
                            .expectError(TimeoutException.class)
                            .verify(HANG_GUARD);
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(AgentProperties.class)
    @Import(AiModelCallObserver.class)
    static class ObserverConfig {
        @Bean SimpleMeterRegistry metrics() { return new SimpleMeterRegistry(); }
    }

    /**
     * 思考内容也算有返回：时限加在模型的原始流上、患者分析取文字之前。经真实的患者分析 service 与 ChatClient，
     * 模型每 100 秒只来一块思考内容、没有正文，下游 10 分钟收不到一个字，这一轮也不结束。
     */
    @Test void thinkingCountsAsActivity() {
        var exporter = InMemorySpanExporter.create();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var registry = new SimpleMeterRegistry();
            var thinkingChunks = new AtomicInteger();
            ChatModel thinkingModel = new ChatModel() {
                @Override public ChatResponse call(Prompt prompt) { throw new UnsupportedOperationException(); }
                @Override public Flux<ChatResponse> stream(Prompt prompt) {
                    return Flux.interval(Duration.ofSeconds(100)).map(tick -> {
                        thinkingChunks.incrementAndGet();
                        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("")
                                .properties(Map.of("reasoningContent", "synthetic-thinking")).build())));
                    });
                }
            };
            var clients = mock(AiChatClientProvider.class);
            when(clients.selection("qwen")).thenReturn(
                    new AiChatClientProvider.CurrentClient("qwen", "test-model", ChatClient.create(thinkingModel)));
            var service = new PatientAnalysisAgentService(clients, new AiPromptProvider(key -> Optional.of("synthetic-prompt")),
                    new AiModelCallObserver(registry, provider.get("test")), mock(MemoryAgentClient.class));
            StepVerifier.withVirtualTime(() -> service.stream(new AgentChatRequest("session", "qwen", "synthetic-system",
                            "synthetic-user", "", "", "", List.of(), "test", "trace", "", "", "", "")))
                    .expectSubscription()
                    .expectNoEvent(Duration.ofMinutes(10))
                    .thenCancel()
                    .verify(HANG_GUARD);
            assertThat(thinkingChunks).hasValue(6);
            assertThat(registry.find("ai.agent.model.call").tag("outcome", "failure").timer()).isNull();
            assertThat(registry.get("ai.agent.model.call").tag("outcome", "cancelled").timer().count()).isEqualTo(1);
        }
    }

    @Test void subscriptionUsesParentAndRestoresThreadContext() {
        var exporter = InMemorySpanExporter.create();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var tracer = provider.get("test");
            var observer = new AiModelCallObserver(new SimpleMeterRegistry(), tracer);
            Span parent = tracer.spanBuilder("parent").startSpan();
            AtomicReference<String> modelTrace = new AtomicReference<>();
            try (Scope ignored = parent.makeCurrent()) {
                observer.observeStream("qwen", "test-model", "patient_analysis", () -> Flux.defer(() -> {
                    modelTrace.set(Span.current().getSpanContext().getTraceId());
                    return Flux.just("result");
                })).blockLast();
                assertThat(Span.current()).isSameAs(parent);
            }
            parent.end();
            assertThat(modelTrace.get()).isEqualTo(parent.getSpanContext().getTraceId());
            var execution = exporter.getFinishedSpanItems().stream().filter(item -> item.getName().equals("ai.agent.execution"))
                    .findFirst().orElseThrow();
            assertThat(models(exporter).get(0).getParentSpanId()).isEqualTo(execution.getSpanId());
            assertThat(execution.getParentSpanId()).isEqualTo(parent.getSpanContext().getSpanId());
            assertThat(Span.current().getSpanContext().isValid()).isFalse();
        }
    }
}
