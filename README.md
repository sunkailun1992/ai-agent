# ai-agent

`ai-agent` 是 AI 患者分析助手的模型执行层服务。它承载可拆分的 Spring AI Agent 能力，不保存用户会话、聊天记忆、审计数据或业务文件元数据。

主 `ai` 服务仍负责入口、鉴权、会话、审计、文件 token；`ai-agent` 只负责把输入交给模型并返回结果。

代码分支只保留 `main`（正式主干）与短功能分支。分支不自动改变运行 profile；完整功能进入远端 main 并核对后，按本任务授权清理本地与远程功能分支，保护未合、其他 worktree 占用及长期分支。细则见 [分支管理规范](docs/ai-coding/BRANCHING_SPEC.md)。

## 本地启动

缺省 profile 是 `prod`，直接启动就行：`application-prod.yml` 里写着连 Nacos 的地址、命名空间、账号与口令缺省值，连的是现在唯一的一套环境 `github-dev`。IDE 的 working directory、`./gradlew bootRun` 和 `java -jar build/libs/ai-agent.jar` 的当前目录都用本仓库根目录。

要连别处时用进程环境变量 `GITHUB_NACOS_SERVER_ADDR`、`GITHUB_NACOS_NAMESPACE`、`GITHUB_NACOS_GROUP`、`GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD` 覆盖缺省值，本机、服务器、容器与 Kubernetes 都一样，不再建私有的 `config/application-*.yml`。变量设成空串不算没提供，不报错、也不用缺省值，Nacos 客户端把空地址回落到 `127.0.0.1:8848`、把空命名空间当成 public，所以不要留空的键。控制台使用 `18080`，客户端/SDK 使用 `8848`，SDK gRPC 连接使用 `9848`，不能把控制台端口当客户端地址。

灰度实例用 `APP_ENV=prod,canary` 启动：注册名变成 `ai-agent-canary-<标签>`，不往 Nacos 登记 AgentCard、不同步 Prompt，没带有效灰度凭据的请求一律拒绝。谁走灰度由 Nacos `canary.yaml` 的名单与比例决定，怎么开关、代码要守什么见 utils 的 `docs/ai-coding/CANARY_SPEC.md`。

除了引导配置里这一组 Nacos 连接（本仓库公开，靠这台 Nacos 只在内网可达），别的凭据只放在部署方的私有输入里（本机私有文件、目标机的环境文件或集群 Secret）。完整约定见 `docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md`。

## 当前接口

- `POST /api/agents/patient-analysis/stream`
- `GET /api/agents/model?provider=google|deepseek|qwen`

### SSE 执行结果与版本配对

患者分析流的成功 chunk 仍是纯文本 `data`。执行失败在流式响应中发送 `event:error`，
`data` 维持友好提示 `\n[AI Agent 调用失败] 请稍后重试`；不把原始供应商错误写入响应，
也不使用 `id` 承载错误码。业务 Service 保留失败信号，只有 HTTP Controller 把它转成错误事件；
模型／Agent 的 failure 观测不会被友好文本覆盖。输出部分文本后失败仍发送错误事件，
取消保持取消，不生成失败提示。

主 `ai` 请求携带 `X-AI-Stream-Protocol: typed-sse-v1`，本服务以相同响应头确认。
不支持的请求版本在模型执行前返回 HTTP 406。无该请求头的旧调用方仍可消费文本 `data`；
本服务同样返回协议确认头。令牌交换（受众 `github-ai-agent`、`azp=github-ai`）、业务上下文核实的租户和 Memory 租户校验保持原边界。

| AI 消费方 | Agent 执行方 | 行为与交付边界 |
|---|---|---|
| 新版 | 新版 | 读取错误事件；失败不写 success 审计或 assistant 记忆 |
| 新版 | 旧版 | 响应缺少协议确认即失败关闭，不把旧 fallback 文本判作成功 |
| 旧版 | 新版 | 仍能显示友好 `data`，旧 AI 无法读取错误类型，仍可能错误记录 success |

必须配套升级 AI 与 Agent 后再验收。新版 AI 先上线可防止旧协议被当成成功，但旧 Agent
仍可能在响应被拒绝前执行模型；协议拒绝不等于供应商从未执行。回滚也应按配对版本执行。

`0.6.5` 起流里还有心跳（服务间熔断设计稿“流式对话”）：收到请求就回响应头和第一行 `:keep-alive`（以冒号开头的 SSE 注释，
没有 `data`），之后每 15 秒一行，原来的流结束、报错或取消时一起停。取记忆、取附件在另一个线程上做，
不再压在响应头前面；身份、灰度（灰度凭证与发布版本、泳道等流量治理上下文）和链路仍在接口线程上取好再带过去。
客户端按 SSE 标准忽略注释，只读 `data` 的旧调用方不受影响。

| ai | ai-agent | 心跳相关的行为 |
|---|---|---|
| `2.1.6` 起 | `0.6.5` 起 | ai 等响应头最多 8 秒、正文最多 45 秒没数据；心跳保活，模型想得久也不断 |
| `2.1.6` 起 | `0.6.5` 以前 | 没有心跳，响应头要等第一段文字才发：第一段文字 8 秒内没出来、或两段文字间隔超过 45 秒，ai 就断开这一轮 |
| `2.1.6` 以前 | `0.6.5` 起 | ai 跳过注释，行为同以前 |

ai 的这两条时限来自 utils 2.5.0 起的内部 HTTP 设置，ai 从 `2.1.6` 起用上。

