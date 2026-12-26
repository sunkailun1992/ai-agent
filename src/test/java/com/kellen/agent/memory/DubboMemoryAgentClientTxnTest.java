package com.kellen.agent.memory;

import com.kellen.agent.dto.AgentChatRequest;
import com.kellen.agent.security.AgentRequestIdentity;
import com.kellen.agent.support.UserContextTestModes;
import com.kellen.config.dubbo.DubboContextPropagationFilter;
import com.kellen.config.dubbo.tls.DubboIdentityBridge;
import com.kellen.config.dubbo.tls.TxnTokenConsumerFilter;
import com.kellen.rpc.memory.MemoryRetrievalRpcDTO;
import com.kellen.rpc.memory.MemoryRetrievalRpcRequest;
import com.kellen.rpc.memory.MemoryRetrievalRpcService;
import com.kellen.security.SecurityUser;
import com.kellen.security.oauth2.FleetResourceServerAutoConfiguration;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.oauth2.SecurityContextRpcService;
import com.kellen.security.oauth2.SecurityContextSource;
import com.kellen.security.oauth2.test.FakeIssuer;
import com.kellen.security.rpc.RpcAccessPolicy;
import com.kellen.security.rpc.RpcSecurityMode;
import com.kellen.security.rpc.RpcSecurityProperties;
import com.kellen.security.txn.FleetTxnTokenAutoConfiguration;
import com.kellen.security.txn.TxnTokenBinding;
import com.kellen.security.txn.TxnTokenRequest;
import com.kellen.security.txn.TxnTokenServiceClient;
import com.kellen.security.txn.TxnTokens;
import com.kellen.security.txn.UserContextModes;
import com.kellen.security.txn.test.TestTxnTokens;
import com.kellen.traffic.CanaryTestPolicies;
import com.kellen.utils.context.TenantContextHolder;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.SignedJWT;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerAutoConfiguration;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.web.OAuth2ResourceServerWebSecurityAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.text.ParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ai-agent 调 ai-memory 带的事务令牌与租户（设计第三期测试 8）。
 *
 * <ul>
 *     <li>ai 转来的请求带 {@code Txn-Token} 头：资源服务器核对后沿用，查记忆带的就是这一张，不向 user 的令牌服务申请。</li>
 *     <li>没带这个头的请求（ai 的用户上下文模式是 off，或 permissive 下申请失败时不带）：ai-agent 自己申请，一个请求只申请一次。</li>
 *     <li>租户由 utils 的上下文传递过滤器按绑定的租户写进附件，等于令牌的租户；适配器不再手写租户附件。</li>
 * </ul>
 *
 * <p>记忆像患者分析那样在请求线程以外的线程上查（一个请求查两次），令牌与租户随本轮身份走。真实资源服务器（utils）、真实的事务令牌验证
 * 与会话、真实 Memory 适配器；发往 ai-memory 的调用照 Dubbo 消费方的顺序过 utils 的两个过滤器（{@link MemoryWire}）。签发方、user 的
 * 业务上下文与令牌服务是本地替身。用户上下文模式 strict：拿不到令牌时调用发不出去。</p>
 */
@SpringBootTest(classes = DubboMemoryAgentClientTxnTest.Config.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"test.agent-txn.fixture=true", "spring.config.name=isolated-agent-txn", "spring.application.name=ai-agent",
                "spring.cloud.nacos.config.enabled=false", "spring.cloud.nacos.discovery.enabled=false",
                "spring.cloud.nacos.config.import-check.enabled=false",
                "spring.security.oauth2.resourceserver.jwt.jws-algorithms=RS256",
                "spring.security.oauth2.resourceserver.jwt.audiences=github-ai-agent",
                "fleet.security.oauth2.required-azp=github-ai", "fleet.security.trust-domain=" + TestTxnTokens.TRUST_DOMAIN})
class DubboMemoryAgentClientTxnTest {

    static final FakeIssuer ISSUER = FakeIssuer.start();

    static final TestTxnTokens TXN = new TestTxnTokens();

    static final String MEMORY = MemoryRetrievalRpcService.class.getName();

    /** 租户附件的键：utils 的 {@code TenantProperties} 缺省的三个请求头名。 */
    static final List<String> TENANT_KEYS = List.of("tenantId", "tenant-id", "X-Tenant-Id");

    static final FrameworkModel FRAMEWORK = new FrameworkModel();

    /** 引用所在的 Dubbo 应用：装上策略表，事务令牌过滤器按它判断接口要不要用户上下文。 */
    static final ApplicationModel APPLICATION = application();

    @LocalServerPort
    int port;

    @Autowired
    Probe probe;

    @Autowired
    MemoryWire wire;

    @Autowired
    TokenServiceStandIn tokenService;

