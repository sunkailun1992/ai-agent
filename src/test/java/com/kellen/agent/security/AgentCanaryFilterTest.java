package com.kellen.agent.security;

import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ai-agent 的灰度实例只认给 ai-agent 签的有效授权（服务身份第二期 ai 直连 ai-agent 之后）：流式分析的 POST 与模型查询的 GET 都按灰度
 * 放行并把授权放进 {@link CanaryContext}；不再要求 AgentCard 的 {@code public-base-url} 非空；给别的服务签的授权、别的路径仍拒绝。
 */
class AgentCanaryFilterTest {

    private static final String KEY = randomKey();

    private final AgentCanaryFilter filter = new AgentCanaryFilter(
            new AgentCanaryFilter.Properties(true, true, KEY, "ai-agent", "kellen-local"));

    @AfterEach
    void clear() {
        CanaryContext.clear();
    }

    @Test
    void modelRequestWithAValidGrantIsAccepted() throws Exception {
        AtomicReference<CanaryContext.Snapshot> seen = new AtomicReference<>();
        MockHttpServletResponse response = run("GET", "/api/agents/model", grant("ai-agent", "kellen-local"),
                (request, ignored) -> seen.set(CanaryContext.get()));

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(seen.get()).isNotNull();
        assertThat(seen.get().grant().service()).isEqualTo("ai-agent");
        assertThat(CanaryContext.get()).as("过滤器结束后恢复原状").isNull();
    }

    @Test
    void streamRequestWithAValidGrantIsStillAccepted() throws Exception {
        AtomicReference<CanaryContext.Snapshot> seen = new AtomicReference<>();
        MockHttpServletResponse response = run("POST", "/api/agents/patient-analysis/stream", grant("ai-agent", "kellen-local"),
                (request, ignored) -> seen.set(CanaryContext.get()));

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(seen.get()).isNotNull();
    }

    /** 原来要求 AgentCard 的 public-base-url 非空（只有经网关来的灰度请求）；直连后不再相关，过滤器也不再依赖它。 */
    @Test
    void blankPublicBaseUrlNoLongerRejectsCanaryRequests() throws Exception {
        assertThat(AgentCanaryFilter.class.getConstructors()).singleElement()
                .satisfies(constructor -> assertThat(constructor.getParameterTypes()).containsExactly(AgentCanaryFilter.Properties.class));
        assertThat(run("POST", "/api/agents/patient-analysis/stream", grant("ai-agent", "kellen-local"), (request, ignored) -> {
        }).getStatus()).isEqualTo(200);
    }

    @Test
    void grantForAnotherServiceIsStillRejected() throws Exception {
        assertThat(run("GET", "/api/agents/model", grant("ai", "kellen-local"), (request, ignored) -> {
        }).getStatus()).isEqualTo(403);
    }

    @Test
    void otherAgentPathsAndMethodsAreStillRejected() throws Exception {
        assertThat(run("GET", "/api/agents/other", grant("ai-agent", "kellen-local"), (request, ignored) -> {
        }).getStatus()).isEqualTo(403);
        assertThat(run("POST", "/api/agents/model", grant("ai-agent", "kellen-local"), (request, ignored) -> {
        }).getStatus()).isEqualTo(403);
        assertThat(run("GET", "/api/agents/model", grant("ai-agent", "other-tag"), (request, ignored) -> {
        }).getStatus()).isEqualTo(403);
    }

    private MockHttpServletResponse run(String method, String path, String token, FilterChain chain) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setServletPath(path);
        request.addHeader(CanaryGrant.HEADER, token);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        return response;
    }

    private static String grant(String service, String tag) {
        return CanaryGrant.issue(service, tag, Instant.now().plusSeconds(30), KEY);
    }

    private static String randomKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