所以上线时 ai-agent 先于 ai 重启；ai-agent 升级前不要单独重启 ai。

`PatientAnalysisErrorHttpTest` 使用真实 Spring HTTP、Controller、Service、ChatClient 与模型替身，
覆盖正常、执行失败、部分输出后失败及协议拒绝；`PatientAnalysisCancellationHttpTest`
继续验证活动模型 HTTP 取消；`PatientAnalysisHeartbeatHttpTest` 验证取记忆卡住时已收到响应头和第一行心跳，
以及换线程后取记忆用的仍是本请求的身份、租户、灰度（含流量治理上下文）和链路。默认测试不调用真实模型。

## 当前依赖边界

保留：

- Spring Web / WebFlux
- Spring AI 2
- Spring Cloud Alibaba Nacos discovery/config
- Actuator、Micrometer Prometheus registry、OpenTelemetry API（SDK 由统一 Java agent 提供）

不保留：

- MyBatis-Plus / JDBC / MySQL
- Redis
- RocketMQ
- Seata
- XXL-JOB
- Elasticsearch
- Qdrant

后续如果某个 Agent 真的需要 RAG、离线任务、消息队列或独立持久化，再在对应 Agent 服务中单独引入，不把所有基础设施预先塞进纯执行层。

## 生成参数来源

`0.3.1` 为 DeepSeek 和 Qwen 增加独立的显式配置：

```yaml
ai:
  agent:
    deepseek:
      generation-defaults-source: SERVICE
    qwen:
      generation-defaults-source: SERVICE
```

| 来源 | 实际请求行为 |
| --- | --- |
| `SERVICE`（未配置时的默认值） | 保留旧行为：下发服务绑定的 temperature、top-p 和输出 token 上限；DeepSeek 同时下发 thinking 与 reasoning effort。原输出上限最小 1024 的处理保持。 |
| `DEPLOYMENT` | 不下发上述生成参数，也不下发 provider thinking extra body；由 LiteLLM 原生 deployment 维护生成默认值。保留模型 alias、超时、SDK/options 的零重试与流式 usage 协议。 |

来源不由 URL 内容推断，未知枚举值会在配置绑定时拒绝。两个 provider 可分别迁移；Google 现有原生模型、输出与 thinking 选项不受此开关影响。应用请求 DTO 不新增任意模型 kwargs，不提供第二套模型管理 CRUD。

切到 `DEPLOYMENT` 前，必须先把当前有效的采样、输出上限与思考默认值按原语义配置到对应 LiteLLM deployment，并独立读回；该模式没有 Agent 本地输出硬上限。不能只切开关就假定网关已经保留原 8192 或其它运行值，也不能用源码默认值覆盖实际旧配置。

这些 ChatClient/ChatModel 在启动时构造，当前没有 `RefreshScope` 或模型客户端热重建入口。修改来源或 `SERVICE` 生成参数后需要受控重启并验证实际 wire；Nacos 的 `refreshEnabled` 不代表现有客户端已采用新选项。回滚时显式恢复 `SERVICE` 与原服务参数，再受控重启，不自动探测或回退。

`GenerationDefaultsWireHttpTest` 使用真实 Spring Boot 配置绑定、生产 Provider、Spring AI/OpenAI SDK 和自有回环 HTTP，验证字段缺席/旧值保留、流式 usage、未知枚举拒绝，以及同步/异步 503 只发送一次请求。SDK/options 的 `maxRetries=0` 不扩大为所有底层传输故障都不会连接恢复；现有 SDK 的连接行为保持。

## Nacos 配置

`ai-agent` 启动时从 `DEFAULT_GROUP` 加载：

- `logging.yml`
- `reuse-configuration.yaml`
- `traffic-governance.yaml`
- `actuator.yaml`
- `swagger.yaml`
- `dubbo.yaml`
- `ai-agent-spring.yaml`
- `mybatis-plus.yaml`
- `redis.yaml`
- `seata.yaml`
- `canary.yaml`

当前 fleet 的服务业务配置和 `{svc}-spring.yaml` 已统一放在 `DEFAULT_GROUP`。

`0.3.0` 起 dev/test/prod 不再导入 `ai-model-secrets.yaml`。Google 的完整 `spring.ai.google.genai.api-key` 和 `chat.model` 由 `ai-agent-spring.yaml` 显式提供，代理模式使用 scoped virtual key，并在同一文件配置可选 `ai.agent.google.base-url`；不能只靠高优先级覆盖共享原始密钥。切换前须先完成服务配置的私有发布和读回，源码发布不代表运行配置已经迁移。

`ai-agent-spring.yaml` 的 Agent 参数片段：

```yaml
ai:
  agent:
    provider: ${AI_PROVIDER:google}
    qwen:
      base-url: ${QWEN_BASE_URL:https://dashscope.aliyuncs.com/compatible-mode/v1}
      api-key: ${QWEN_API_KEY:${DASHSCOPE_API_KEY:}}
      model: ${QWEN_CHAT_MODEL:qwen-plus}
      temperature: 0.3
      top-p: 0.8
      max-tokens: 8192
      timeout-seconds: 180
  prompts:
    nacos:
      # Prompt 运行期只从 Nacos AI Prompt Registry 读取；Prompt 正文不再走本地兜底。
      enabled: true
      server-addr: ${custom.infra-nacos-addr}
      namespace: ${custom.namespace}
      username: ${custom.nacos-username:}
      password: ${custom.nacos-password:}
      context-path: ${custom.nacos-context-path:/nacos}
      label: stable
      refresh-interval-millis: 10000
    sync:
      # 启动时按 Nacos Prompt Admin API 字段把 classpath:/prompts/*.prompt.json 发布到 Nacos。
      enabled: true
      dry-run: false
      fail-on-error: false
      publish-new-version: true
      # Nacos 开启 Prompt Pipeline 时，启动自动发布必须使用官方 force-publish；如需人工审批可改为 false。
      force-publish: true
```

