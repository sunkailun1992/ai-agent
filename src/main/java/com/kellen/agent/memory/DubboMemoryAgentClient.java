package com.kellen.agent.memory;

import com.kellen.security.txn.TxnTokenBinding;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryPolicy;
import com.kellen.utils.context.TenantContextHolder;

import com.kellen.rpc.memory.MemoryCandidateRpcRequest;
import com.kellen.rpc.memory.MemoryRetrievalRpcDTO;
import com.kellen.rpc.memory.MemoryRetrievalRpcRequest;
import com.kellen.rpc.memory.MemoryRetrievalRpcService;
import com.kellen.rpc.memory.MemoryWriteRpcDTO;
import org.apache.dubbo.config.annotation.DubboReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Dubbo 版 ai-memory 客户端。
 *
 * <p>查不到记忆时照常分析，只是少了记忆；这次该由 ai-memory 的灰度实例处理时除外：报错，让灰度版本的问题露出来，不当成“没有记忆”。</p>
 */
@Component
@ConditionalOnProperty(name = "spring.cloud.nacos.discovery.enabled", havingValue = "true", matchIfMissing = true)
public class DubboMemoryAgentClient implements MemoryAgentClient {

    private static final Logger log = LoggerFactory.getLogger(DubboMemoryAgentClient.class);

    /** ai-memory 在灰度规则里的服务名。 */
    private static final String MEMORY_SERVICE = "ai-memory";

    private final CanaryPolicy canaryPolicy;

    @DubboReference(init = false, check = false, timeout = 3000)
    private MemoryRetrievalRpcService retrievalRpcService;

    /**
     * @param canaryPolicy 灰度规则，用来判断这次查询是不是由 ai-memory 的灰度实例处理
     */
    public DubboMemoryAgentClient(CanaryPolicy canaryPolicy) {
        this.canaryPolicy = canaryPolicy;
    }

    @Override
    public MemoryRetrievalRpcDTO retrieve(MemoryRetrievalRpcRequest request) {
        return empty("memory disabled or missing trusted identity");
    }

    /**
     * 按本轮已验证的身份查记忆：请求的用户、租户须与身份一致，且带患者与来源分区，否则不调用。
     *
     * <p>调用期间在实际执行线程上绑定本轮的租户与事务令牌会话（Servlet 线程上的绑定不会跟着 Flux 换线程）：utils 的上下文传递过滤器按绑定的
     * 租户写租户附件，事务令牌过滤器按绑定的会话带令牌（ai 带来的就沿用，没带时第一次要用才向 user 申请）。结束后（成功或失败）恢复线程原有的
     * 租户、忽略租户标记与会话。</p>
     */
    @Override
    public MemoryRetrievalRpcDTO retrieve(MemoryRetrievalRpcRequest request,
                                          com.kellen.agent.security.AgentRequestIdentity identity) {
        MemoryRetrievalRpcDTO fallback = empty("memory disabled or missing scope");
        if (request == null || identity == null || !identity.tenantId().equals(request.getTenantId())
                || !identity.userId().equals(request.getUserId())
                || !StringUtils.hasText(request.getPatientId()) || !StringUtils.hasText(request.getSourceTenantId())) {
            return fallback;
        }
        String previousTenant = TenantContextHolder.getTenantId();
        boolean previousIgnore = TenantContextHolder.isIgnore();
        TenantContextHolder.clearIgnore();
        TenantContextHolder.setTenantId(identity.tenantId());
        try (TxnTokenBinding.Scope ignored = TxnTokenBinding.bind(identity.txnSession())) {
            return retrievalRpcService.retrieve(request);
        } catch (RuntimeException exception) {
            if (CanaryContext.get() != null && canaryPolicy.rules().hasCanary(MEMORY_SERVICE)) {
                throw new IllegalStateException("AI memory canary retrieval unavailable", exception);
            }
            log.warn("ai-memory 召回失败，已跳过记忆上下文: {}", safeMessage(exception));
            return empty("memory retrieval failed");
        } finally {
            TenantContextHolder.clear();
            TenantContextHolder.setTenantId(previousTenant);
            if (previousIgnore) {
                TenantContextHolder.ignore();
            }
        }
    }

    @Override
    public MemoryWriteRpcDTO submitCandidate(MemoryCandidateRpcRequest request) {
        // 当前 Agent 只做召回，尚无带可信身份的候选写入入口，不能由 DTO 租户开启写操作。
        return skipped("memory disabled or missing trusted identity");
    }

    static MemoryRetrievalRpcDTO empty(String message) {
        MemoryRetrievalRpcDTO dto = new MemoryRetrievalRpcDTO();
        dto.setEnabled(false);
        dto.setMatched(false);
        dto.setContext("");
        dto.setSourceCount(0);
        dto.setMessage(message);
        return dto;
    }

    static MemoryWriteRpcDTO skipped(String message) {
        MemoryWriteRpcDTO dto = new MemoryWriteRpcDTO();
        dto.setSuccess(false);
        dto.setStatus("SKIPPED");
        dto.setMessage(message);
        return dto;
    }

    private String safeMessage(Throwable throwable) {
        String message = throwable.getMessage();
        return StringUtils.hasText(message) ? message : throwable.getClass().getSimpleName();
    }
}
