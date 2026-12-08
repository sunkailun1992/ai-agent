package com.kellen.agent.support;

import com.kellen.security.http.HttpAccessPolicy;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.txn.UserContextModes;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.Map;
import java.util.Optional;

/**
 * 测试用的用户上下文模式：RPC 与 HTTP 都按 strict 启动、实际也是 strict（模式不是 off 时 utils 的要求），用户上下文取给定的模式。
 * 只在构造时临时记下启动模式，构造完放回原样，不影响别的测试。
 */
public final class UserContextTestModes {

    private static final String RPC_LINK = "rpc";

    private UserContextTestModes() {
    }

    /**
     * 构造用户上下文模式。
     *
     * @param userContext {@code off}、{@code permissive} 或 {@code strict}
     * @return 模式
     */
    public static UserContextModes of(String userContext) {
        Optional<SecurityMode> rpc = SecurityStartupModes.of(RPC_LINK);
        Optional<SecurityMode> http = SecurityStartupModes.of(HttpAccessPolicy.LINK);
        SecurityStartupModes.resetForTests();
        SecurityStartupModes.record(RPC_LINK, SecurityMode.STRICT);
        SecurityStartupModes.record(HttpAccessPolicy.LINK, SecurityMode.STRICT);
        try {
            StandardEnvironment environment = new StandardEnvironment();
            environment.getPropertySources().addFirst(new MapPropertySource("user-context-modes", Map.of(UserContextModes.KEY, userContext,
                    "fleet.security.rpc.mode", "strict", "fleet.security.http.mode", "strict")));
            return new UserContextModes(environment);
        } finally {
            SecurityStartupModes.resetForTests();
            rpc.ifPresent(mode -> SecurityStartupModes.record(RPC_LINK, mode));
            http.ifPresent(mode -> SecurityStartupModes.record(HttpAccessPolicy.LINK, mode));
        }
    }
}