`custom.infra-nacos-addr` 来自 `reuse-configuration.yaml`，不要在服务配置里重复写 NAS IP。

同一 `ai-agent-spring.yaml` 的 Google 配置片段：

```yaml
server:
  port: 7310

spring:
  ai:
    model:
      chat: google-genai
    google:
      genai:
        # 显式提供本服务凭据；代理使用 scoped virtual key，不使用管理 master key。
        api-key: ${GOOGLE_GENAI_API_KEY:}
        chat:
          # 必须匹配 key 授权的 native 物理模型，不依赖默认模型。
          model: ${GOOGLE_GENAI_CHAT_MODEL:}
          temperature: 0.3
ai:
  agent:
    google:
      # 空值使用 SDK 官方入口；网关前缀止于 /gemini，修改后需受控重启。
      base-url: ${GOOGLE_GENAI_BASE_URL:}
```

## Nacos AI Registry

Nacos AI Registry 是 Agent 能力目录和接口发现中心。主 `ai` 服务会通过 Nacos 官方 AI SDK 读取 AgentCard，再按 AgentCard 的 `supportedInterfaces` 调用本服务。

当前只登记患者分析 Agent：

- `patient-analysis-agent`
  - 服务地址：`http://<AI_AGENT_HOST>:7310/api/agents/patient-analysis/stream`
  - 传输协议：`HTTP+JSON`
  - 流式传输：开启
  - 技能：`patient-analysis`、`report-analysis`

`<AI_AGENT_HOST>` 必须从主 `ai` 服务运行环境可达。Docker 同网络可以使用
`ai-agent` 主机名；本地 Mac 联调时通常使用 `127.0.0.1` 或本机局域网 IP。

租户可沿用 `orb-ai`。不要把主服务入口 `/api/ai/chat` 填到 Agent 执行层。

## 本地验证

```bash
./gradlew test --no-daemon
```

通用安全、隔离与本批验证边界见 [安全与架构说明](docs/security-architecture-sync.md)。

## 指标与链路观测

管理端点使用既有运维令牌，模型 registry 与 SSE 终态观测、内部采集要求和回滚说明见 [监控采集与回滚](docs/fleet-observability.md)。

本节写于版本 `0.3.2`（当时精确消费 `com:fleet-observability:0.1.2`），当前版本与依赖见文末的版本记录。共享 ECS 配置配套 `logging.structured.json.context.include=false`，固定成员 SPI 合并同名 MDC/KVP 后只写一次身份字段，保留实际 AI 用量和安全摘要，不输出自由 MDC、模型正文或原始异常。固定 `ai-agent.jar` 的 `bootJar` 把 `applicationVersion` 作为增量输入，构建后需读回真实 Manifest；IDEA 仍使用原生 Spring Boot Run/Debug，Gradle用于测试和打包。

本次精确对齐 `com:fleet-observability:0.1.2`，接入 Servlet ERROR 分派再次拒绝时的唯一 HTTP 终态修复；认证、响应和日志安全字段合同保持。源码与测试通过后，目标进程和追踪/日志联结仍须单独读回验收。

从 `0.3.2` 起，每次模型调用的安全元数据合并会保留已报告的终止原因：后续未知值（包括 SDK 的 `_UNKNOWN` 和安全回退 `other`）不能覆盖 `stop` 等已知终止原因，后续已知终止原因仍可更新；全程只有未知值时仍报告 `other`，完全未报告时不补造原因。真实 Spring AI 2.0/OpenAI SDK 4.39 回环 HTTP 回归证明，`stop` 后带空 `delta`、空 `finish_reason` 的兼容用量尾块会被框架转换为 `_UNKNOWN`，旧合并逻辑因此把最终 Span 改为 `other`；修复后保留 `stop` 及末次实际用量。空 `choices` 尾块、未知尾块、后续已知原因和全未知流分别覆盖。这是兼容尾块的源码与合成协议复现，不代表已确认某次实际供应商响应使用该精确形态；部署后的真实安全投影仍须单独验收。响应正文、SSE、用量、取消与重试策略均不由此合并规则改变。

### 第5阶段：完整接入 utils（0.4.0）

依赖改为 `com:utils:2.0.1`、`com:rpc-api:2.0.0`（`traffic-canary`、`fleet-observability` 随 utils 传递），启动类按 `com.kellen` 组件扫描，与其他服务一样使用 utils 的资源服务器与业务上下文、Actuator 运维令牌链、动态数据源、Redis、Seata 与 MyBatis 配置；profile 补导入 `mybatis-plus.yaml`、`redis.yaml`、`seata.yaml`，不再导入 `security-jwt.yaml`。新库 `github_dev_ai_agent`（专属账号、连接上限 10）只由 Flyway V1 建 Seata AT 的 `undo_log`，主库 4、灰度 2 个连接；数据源地址与账号在 Nacos `ai-agent-spring.yaml`。删除 HMAC 服务签名（`AgentServiceAuthenticationFilter`、`AgentSignatureVerifier`、`AgentSessionVerifier`、`ReplayableAgentRequest`、`ai.agent.security.*`）与本服务自写的 Actuator 过滤器及其管理端口桥接，改用 utils 的同类实现：非规范路径（分号、点段、双斜线、编码点）由 Spring Security 的 `StrictHttpFirewall` 直接 400，端点以外的路径要访问令牌，运维令牌只开 Actuator 端点，令牌引用解析不了时服务起不来。需与 ai 1.9.x、网关 BFF 一起切换。