    final HttpClient http = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void issuer(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", ISSUER::issuer);
    }

    @AfterAll
    static void stop() {
        ISSUER.close();
        FRAMEWORK.destroy();
    }

    @BeforeEach
    void reset() {
        wire.sent.clear();
        tokenService.requests.clear();
        tokenService.issued.clear();
        probe.leftovers.clear();
    }

    @Test
    void memoryRetrievalReusesTheTokenFromAi() throws Exception {
        String accessToken = ISSUER.exchangedToken("user-a");
        String fromAi = fromAi(accessToken, "tenant-a");

        assertThat(send(accessToken, fromAi, "tenant-a").statusCode()).isEqualTo(200);

        // 两次查记忆都在请求线程以外，带的都是 ai 带来的那一张；令牌服务一次没被调用
        assertThat(wire.sent).hasSize(2).allSatisfy(call -> {
            assertThat(call.thread()).isEqualTo(Probe.WORKER);
            assertThat(call.attachments()).containsEntry(TxnTokens.ATTACHMENT, fromAi);
        });
        assertThat(tokenService.requests).isEmpty();
        // 查完不在执行线程上留下会话与租户
        assertThat(probe.leftovers).containsExactly("session=none, tenant=none");
    }

    @Test
    void requestsWithoutTxnTokenAcquireTheirOwnToken() throws Exception {
        String accessToken = ISSUER.exchangedToken("user-a");

        assertThat(send(accessToken, null, "tenant-a").statusCode()).isEqualTo(200);

        // 凭本请求的访问令牌与租户申请一次，两次查记忆都带这一张
        assertThat(tokenService.requests).singleElement().satisfies(request -> {
            assertThat(request.subjectToken()).isEqualTo(accessToken);
            assertThat(request.requestedTenantId()).isEqualTo("tenant-a");
        });
        assertThat(wire.sent).hasSize(2).allSatisfy(call -> {
            assertThat(call.thread()).isEqualTo(Probe.WORKER);
            assertThat(call.attachments()).containsEntry(TxnTokens.ATTACHMENT, tokenService.issued.getFirst());
        });
        assertThat(probe.leftovers).containsExactly("session=none, tenant=none");
    }

    @Test
    void tenantTravelsThroughTheContextFilterNotAHandWrittenAttachment() throws Exception {
        String accessToken = ISSUER.exchangedToken("user-a");
        // 用户的第二个租户：X-Tenant-Id 选中、业务上下文核实，ai 的令牌也是这个租户
        String fromAi = fromAi(accessToken, "tenant-c");

        assertThat(send(accessToken, fromAi, "tenant-c").statusCode()).isEqualTo(200);

        assertThat(wire.sent).hasSize(2).allSatisfy(call -> {
            // 适配器没有在线程上手写租户附件
            assertThat(call.handWritten()).isEmpty();
            // 上下文传递过滤器按绑定的租户写了每个租户键，等于令牌的租户
            assertThat(call.attachments()).containsEntry("tenantId", "tenant-c").containsEntry("tenant-id", "tenant-c")
                    .containsEntry("X-Tenant-Id", "tenant-c");
        });
    }

    /** ai 申请的事务令牌：用户 user-a、给定的租户、{@code idp_sub} 是访问令牌的 {@code sub}；{@code req_wl} 是 ai，范围 {@code fleet.rpc}。 */
    private static String fromAi(String accessToken, String tenant) {
        return TXN.mint(claims -> claims.subject("user-a").claim(TxnTokens.TRANSACTION_CONTEXT,
                Map.of(TxnTokens.TENANT_ID, tenant, TxnTokens.IDP_SUBJECT, subjectOf(accessToken))));
    }

    private static String subjectOf(String jwt) {
        try {
            return SignedJWT.parse(jwt).getJWTClaimsSet().getSubject();
        } catch (ParseException e) {
            throw new IllegalArgumentException("not a JWT", e);
        }
    }

    private HttpResponse<String> send(String accessToken, String txnToken, String tenant) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/agents/patient-analysis/stream"))
                .header("Content-Type", "application/json").header("Authorization", "Bearer " + accessToken)
                .header("X-Tenant-Id", tenant);
        if (txnToken != null) {
            request.header(TxnTokens.HTTP_HEADER, txnToken);
        }
        String body = "{\"message\":\"synthetic\",\"userId\":\"user-a\",\"tenantId\":\"" + tenant
                + "\",\"sourceTenantId\":\"source-other\",\"patientId\":\"fixture\"}";
        return http.send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static ApplicationModel application() {
        // 照 Nacos 的策略表（FLEET_SECURITY 的 fleet-security-policy.yaml）：记忆检索的提供方是 ai-memory，只给 ai-agent 调，要求用户上下文
        RpcSecurityProperties.ServiceRule memory = new RpcSecurityProperties.ServiceRule();
        memory.setProvider("ai-memory");
        memory.setCallers(List.of("ai-agent"));
        memory.setUserContext(RpcSecurityProperties.ServiceRule.REQUIRED);
        RpcSecurityProperties properties = new RpcSecurityProperties();
        properties.setMode(RpcSecurityMode.STRICT);
        properties.setTrustDomain(TestTxnTokens.TRUST_DOMAIN);
        properties.setServices(new LinkedHashMap<>(Map.of(MEMORY, memory)));
        ApplicationModel application = FRAMEWORK.newApplication();
        DubboIdentityBridge.install(application, new DubboIdentityBridge.Installed(null, new RpcAccessPolicy(() -> properties),
                RpcSecurityMode.STRICT));
        return application;
    }

