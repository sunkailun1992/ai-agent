package com.ai.agent;

import com.kellen.config.web.ReqInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 应用上下文加载测试。
 */
@SpringBootTest(classes = com.ai.agent.TestAiAgentApplication.class, properties = {
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.ai.google.genai.api-key=test-key",
        "logging.file.path=build/logs",
        "logging.file.name=build/logs/ai-agent-test.log"
})
class AiAgentApplicationTests {

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping mappings;

    /**
     * 空测试体：上下文启动成功即通过。
     */
    @Test
    void contextLoads() {
    }

    /**
     * 本服务不再有自己的灰度过滤器：灰度凭据由 utils 的拦截器核对，真实应用里两个业务接口都要经过它。
     */
    @Test
    void businessEndpointsPassTheSharedCanaryCheck() throws Exception {
        for (Map.Entry<String, String> endpoint : List.of(Map.entry("GET", "/api/agents/model"),
                Map.entry("POST", "/api/agents/patient-analysis/stream"))) {
            MockHttpServletRequest request = new MockHttpServletRequest(endpoint.getKey(), endpoint.getValue());
            request.setContentType("application/json");
            ServletRequestPathUtils.parseAndCache(request);
            HandlerExecutionChain chain = mappings.getHandler(request);
            assertThat(chain).as("%s", endpoint).isNotNull();
            assertThat(chain.getInterceptorList()).as("%s", endpoint).hasAtLeastOneElementOfType(ReqInterceptor.class);
        }
    }
}