`0.4.1` 将 utils 从 `2.0.1` 升到 `2.0.5`，修复业务上下文的 Dubbo 引用：此前 utils 把引用写成资源服务器自动配置里的嵌套配置，本服务主类在 `com.kellen` 包、默认组件扫描覆盖 utils，嵌套配置被提前当作普通配置处理，早于 `@EnableDubbo` 登记引用注解处理器，引用建不出来，所有用户令牌都按“用户不存在”返回 401（2.0.4 改为单独的自动配置，只由 imports 文件加载）；引用与本服务其他 Dubbo 引用一样在启动时不初始化（2.0.5，`init = false`），第一次需要业务上下文的请求才初始化并连接。另带上 2.0.3 的受保护资源元数据（`authorization_servers` 声明为 Keycloak 签发方）；完整上下文测试不配注册中心，2.0.5 起照常启动。本服务代码不变。

`0.4.2` 去掉 dev、test、prod 三套配置里 Nacos 账号与口令的默认值（原为 `nacos`，即 Nacos 管理员账号）：`custom.nacos-username`、`custom.nacos-password` 只引用 `GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD`，缺值时启动即失败，不再静默以管理员登录（CWE-1392 默认凭据）；值由私有环境提供（IDEA 的 env 文件、Jar 的 application.properties 或容器同名环境变量）。

`0.4.3` 将 `com:utils` 升到 `2.0.6`：服务没配受众时只收受众含 `github-api` 的令牌（落实“受众默认 github-api”，漏配不再变成不校验受众）；本服务的 Nacos 配置照旧显式写受众，行为不变。

`0.4.4` 将 `com:utils` 升到 `2.0.8`（第 5 阶段推迟的小问题）：令牌有效但 user 里没有该用户时由 401 改 403「账号未开通」，网关 BFF 不再反复重新登录；资源服务器核对令牌的 `user_id` 属于它的 `sub`（OIDC Core §5.7），不一致回 403；`iat` 必须有且不能晚于当前时间 60 秒以上；没有业务上下文提供方时启动失败。测试改用 utils 发布的测试夹具 `FakeIssuer`（`com:utils:2.0.8:test-fixtures`），不再自带副本。

`0.4.5` 跟随 `com:utils` `2.0.9` 的排序字段改名（实体基类 `sorting` 改名 `sort`）：本服务库里没有业务表带这一列，不需要迁移；依赖升到 `2.0.9`，表结构测试的基础列清单与编码规范、示例同步改名。

`0.4.6` 将 `com:utils` 升到 `2.1.0`（修 C0110）：资源服务器经 Dubbo 向 user 取业务上下文时，请求还没到 user 的失败（Triple 连接断开待重连的 UNAVAILABLE、没有可用提供方）按指数退避加抖动重试，不再第一次就回 503；接口、配置与 Dubbo 引用不变。

`0.4.7` 将 `com:utils` 升到 `2.1.1`：全部同步 Dubbo 调用改由调用端统一重试——请求没发出（连接待重连、提供方暂被移出可用列表）时在这次调用的超时内退避重试；提供方声明了幂等的方法，请求发出后的连接类失败也重试，最多 3 次并受重试预算约束；超时与业务异常不重试，2.1.0 的业务上下文查询重试随之去掉。本服务经 Dubbo 调 ai-memory 的 `MemoryRetrievalRpcService.retrieve`（ai-memory 已声明幂等）因此也受第二层保护。

`0.4.8` 将 `com:utils` 升到 `2.1.2`：关掉 Dubbo 自带的 Spring Security 认证传递，调用方的认证对象与访问令牌不再随 Dubbo 调用出服务；灰度授权在认证之前写入，认证阶段取业务上下文的 Dubbo 调用按灰度路由，本机经网关的请求不再因选不到提供方返回 503；业务上下文缓存按灰度和稳定分开（Redis 键加路由段），灰度核验没通过的请求不经过缓存。本服务代码不变。本服务自己的 `AgentCanaryFilter`（`HIGHEST_PRECEDENCE + 15`）排在 utils 新过滤器（`+14`）之后，对 `/api/agents/**` 仍有最终决定权。

`0.4.9` 将 `com:utils` 升到 `2.1.3`：加服务身份与 Dubbo mTLS（设计第一期），缺省 `off`、行为与 2.1.2 相同。Nacos 分组 `FLEET_SECURITY` 的策略改成 `permissive` 或 `strict` 并重启后，本服务用 OpenBao 签发的证书（`spiffe://github-dev/ai-agent`，24 小时，到期前自动续期）与其他服务做双向 TLS，提供方按策略里的调用方名单放行；私有目录、OpenBao 地址、信任包指纹三个值走 OS 环境变量（`FLEET_SECURITY_IDENTITY_DIRECTORY`、`FLEET_SECURITY_IDENTITY_OPENBAO_URI`、`FLEET_SECURITY_IDENTITY_BUNDLE_SHA256`，见 kellen-workspace `docs/service-environment.md`）。本服务代码不变。