    /** 发往 ai-memory 的一次调用：执行线程、进来时线程上已有的租户附件（手写的）、到达提供方的附件。 */
    record Call(String thread, Map<String, Object> handWritten, Map<String, Object> attachments) {
    }

    /**
     * 发往 ai-memory 的调用：照 Dubbo 消费方的顺序过 utils 的上下文传递过滤器（order 0）与事务令牌过滤器（order 100），记下到达提供方的
     * 附件；调用结束（成功或失败）清掉线程上的客户端附件，同 Dubbo 3.3 的 {@code ConsumerContextFilter}。
     */
    static final class MemoryWire implements MemoryRetrievalRpcService {

        final List<Call> sent = new CopyOnWriteArrayList<>();

        private final DubboContextPropagationFilter propagation = new DubboContextPropagationFilter();

        private final TxnTokenConsumerFilter txn = new TxnTokenConsumerFilter();

        private final URL url = URL.valueOf("tri://localhost:50051/" + MEMORY + "?interface=" + MEMORY + "&side=consumer")
                .setScopeModel(APPLICATION);

        MemoryWire(UserContextModes modes) {
            txn.setUserContextModes(modes);
        }

        @Override
        public MemoryRetrievalRpcDTO retrieve(MemoryRetrievalRpcRequest request) {
            Map<String, Object> handWritten = tenantKeys(RpcContext.getClientAttachment().getObjectAttachments());
            RpcInvocation invocation = new RpcInvocation();
            invocation.setMethodName("retrieve");
            invocation.setParameterTypes(new Class<?>[]{MemoryRetrievalRpcRequest.class});
            invocation.setArguments(new Object[]{request});
            Invoker<Object> provider = link(call -> {
                sent.add(new Call(Thread.currentThread().getName(), handWritten, Map.copyOf(call.getObjectAttachments())));
                return new AppResponse(new MemoryRetrievalRpcDTO());
            });
            try {
                return (MemoryRetrievalRpcDTO) propagation.invoke(link(call -> txn.invoke(provider, call)), invocation).getValue();
            } finally {
                RpcContext.removeClientAttachment();
            }
        }

        private Invoker<Object> link(Function<Invocation, Result> next) {
            return new Invoker<>() {
                @Override
                public Class<Object> getInterface() {
                    return Object.class;
                }

                @Override
                public Result invoke(Invocation invocation) {
                    return next.apply(invocation);
                }

                @Override
                public URL getUrl() {
                    return url;
                }

                @Override
                public boolean isAvailable() {
                    return true;
                }

                @Override
                public void destroy() {
                }
            };
        }

        private static Map<String, Object> tenantKeys(Map<String, Object> attachments) {
            Map<String, Object> tenants = new LinkedHashMap<>();
            attachments.forEach((key, value) -> {
                if (TENANT_KEYS.contains(key)) {
                    tenants.put(key, value);
                }
            });
            return tenants;
        }
    }

    /**
     * user 的令牌服务替身：记下每次申请，按申请签一张事务令牌（用户 user-a，租户取申请的租户，{@code idp_sub} 取访问令牌的 {@code sub}）。
     * 令牌服务按 mTLS 对端写 {@code req_wl}（{@code client_id} 须与对端一致），ai-agent 自己申请的写 ai-agent。
     */
    static final class TokenServiceStandIn implements TxnTokenServiceClient {

        final List<TxnTokenRequest> requests = new CopyOnWriteArrayList<>();

        final List<String> issued = new CopyOnWriteArrayList<>();

        @Override
        public String request(TxnTokenRequest request) {
            requests.add(request);
            String tenant = Objects.requireNonNullElse(request.requestedTenantId(), "tenant-a");
            String token = TXN.mint(claims -> claims.subject("user-a")
                    .claim(TxnTokens.REQUESTING_WORKLOAD, "spiffe://" + TestTxnTokens.TRUST_DOMAIN + "/ai-agent")
                    .claim(TxnTokens.TRANSACTION_CONTEXT, Map.of(TxnTokens.TENANT_ID, tenant,
                            TxnTokens.IDP_SUBJECT, subjectOf(request.subjectToken()))));
            issued.add(token);
            return token;
        }
    }

