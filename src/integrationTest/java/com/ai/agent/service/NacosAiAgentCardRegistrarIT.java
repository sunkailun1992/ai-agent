package com.ai.agent.service;

import com.alibaba.nacos.api.PropertyKeyConst;
import com.alibaba.nacos.api.ai.AiFactory;
import com.alibaba.nacos.api.ai.AiService;
import com.alibaba.nacos.api.ai.model.a2a.AgentCardDetailInfo;
import com.alibaba.nacos.api.ai.model.a2a.AgentInterface;
import com.kellen.agent.config.AgentRegistryProperties;
import com.kellen.agent.service.NacosAiAgentCardRegistrar;
import com.kellen.test.containers.SharedNacos;
import com.kellen.test.containers.SharedNacos.NacosConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AgentCard 自动注册集成验证：注册器把卡发布到 CI 起的临时 Nacos（开着客户端鉴权），再用另一个客户端读回。
 *
 * <p>不配对外地址，核对注册器把接口地址写成探测到的本机 IP。本机没有 Docker 时整类跳过；
 * Nacos 的口令每次启动现生成。</p>
 */
@Testcontainers(disabledWithoutDocker = true)
class NacosAiAgentCardRegistrarIT {

    /**
     * 容器把 HTTP 与 gRPC 端口映射到随机号，客户端要知道两者的差。注册器自己建客户端、没有这项配置，
     * 所以用 Nacos 客户端认的同名 JVM 系统属性给，测完还原。
     */
    private static final String GRPC_PORT_OFFSET = "nacos.server.grpc.port.offset";

    private static NacosConnection nacos;

    private static String originalOffset;

    @BeforeAll
    static void pointClientsAtTheContainer() {
        nacos = SharedNacos.shared();
        originalOffset = System.getProperty(GRPC_PORT_OFFSET);
        System.setProperty(GRPC_PORT_OFFSET, Integer.toString(nacos.grpcPortOffset()));
    }

    @AfterAll
    static void restoreGrpcPortOffset() {
        if (originalOffset == null) {
            System.clearProperty(GRPC_PORT_OFFSET);
        } else {
            System.setProperty(GRPC_PORT_OFFSET, originalOffset);
        }
    }

    private static AgentRegistryProperties properties() {
        return new AgentRegistryProperties(
                true,
                nacos.serverAddr(),
                "",
                nacos.username(),
                nacos.password(),
                "/nacos",
                "",  // 对外地址留空：自动探测本机 IP
                7310,
                false,
                "1.0",
                "1.0.0",
                "orb-ai",
                "Orb AI");
    }

    @Test
    void registersPatientAgentCardWithRealIpEndpoint() throws Exception {
        AgentRegistryProperties props = properties();
        NacosAiAgentCardRegistrar registrar = new NacosAiAgentCardRegistrar(props, 7310);
        AiService reader = AiFactory.createAiService(readerProps(props));
        try {
            registrar.register();

            String url = firstInterfaceUrl(reader.getAgentCard("patient-analysis-agent"));
            assertNotNull(url, "AgentCard 接口地址为空");
            assertFalse(url.contains("ai-agent"), "接口地址仍是服务名而非真实 IP: " + url);
            assertTrue(url.matches("http://\\d+\\.\\d+\\.\\d+\\.\\d+:7310/api/agents/patient-analysis/stream"),
                    "接口地址不是“本机 IP + 端口 + 路径”: " + url);
        } finally {
            registrar.shutdown();
            reader.shutdown();
        }
    }

    private static String firstInterfaceUrl(AgentCardDetailInfo card) {
        if (card == null) {
            return null;
        }
        if (card.getSupportedInterfaces() != null && !card.getSupportedInterfaces().isEmpty()) {
            AgentInterface first = card.getSupportedInterfaces().get(0);
            if (first != null && first.getUrl() != null) {
                return first.getUrl();
            }
        }
        return card.getUrl();
    }

    private static Properties readerProps(AgentRegistryProperties props) {
        Properties p = new Properties();
        p.setProperty(PropertyKeyConst.SERVER_ADDR, props.serverAddr());
        p.setProperty(PropertyKeyConst.USERNAME, props.username());
        p.setProperty(PropertyKeyConst.PASSWORD, props.password());
        p.setProperty(PropertyKeyConst.CONTEXT_PATH, "nacos");
        return p;
    }
}