`0.5.0` 将 `com:utils` 升到 `2.1.4`：修 2.1.3 在 `permissive`、`strict` 下拒掉 Dubbo 自己取提供方元数据的调用：元数据引用不带过滤器链，建流时线程上没有期望，2.1.3 按“没有期望”拒绝；2.1.4 起按这次调用自带的接口名用同一规则求期望（框架接口接受信任域内任意身份）。本服务代码不变。版本按 VERSIONING_SPEC 的逢 9 进位从 `0.4.9` 升到 `0.5.0`，不是新的发布线。

`0.5.1` 将 `com:utils` 升到 `2.1.5`：收掉服务身份第一期补审的问题：启动模式不是 `off` 时，服务或引用最终的 filter 配置去掉了身份过滤器就启动失败；不经过滤器链的调用只认 Dubbo 取元数据的 `MetadataService`、`MetadataServiceV2`，其余按“没有期望”拒绝；推送的安全策略按 SPIFFE ID 校验，写错不再中断配置刷新，启动时策略不合法直接启动失败；续期遇到虚拟机错误先记 ERROR，OpenBao 客户端的 HTTP 调试日志会带出凭据时记 WARN。本服务代码不变。

`0.5.2` 将 `com:utils` 升到 `2.1.6`：修 2.1.5 的回归：2.1.5 的身份过滤器守卫把 Dubbo 自己在内部模块导出的 `MetadataService`、`MetadataServiceV2`（Dubbo 固定 `filter=-default`）也拦下了，提供方不导出元数据服务，消费方本地元数据缓存未命中时找不到服务；2.1.6 起守卫只放过内部模块里这两个接口，业务模块里的同名接口与 Dubbo 其他内部服务照常核对。本服务代码不变。

`0.5.3` 将 `com:utils` 升到 `2.1.7`：收掉服务身份第一期推迟的 7 条小问题：建流时连接未就绪（取不到连接、握手没在本次调用剩余时间内完成、握手途中断开）不再算身份拒绝，标“未发出”交给统一重试；injvm 调用按本地放行，引用不是 Triple 协议族（tri、grpc）的远程协议两种模式都拒绝，没写协议的引用限定为 tri,grpc；身份文件换证书刷盘，启动时私钥与证书不配对用 AppRole 重新取证；运行中改用 AppRole 时先核对信任包指纹；换证书刷新连接时保住并发的断线重连。本服务代码不变。

`0.6.0` 将 `com:utils` 升到 `2.2.2`（服务身份第二期：内部 HTTP mTLS；utils 2.2.2 起身份过滤器挂到每一条安全链，HTTP 启动模式不是 off 时有链缺它就启动失败；内部 HTTP 客户端在 TLS 模式下不按注册中心元数据退回明文。）：ai 改为经内部 HTTP 客户端直连 ai-agent，`AgentCanaryFilter` 不再要求 AgentCard 的 `public-base-url` 非空（不再依赖注册配置），并放行带给 ai-agent 签的有效灰度授权的 `GET /api/agents/model`（与原有的流式分析 `POST` 一样按灰度走）；授权给别的服务、别的路径仍回 403。AgentCard 地址与发布照旧。

`0.6.1` 将 `com:utils` 升到 `2.2.5`（服务身份第三期：事务令牌），调 ai-memory 时带上本请求的事务令牌：
- `AgentRequestIdentity` 带上本请求的事务令牌会话，与用户取自同一个认证结果：ai 在 `Txn-Token` 头带来的令牌由 utils 的资源服务器核对（同一用户、同一 Keycloak 主体、同一租户、带 `fleet.rpc`）后沿用；没带或核对不过时，第一次调 ai-memory 时才以 ai-agent 自己的服务身份向 user 申请，同一请求至多申请一次（失败也记住，不再重试）。
- `DubboMemoryAgentClient` 在实际调用的线程上绑定本轮的租户与会话，结束后（成功或失败）恢复线程原有的租户、忽略租户标记与会话。租户附件改由 utils 的上下文传递过滤器按绑定的租户写（`tenantId`、`tenant-id`、`X-Tenant-Id`），不再手写 `tenantId` 附件；事务令牌由 utils 的消费方过滤器按策略表（`MemoryRetrievalRpcService` 要求用户上下文）放进 `txn-token` 附件。
- 拿不到令牌时：strict 计 `fleet.user.context.decisions{link=rpc,side=consumer,result=rejected}`（原因 `missing_token` 或 `acquisition_failed`），不发请求，本轮按原有降级跳过记忆上下文（灰度请求照旧报错）；permissive 计 `would_reject`，不带令牌照调。
- 用户上下文模式缺省 `off`，行为与 `0.6.0` 相同。回滚：退回 `0.6.0`（用户上下文模式须为 `off`）。

`0.6.2` 将 `com:utils` 升到 `2.2.6`（服务身份第三期终审修复）：本服务代码不变。取不到事务令牌的公钥集合时，验证报暂不可用（strict 回 503），不再记成令牌无效；沿用入站事务令牌、请求又没带租户头时，按令牌里的租户取业务上下文。回滚：退回 `0.6.1`。

