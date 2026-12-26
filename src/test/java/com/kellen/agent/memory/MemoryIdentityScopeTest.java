package com.kellen.agent.memory;

import com.kellen.agent.security.AgentRequestIdentity;
import com.kellen.rpc.memory.MemoryRetrievalRpcDTO;
import com.kellen.rpc.memory.MemoryRetrievalRpcRequest;
import com.kellen.rpc.memory.MemoryRetrievalRpcService;
import com.kellen.security.txn.TxnTokenBinding;
import com.kellen.security.txn.TxnTokenRequest;
import com.kellen.security.txn.TxnTokenSession;
import com.kellen.traffic.CanaryTestPolicies;
import com.kellen.utils.context.TenantContextHolder;
import org.apache.dubbo.rpc.RpcContext;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

class MemoryIdentityScopeTest {
    @Test void everyRpcBindsVerifiedTenantAndSessionOnWorkerAndRestoresThemIncludingFailure() throws Exception {
        var worker=Executors.newSingleThreadExecutor();
        try {
            for(String tenant:java.util.List.of("tenant-a","tenant-b"))for(boolean failure:java.util.List.of(false,true)) {
                worker.submit(()->{
                    var session=session("txn-"+tenant);
                    var client=new DubboMemoryAgentClient(CanaryTestPolicies.stable("ai-agent"));
                    ReflectionTestUtils.setField(client,"retrievalRpcService",(MemoryRetrievalRpcService)request->{
                        // 上下文传递过滤器按绑定的租户写附件、事务令牌过滤器按绑定的会话带令牌；适配器自己不写租户附件
                        assertThat(TenantContextHolder.getTenantId()).isEqualTo(tenant);
                        assertThat(TenantContextHolder.isIgnore()).isFalse();
                        assertThat(TxnTokenBinding.current()).containsSame(session);
                        assertThat(RpcContext.getClientAttachment().getAttachment("tenantId")).isNull();
                        if(failure)throw new IllegalStateException("synthetic failure");
                        return new MemoryRetrievalRpcDTO();
                    });
                    var request=request(tenant);
                    var outer=session("outer");
                    TenantContextHolder.setTenantId("prior-worker");TenantContextHolder.ignore();
                    try(var ignored=TxnTokenBinding.bind(outer)) {
                        client.retrieve(request,new AgentRequestIdentity("user-a",tenant,session));
                        assertThat(TenantContextHolder.getTenantId()).isEqualTo("prior-worker");
                        assertThat(TenantContextHolder.isIgnore()).isTrue();
                        assertThat(TxnTokenBinding.current()).containsSame(outer);
                    }
                    TenantContextHolder.clear();
                    client.retrieve(request,new AgentRequestIdentity("user-a",tenant,session));
                    assertThat(TenantContextHolder.getTenantId()).isNull();
                    assertThat(TenantContextHolder.isIgnore()).isFalse();
                    assertThat(TxnTokenBinding.current()).isEmpty();
                    return null;
                }).get();
            }
        } finally {worker.shutdownNow();}
    }
    @Test void bodyScopeAloneOrMismatchedIdentityNeverCallsProvider() {
        var client=new DubboMemoryAgentClient(CanaryTestPolicies.stable("ai-agent"));var calls=new AtomicInteger();
        ReflectionTestUtils.setField(client,"retrievalRpcService",(MemoryRetrievalRpcService)request->{calls.incrementAndGet();return new MemoryRetrievalRpcDTO();});
        client.retrieve(request("tenant-a"));
        client.retrieve(request("tenant-a"),new AgentRequestIdentity("user-a","tenant-b",TxnTokenSession.unavailable()));
        client.retrieve(request("tenant-a"),new AgentRequestIdentity("other-user","tenant-a",TxnTokenSession.unavailable()));
        assertThat(calls).hasValue(0);
    }
    private MemoryRetrievalRpcRequest request(String tenant) {
        var request=new MemoryRetrievalRpcRequest();request.setTenantId(tenant);request.setUserId("user-a");
        request.setPatientId("synthetic-patient");request.setSourceTenantId("different-source");return request;
    }
    private static TxnTokenSession session(String token) {
        return TxnTokenSession.acquiring(new TxnTokenRequest("synthetic-access-token","tenant-a",null,"https",null),ignored->token);
    }
}
