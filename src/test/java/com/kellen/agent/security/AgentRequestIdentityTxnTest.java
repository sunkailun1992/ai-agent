package com.kellen.agent.security;

import com.kellen.agent.dto.AgentChatRequest;
import com.kellen.security.SecurityUser;
import com.kellen.security.oauth2.FleetAuthenticationToken;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.txn.TxnTokenBinding;
import com.kellen.security.txn.TxnTokenRequest;
import com.kellen.security.txn.TxnTokenSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 本轮身份带上本请求的事务令牌会话：与用户取自同一个认证结果（资源服务器开的会话），不取线程上的绑定。
 */
class AgentRequestIdentityTxnTest {

    private static final Instant ISSUED_AT = Instant.parse("2026-01-01T00:00:00Z");

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void currentTakesTheSessionFromTheAuthentication() {
        TxnTokenSession session = session("synthetic-txn-token");
        SecurityContextHolder.getContext().setAuthentication(new FleetAuthenticationToken(jwt(), SecurityContextResult.ok(user()),
                List.of(), "user-a", session));
        // 线程上绑着别的会话（或没绑）都不影响：会话随认证结果走
        try (TxnTokenBinding.Scope ignored = TxnTokenBinding.bind(session("other-txn-token"))) {
            assertThat(AgentRequestIdentity.current(body()).txnSession()).isSameAs(session);
        }
        assertThat(AgentRequestIdentity.current(body()).txnSession()).isSameAs(session);

        SecurityContextHolder.getContext().setAuthentication(new FleetAuthenticationToken(jwt(), SecurityContextResult.ok(user()),
                List.of(), "user-a"));
        assertThat(AgentRequestIdentity.current(body()).txnSession()).isSameAs(TxnTokenSession.unavailable());
    }

    @Test
    void missingSessionIsUnavailable() {
        assertThat(new AgentRequestIdentity("user-a", "tenant-a", null).txnSession()).isSameAs(TxnTokenSession.unavailable());
    }

    private static TxnTokenSession session(String token) {
        return TxnTokenSession.acquiring(new TxnTokenRequest("synthetic-access-token", "tenant-a", null, "https", null),
                request -> token);
    }

    private static Jwt jwt() {
        return Jwt.withTokenValue("synthetic-access-token").header("alg", "RS256").claim("user_id", "user-a")
                .issuedAt(ISSUED_AT).expiresAt(ISSUED_AT.plusSeconds(300)).build();
    }

    private static SecurityUser user() {
        return SecurityUser.builder().userId("user-a").username("user-a").tenantId("tenant-a").deptId("dept-a").dataScope("SELF")
                .dataScopeDeptIds(List.of()).authorities(List.of()).enabled(true).tenantIds(List.of("tenant-a")).build();
    }

    private static AgentChatRequest body() {
        return new AgentChatRequest(null, null, null, "synthetic", null, null, null, null, null, null, "user-a", "tenant-a",
                "source-other", "fixture");
    }
}