`0.6.3` 将 `com:utils` 升到 `2.3.0`，Spring Boot 升到 `4.1.3`、Spring Cloud 升到 `2025.1.5`（4.0.x 的免费支持 2026-12-31 结束）。Boot 4.1 把 OAuth2 资源服务器的自动配置拆成解码器与过滤器链两个类，测试里的类名一换二，行为不变。Google 的模型名与输出上限改读 `spring.ai.google.genai.chat.model`、`spring.ai.google.genai.chat.max-output-tokens`（Spring AI 2.0 弃用 `chat.options.*`），不再读旧键；Nacos 的 `ai-agent-spring.yaml` 已同步改键。回滚：只撤升 Boot 的提交（`e014546`），回到 Boot 4.0.9、utils 2.2.6，按新的补丁号发布，不复用 `0.6.2`；模型键的改动不撤，Nacos 也不用改。

`0.6.4` 将 `com:utils` 升到 `2.4.0`（S3 兼容存储改用 AWS SDK v2、删除 MinIO，本服务不用对象存储）：生产代码、接口与配置不变。表结构与 AgentCard 注册两类测试移到 `src/integrationTest`，改由 CI 起临时 PostgreSQL 18 与 Nacos 容器（开着客户端鉴权），第一次在 CI 上实际执行；不再需要 NAS 上的测试库、Nacos 和 `FLEET_PG_TEST`、`NACOS_A2A` 开头的环境变量。CI 逐类核对实际执行数，有跳过就失败；本机没有 Docker 时整类跳过。回滚：退回 `0.6.3`（utils 2.3.0），没有数据库变更。

`0.6.5` 将 `com:utils` 升到 `2.5.1`（服务间熔断限流，设计稿见 kellen-workspace `docs/superpowers/specs/2026-12-15-service-resilience-design.md`）：
- 流式接口收到请求就回响应头和第一行心跳，之后每 15 秒一行；取记忆、取附件换到 `boundedElastic` 线程上做，身份、灰度凭证、流量治理上下文和链路在接口线程上取好带过去（见上文“SSE 执行结果与版本配对”）。
- 模型连续 180 秒没有任何返回（正文、思考内容都算，开头等第一块也算）就取消这一轮，流以错误事件结束，指标 `ai.agent.model.call` 记 `failure`，另在这次调用的链路下记一行 WARN（`event=ai.model.idle_timeout`，只有供应商、模型名和时限）。只限两次返回的间隔，不限总时长；供应商不回传思考内容时（比如没开思考摘要），想的这段时间也算在 180 秒里。Gemini 的连接设置和 DeepSeek、Qwen 整次调用 180 秒的设置不动。
- 取附件：连接 5 秒、读 15 秒，原来不限时。读超时限的是两次收到数据的间隔，不限整次读取：附件一直一点一点地来，就会一直等（附件是平台签名的地址，风险低）。
- 三个新键 `ai.agent.model-idle-timeout`、`ai.agent.attachment.connect-timeout`、`ai.agent.attachment.read-timeout` 都有缺省值，Nacos 不用加；要改写进 `ai-agent-spring.yaml` 并重启，见 [`docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md`](docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md)。
- 借数据库连接最多等 1000 毫秒（原 3000）。
- utils 2.5.0 带来的：经 Dubbo 调 ai-memory、经内部 HTTP 申请事务令牌和取事务令牌公钥，都加了按目标的熔断和并发上限，由 Nacos `fleet.resilience.mode` 控制（缺省 `off`；模板上线时 `observe`，2026-12-23 起 `enforce`）；内部 HTTP 的各段超时和取 Keycloak 公钥的超时（连接 2 秒、读 5 秒）不随开关变。熔断打开或并发满时，取记忆照原有降级跳过记忆上下文（灰度请求照旧报错）。提供方的异常出口统一整形，ai-memory 的原始异常不再传到本服务（本服务只按失败处理）。
- utils 2.5.1 修的：安全头改在请求开头写，观测过滤器在异步开始以后不在接口线程上读响应头。有了心跳，第一行在接口方法刚返回时就可能由推送线程写出；2.5.0 下这时接口线程上 Spring Security 还在补写安全头，两个线程同时改 Tomcat 不加锁的响应头，偶尔丢安全头，严重时截断响应。本服务代码不用为此改，但要用 2.5.1。
- 对使用方：ai 不用改也能用（注释被跳过）；新版 ai 要配本版才不会在 8 秒、45 秒处断开，所以 ai-agent 先于 ai 重启。
- 回滚：先把 `fleet.resilience.mode` 切回 `observe` 或 `off`（立即生效），再退版本：ai 先退回 `2.1.5`（utils 2.4.0），再把本服务退回 `0.6.4`（utils 2.4.0），顺序与上线相反（新版 ai 配旧版本服务会在 8 秒、45 秒处断开）。没有数据库变更，Nacos 里多出来的键旧版会忽略。

`0.6.6` 去掉 dev、test、prod 三套配置里 Nacos 地址的默认值（原为开发环境 Nacos 的私网地址，公开仓库不该带）：`custom.nacos-ip` 先读 `GITHUB_NACOS_DEV_SERVER_ADDR`、再读 `GITHUB_NACOS_SERVER_ADDR`，两者都缺时启动即失败（Nacos 配置解析报 `illegal URI: http://${GITHUB_NACOS_SERVER_ADDR}/…`），不再静默连到写在仓库里的地址；值由私有引导文件 `config/application-dev.*`、托管启动的 application.properties 或同名环境变量提供。生产代码与接口不变。回滚：退回 `0.6.5`（熔断限流那一版，仍带默认地址）。

