package com.kellen.agent.memory;

import com.kellen.agent.security.AgentRequestIdentity;
import com.kellen.rpc.memory.MemoryRetrievalRpcDTO;
import com.kellen.rpc.memory.MemoryRetrievalRpcRequest;
import com.kellen.rpc.memory.MemoryRetrievalRpcService;
import com.kellen.security.txn.TxnTokenSession;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryTestPolicies;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 查记忆失败时：该由 ai-memory 的灰度实例处理的请求报错，其余照旧当作没有记忆。 */
class DubboMemoryAgentClientCanaryTest {

    private static final AgentRequestIdentity IDENTITY = new AgentRequestIdentity("user-a", "tenant-a", TxnTokenSession.unavailable());

    @AfterEach
    void clear() {
        CanaryContext.clear();
    }

    @Test
    void aFailedCanaryRetrievalIsReportedInsteadOfHidden() {
        CanaryContext.set(CanaryTestPolicies.MARKED);

        assertThatThrownBy(() -> failing("ai-memory").retrieve(request(), IDENTITY)).isInstanceOf(IllegalStateException.class)
                .hasMessage("AI memory canary retrieval unavailable");
    }

    /** ai-memory 没有灰度实例时，灰度请求也由正常实例处理：不能因为它出错，就让名单里的人整轮分析失败。 */
    @Test
    void canaryRequestsServedByANormalAiMemoryDegradeLikeEveryoneElse() {
        CanaryContext.set(CanaryTestPolicies.MARKED);

        MemoryRetrievalRpcDTO result = failing("ai-agent").retrieve(request(), IDENTITY);

        assertThat(result.isEnabled()).isFalse();
        assertThat(result.getMessage()).isEqualTo("memory retrieval failed");
    }

    @Test
    void normalRequestsDegradeEvenWhenAiMemoryHasACanaryInstance() {
        assertThat(failing("ai-memory").retrieve(request(), IDENTITY).getMessage()).isEqualTo("memory retrieval failed");
    }

    /** 查记忆总是失败的客户端；{@code canaryServices} 是登记了灰度实例的服务。 */
    private static DubboMemoryAgentClient failing(String... canaryServices) {
        DubboMemoryAgentClient client = new DubboMemoryAgentClient(CanaryTestPolicies.stable("ai-agent", canaryServices));
        ReflectionTestUtils.setField(client, "retrievalRpcService", (MemoryRetrievalRpcService) request -> {
            throw new IllegalStateException("synthetic failure");
        });
        return client;
    }

    private static MemoryRetrievalRpcRequest request() {
        MemoryRetrievalRpcRequest request = new MemoryRetrievalRpcRequest();
        request.setTenantId("tenant-a");
        request.setUserId("user-a");
        request.setPatientId("synthetic-patient");
        request.setSourceTenantId("different-source");
        return request;
    }
}