    /**
     * 与患者分析同一路径的探针：在请求线程上取本轮身份，再像 Reactor 那样换到另一条线程，经真实 Memory 适配器查两次记忆；查完记下那条线程上
     * 还绑着的会话与租户。
     */
    @RestController
    static class Probe {

        static final String WORKER = "memory-worker";

        final DubboMemoryAgentClient memory = new DubboMemoryAgentClient(CanaryTestPolicies.stable("ai-agent"));

        final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, WORKER);
            thread.setDaemon(true);
            return thread;
        });

        final List<String> leftovers = new CopyOnWriteArrayList<>();

        Probe(MemoryRetrievalRpcService wire) {
            ReflectionTestUtils.setField(memory, "retrievalRpcService", wire);
        }

        @PostMapping("/api/agents/patient-analysis/stream")
        String execute(@RequestBody AgentChatRequest body) throws Exception {
            AgentRequestIdentity identity = AgentRequestIdentity.current(body);
            MemoryRetrievalRpcRequest request = new MemoryRetrievalRpcRequest();
            request.setTenantId(body.tenantId());
            request.setUserId(body.userId());
            request.setPatientId(body.patientId());
            request.setSourceTenantId(body.sourceTenantId());
            worker.submit(() -> {
                memory.retrieve(request, identity);
                memory.retrieve(request, identity);
                leftovers.add("session=" + (TxnTokenBinding.current().isPresent() ? "bound" : "none") + ", tenant="
                        + Objects.requireNonNullElse(TenantContextHolder.getTenantId(), "none"));
            }).get();
            return "verified";
        }
    }

    /**
     * 测试上下文：真实 Spring Security、utils 资源服务器与事务令牌（验证器、会话工厂），Boot 的 issuer-uri 解码器；公钥集合取测试签发方的，
     * user 的业务上下文与令牌服务是替身。业务上下文来源相当于缓存命中，不申请令牌（令牌第一次在查记忆时申请；凭令牌取 user 签的业务上下文
     * 由 utils 的测试覆盖），结果取 user 业务上下文接口的替身。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "test.agent-txn.fixture", havingValue = "true")
    @ImportAutoConfiguration({TomcatServletWebServerAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class, JacksonAutoConfiguration.class,
            PropertyPlaceholderAutoConfiguration.class, ConfigurationPropertiesAutoConfiguration.class,
            SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class, SecurityFilterAutoConfiguration.class,
            FleetResourceServerAutoConfiguration.class, OAuth2ResourceServerAutoConfiguration.class, OAuth2ResourceServerWebSecurityAutoConfiguration.class, FleetTxnTokenAutoConfiguration.class})
    static class Config {

        @Bean
        UserContextModes userContextModes() {
            return UserContextTestModes.of("strict");
        }

        @Bean
        RpcAccessPolicy rpcAccessPolicy() {
            return DubboIdentityBridge.forModel(APPLICATION).orElseThrow().policy();
        }

        @Bean(FleetTxnTokenAutoConfiguration.JWK_SOURCE)
        JWKSource<SecurityContext> txnJwkSource() {
            return TXN.jwkSource();
        }

        @Bean
        TokenServiceStandIn tokenService() {
            return new TokenServiceStandIn();
        }

        @Bean
        SecurityContextSource businessContextStandIn(SecurityContextRpcService resolve) {
            return (userId, requestedTenantId, session) -> resolve.resolve(userId, requestedTenantId);
        }

        @Bean
        SecurityContextRpcService securityContextRpcService() {
            return (userId, requestedTenantId) -> {
                if (!"user-a".equals(userId)) {
                    return SecurityContextResult.of(SecurityContextResult.Status.USER_NOT_FOUND);
                }
                List<String> tenants = List.of("tenant-a", "tenant-c");
                String active = requestedTenantId == null ? "tenant-a" : requestedTenantId;
                if (!tenants.contains(active)) {
                    return SecurityContextResult.of(SecurityContextResult.Status.TENANT_DENIED);
                }
                return SecurityContextResult.ok(SecurityUser.builder().userId("user-a").username("user-a").tenantId(active)
                        .deptId("dept-a").dataScope("SELF").dataScopeDeptIds(List.of()).authorities(List.of())
                        .enabled(true).tenantIds(tenants).build());
            };
        }

        @Bean
        MemoryWire memoryWire(UserContextModes modes) {
            return new MemoryWire(modes);
        }

        @Bean
        Probe probe(MemoryWire wire) {
            return new Probe(wire);
        }
    }
}