`0.7.0` 环境由部署时给：三个 profile 的 Nacos 地址只读 `GITHUB_NACOS_SERVER_ADDR`，命名空间（也就是环境名）只读 `GITHUB_NACOS_NAMESPACE`，都不带默认值，仓库里不再写环境名；`GITHUB_NACOS_DEV_SERVER_ADDR`、`GITHUB_NACOS_DEV_NAMESPACE` 不再读，升级前先把私有引导文件或进程环境里的键名改过来、补上命名空间。同一份制品靠这组变量部署到任意环境：开发机用私有引导文件，服务器与容器用进程环境变量，Kubernetes 用 values 与 Secret。`com:utils` 升到 `2.6.0`（`com:fleet-identity` `1.3.0`：可以用 Kubernetes 服务账号令牌向 OpenBao 取证；策略文件可放行没有证书的存活、就绪探针，缺省关），同一版起 Nacos 里的地址与端口只写在共享地址表 `reuse-configuration.yaml` 一份里，换服务器只改它；`environment` 指标标签缺省取环境名（`custom.namespace`），不再写死开发环境的名字，`observability.environment` 照旧可以覆盖。接口不变。回滚：退回 `0.6.6`（utils `2.5.1`）并把键名改回去（utils 的配置校验脚本只认新键名，各仓库与 utils 一起退），没有数据库变更。

`0.7.1` Nacos 连接信息写回引导配置（维护者 2026-12-25 定）：dev、test、prod 三个 profile 的 `custom.nacos-ip`、`custom.namespace`、`custom.nacos-username`、`custom.nacos-password` 改成 `${变量:缺省值}`，拉下代码、选好 profile 就能连上，不再靠开发机上的私有文件。每个 profile 只连自己的环境：dev 连 `github-dev`、test 连 `github-test`、prod 连 `github-prod`，账号是该环境的应用账号 `<环境名>-app`；dev 与 test 带口令缺省值，生产环境还没有建、prod 的口令仍由部署给。同名变量 `GITHUB_NACOS_SERVER_ADDR`、`GITHUB_NACOS_NAMESPACE`、`GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD` 照旧可以覆盖（OS 环境变量优先于私有引导文件，私有引导文件优先于缺省值），服务器、容器与 Kubernetes 的部署方式不变。本仓库公开，写进来的地址与口令随之公开，靠的是这台 Nacos 只在内网可达；换地址或口令时 9 个服务一起改，utils 的配置校验会点名漏改的服务。生产代码与接口不变，不需要改私有文件，也不需要为这一版重启。回滚：退回 `0.7.0`（utils 的配置校验脚本只认新写法，各仓库与 utils 一起退），没有数据库变更。

### 服务镜像

`ci.yml` 的 `Service Image` 任务调用 utils 的可复用工作流 `service-image.yml`，把这个仓库构建成镜像，并核对镜像配置、证书能不能并入信任库、应用取不到 Nacos 配置时会不会明确失败。推送到 `main` 才发布到 GHCR（`linux/amd64` 与 `linux/arm64`，带物料清单与签名的来源证明），拉取请求和手动触发不发布。标签、按摘要引用和核对签名的办法见 utils 的 `ops/image/README.md`。

同一个镜像可以部署到任意环境，也能当灰度实例跑（部署时给 `APP_ENV=prod,canary`）。引导配置随 jar 进了镜像，所以镜像里带着连 Nacos 的缺省值，其中有应用账号的口令。部署不靠这些缺省值，`APP_ENV`、`GITHUB_NACOS_*` 等变量都在部署时给：服务器上用 utils 的 `ops/compose/services`，Kubernetes 用 utils 的 `ops/k8s/fleet`。

`0.7.2` 跟 `com:utils:2.6.1`（`fleet-identity` 1.3.1）：1.3.0 取证书续期抖动用的随机算法在 `jdk.random` 模块里，只带 JRE 的镜像没有这个模块，服务在容器里一启动就失败；1.3.1 改用 `java.util.Random`。开发机跑完整 JDK，行为不变。镜像由 utils 的可复用流水线构建，见“服务镜像”一节。生产代码与接口不变，不需要改私有文件，也不需要为这一版重启。回滚：退回 `0.7.1`（它做成的 JRE 镜像起不来），没有数据库变更。

`0.8.0` 只有一份环境配置，按名单和比例走灰度（维护者 2026-12-26 定；`com:utils` 升到 `2.7.0`）：引导配置只剩 `application.yml` 与 `application-prod.yml`，缺省 profile 就是 `prod`；`application-dev.yml`、`application-test.yml` 删除，再写 `APP_ENV=dev` 或 `test` 会启动失败。连的还是原来 dev 那一套环境，四项缺省值与覆盖用的变量不变；私有引导文件 `config/application-dev.yml` 不再需要，移走。不给 `APP_ENV` 起的是正常实例，灰度实例用 `APP_ENV=prod,canary`；谁走灰度由 Nacos `canary.yaml` 决定，改了不用重启。开发机专用的那一套本机灰度（Nacos `local-canary.yaml`）去掉。查记忆失败时，只有这次该由 ai-memory 的灰度实例处理才报错。删去本服务自己的 `AgentCanaryFilter`：灰度凭据统一由 utils 的网页入口核对，管全部业务接口，不再只放行两个路径。灰度实例不往 Nacos 登记 AgentCard、不同步 Prompt。上线前先发布 Nacos 的 `canary.yaml` 与 `traffic-governance.yaml`。回滚：退回 `0.7.2`，移走的私有引导文件放回去；没有数据库变更。

`0.8.1` 跟 `com:utils:2.7.1`：Dubbo 升到 3.3.8，消费端的 TLS 上下文由 utils 直接交给 Dubbo，两处过渡补丁随之撤掉。本服务代码、接口与配置不变，没有数据库变更；新旧版本能混着跑。本服务的 `build.gradle` 自己写了 Dubbo 版本，跟着改成 3.3.8：utils 用到 3.3.8 才有的类，留在 3.3.7 时第一次建 TLS 连接就报类找不到。回滚：退回 `0.8.0`，utils 与 Dubbo 一起退。

`0.8.2` 跟 `com:utils:2.7.2`：响应已经开始输出以后才出错的，不再当成处理完了：由 utils 自动装上的 `CommittedResponseExceptionResolver` 断开连接、记一条错误，调用方会报错，看得出没收全；对方自己断开的只记 DEBUG。还没开始输出的不变。本服务代码、接口与配置不变，没有数据库变更；新旧版本能混着跑。回滚：退回 `0.8.1`。

### 终端身份与 Memory 租户

全部 `/api/agents/**` 由 utils 的资源服务器保护：只收 ai 经 RFC 8693 令牌交换取得的 Keycloak 令牌（受众 `github-ai-agent`、`azp=github-ai`、RS256），网关签给业务后端的 `github-api` 令牌 401，别的客户端签的 403。用户取令牌的 `user_id`，活动租户由 user 服务的业务上下文核实（`X-Tenant-Id` 只能选用户所属的租户，停用用户与他人租户 403）；`AgentRequestIdentity.current` 还要求请求正文的 user/tenant 与之一致，否则在模型/Memory 调用前 403。`X-Open-*` 等旧 HMAC 头一律不再起作用，`caller`、正文租户和 `sourceTenantId` 均不能建立用户授权；令牌不放入正文、返回 DTO、日志或异常。

Servlet 入口捕获的不可变身份（用户、活动租户与本请求的事务令牌会话）独立于线程状态传入 Memory adapter；每次 RPC 在实际执行线程绑定这一轮的租户与会话（utils 的上下文传递过滤器据此写租户附件，消费方过滤器据此带事务令牌），并在成功、失败时恢复线程原有的租户、忽略租户标记与会话。`sourceTenantId` 只是业务来源分区，不覆盖授权租户。没有可信身份时（非请求线程）只执行不带 scoped Memory 的模型路径，不从 DTO 默认值恢复租户；候选记忆写入当前没有可信授权入口，因此失败关闭。

### SSE 取消与厂商 HTTP 释放

Spring AI 2.0.0 的 Google 同步 `ResponseStream` 会占用订阅线程，默认流适配未将取消绑定到 SDK HTTP 资源；OpenAI-compatible 的异步流也不能仅靠下游 Flux 取消来证明 HTTP 连接已关闭。`StreamingCancellationAdvisor` 在受限工作池订阅，并恢复本轮模型 trace；后续背压请求不排回阻塞的订阅线程，保证生成中的 SSE 可以持续写出。

每次订阅持有独立 HTTP Call 句柄。Google 使用官方 `ClientOptions.customHttpClient` 监听本轮同步 Call，认证模式、credentials-uri 和默认零超时保持。`0.2.9` 有意将 Google SDK 总尝试数改为 1、关闭其 OkHttp 连接失败重连，并只为 Google 模型设置上层零重试；不注册全局 RetryTemplate。OpenAI-compatible 通过请求级临时随机标记关联异步 Call，传输拦截器在出网前移除标记；原 options 和自定义头不被改写。正常完成、失败、取消和订阅装配失败均释放本轮句柄，不调用共享客户端的 `cancelAll`，也不关闭其他请求的客户端或连接池。成功读完或关闭的响应先解除 Call 绑定。

`PatientAnalysisCancellationHttpTest` 用真实 Spring Boot HTTP、Agent Controller/Service、ChatClient 和 Google/OpenAI SDK 连接回环持续 SSE 替身：读取首帧时上游仍在生成，关闭客户端后核对模型取消、厂商 HTTP 断开、唯一终态和父子 trace。取消的用量不标成最终值。另有共享客户端并发隔离、先取消后创建 Call、句柄清理、默认认证模式与超时回归。真实厂商链路仍须单独验收；Servlet 断连的识别发生在后续写出或容器通知时。

Google Developer API 可选 `ai.agent.google.base-url` 接入 native gateway；为空时使用 SDK 既有官方入口。代理 URI 应止于 `/gemini`，不带 `/v1beta` 或模型方法路径；现有 `spring.ai.google.genai.api-key` 可注入 scoped virtual key。参数归属、启动生效、版本与回滚边界见 [Google native gateway 接入](docs/google-native-gateway.md)。该客户端改造的自动化验证使用回环合成上游；实际配置发布、服务重启与真实 provider 验收必须另行取证，不能由源码或测试结果推定。

模型部署、上游凭据、virtual key 与调用治理统一由 LiteLLM 原生控制台维护，Agent 不复制一套模型管理 CRUD。应用只从私有 OS 环境读取本服务的最小权限 key；Nacos 保留服务连接与 `${GITHUB_*_API_KEY}` 占位符。尚未通过目标部署网络及 native 协议验收的 provider 可按私有迁移回执暂保直连，不得自动回退或将其写成已切流。配置归属与不同模型能力边界见 fleet 模型控制面说明（`../utils/ops/ai-gateway/README.md`）。
