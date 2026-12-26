# AGENTS.md

本文件是 `ai-agent` 项目的 AI 编码入口。AI 修改本项目代码前，必须先阅读本文件，再按任务风险阅读对应规范和真实代码。

## Nacos 配置注释要求

- 新增或修改 Nacos 配置、模板、引导配置及渲染/发布工具前，必须阅读 [Nacos 注释与归类规范](docs/ai-coding/NACOS_COMMENT_SPEC.md)。
- 每个 dataId 写明职责、环境归属、消费者；每个可调参数写明用途、必要单位、格式、空值及开关影响。YAML 使用 `#` 注释，渲染结果必须保留说明。
- 注释整理保持键、类型、值、占位符和列表/import 顺序不变；发布前读回权威配置并备份，使用旧版本比对/CAS，发布后逐项读回。真实凭据不得进入 Git 或注释。
- 只处理明确授权的仓库及环境；Yudao 项目排除，不随本规范同步修改。

## 通用工程与 Git 交付约束

- 个人 GitHub 仅保留 `main` 长期分支，不再创建 `test/preprod`；短功能分支交付后清理。Git 分支不自动决定 profile/namespace。每个服务只有一份 `application-prod.yml`，缺省 profile 就是 `prod`（维护者 2026-12-26 定，不要再加 dev、test）；灰度实例用 `APP_ENV=prod,canary`，见 utils 的 `docs/ai-coding/CANARY_SPEC.md`。Nacos 的地址、命名空间、账号、口令写在里面当缺省值（维护者 2026-12-25 定，不要再去掉），同名变量 `GITHUB_NACOS_*` 可以覆盖；公共库 `com` 坐标保持；不能复制公司环境或业务分支规则覆盖。
- 修改前先核仓库、HEAD、dirty、worktree 和其他会话，再 fetch；普通新目标从最新 origin/main 建短分支，同一任务续作和用户明确基线按现有授权处理。完整功能与必需跨仓配套一起验证交付。
- 本任务已授权合 main 并清理时，完整功能进入远端 main 且包含关系读回通过后清理本地和远程功能分支；未合、被其他 worktree 使用或仍有唯一工作时保留。保护 `main`，不强推，不用强删绕过检查。细则见 `docs/ai-coding/BRANCHING_SPEC.md`。
- 高风险变更必须有独立风险验证，不能只依赖实现者的唯一自证测试；Review 可按需补充，不增加已授权提交/合并/推送的人工批准门禁。纯文档运行差异、路径和凭据检查，不机械重跑 Java 测试。
- 修改版本前读 `docs/ai-coding/VERSIONING_SPEC.md`：MINOR/PATCH 各为 0–9，`1.2.9 -> 1.3.0`、`1.9.9 -> 2.0.0`；先核远端、tag、在途分支和已发布制品占用，同批只升一次，纯规范不升业务版本，不覆盖旧 tag/同版制品。
- Git 集成、CI、远端制品、部署和实际验收分别取证；当前任务已给出的授权持续有效，未覆盖的外部发布动作仍需明确授权。
- 维护者本人，以及维护者本机用维护者账号运行的 Claude / Codex 会话，可以直接合并到 `main`：合并前本机验证命令全过，合并后看 CI，红了马上修。推送后读回精确提交的 CI 结论。
- 云端会话（`CLAUDE_CODE_REMOTE=true`，或会话里没有本机配置）只推会话分支，由维护者或本机会话合并。其他人的代码走 PR：CI 全绿、维护者审核批准、评审对话解决后再合并。代理不修改 ruleset 与仓库权限，除非用户当场明确要求。
- 测试必须稳定可重复，按 `docs/ai-coding/TESTING_SPEC.md`「测试稳定性」：不依赖时序、连接复用或执行顺序；偶发失败按缺陷处理，不用重试、跳过或删除测试掩盖。

## 项目定位

- 项目名称：`ai-agent`
- 项目类型：AI Agent 执行层服务
- 技术栈：Java 21、Spring Boot 4、Spring AI 2、Spring Cloud Alibaba、Nacos、Dubbo、Gradle Wrapper、`com:rpc-api`、`com:utils`（第5阶段起与其他服务一样完整接入）
- 外部模型：Google Gemini、DeepSeek/OpenAI-compatible、通义千问 DashScope/OpenAI-compatible
- 核心职责：承载可拆分的 Spring AI Agent 执行逻辑，对外提供患者分析与报告解读 Agent 接口
- 核心风险：模型 Provider 选错、Prompt 污染、外部媒体 URL SSRF、密钥泄露、患者资料越权、日志输出用户隐私、把主 `ai` 服务的会话状态误搬到 Agent 层

## 修改前阅读顺序

1. `docs/ai-coding/README.md`
2. `docs/ai-coding/AI_CODING_GUIDE.md`
3. `docs/ai-coding/AI_DIRECTORY_STRUCTURE_GUIDE.md`
4. `docs/ai-coding/AI_COMMENT_STYLE_GUIDE.md`
5. `docs/ai-coding/AI_DESIGN_PATTERN_GUIDE.md`
6. `docs/ai-coding/AI_ENGINEERING_GUARDRAILS.md`
7. `docs/ai-coding/BRANCHING_SPEC.md`：确认分支命名、短分支生命周期、release/hotfix、tag 和清理规则。
8. `docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md`：确认环境、Nacos namespace、Java profile 和前端客户端边界。
9. `docs/ai-coding/VERSIONING_SPEC.md`：确认 `group = 'com'`、`version = '1.0.0'`、补丁递增和消费者同步规则。
10. `docs/ai-coding/RPC_API_CODING_SPEC.md`：涉及 Dubbo RPC provider、consumer、接口或 DTO 时必须阅读。
11. `docs/ai-coding/TESTING_SPEC.md`：确认业务模块 SpringBootTest、真实 HTTP 集成测试、模型 fake/stub 和 AssertJ 边界。
12. `docs/ai-coding/SECURITY_CODING_SPEC.md`
13. `docs/ai-coding/NACOS_CONFIG_SPEC.md`：修改 Nacos 配置中心、共享 dataId 或 `application.yml` import 前必读。
14. 目标 Controller、Service、DTO、配置或测试

## 项目边界

- `ai-agent` 是执行层，不是用户入口层；App、管理端和其他 HTTP 客户端仍通过主 `ai` 服务或网关访问。
- 主 `ai` 服务负责入口、鉴权、会话、审计、文件 token、普通聊天记忆。
- `ai-agent` 不直接写 `ai_chat_memory`、`ai_chat_message`、文件对象或用户登录表。
- Agent 只能返回模型执行结果、结构化候选结果或流式文本；是否保存、推进状态、切换会话、推送外部系统由主服务控制。
- 模型选择必须通过 `AiChatClientProvider`，业务代码不得直接绑定某个模型供应商。
- 当前 Provider 允许值为 `google` / `deepseek` / `qwen`；新增 Provider 必须补齐白名单、配置、文档、测试和回滚说明。
- DeepSeek/Qwen 的 `generation-defaults-source` 只接受 `SERVICE`（默认，保留旧服务参数）或 `DEPLOYMENT`（省略服务生成参数，继承 LiteLLM 原生 deployment）；不能根据 URL 猜测，也不能让隐式 Java 默认值覆盖已选择的 deployment 来源。Google 的既有选项独立保留。
- 模型客户端在启动时构造，生成来源和服务选项变更必须受控重启，不能因 Nacos `refreshEnabled` 宣称已热生效。切到 `DEPLOYMENT` 前先读回原生生成默认值与输出上限；Agent 不额外保有该模式的输出硬上限。真实 wire、配置发布和运行态分别验收。
- 业务调用方已解析并传入的角色 Prompt 优先；主 AI 业务的角色源由其数据库维护。Agent 独立调用且未收到 Prompt 时，才按显式开关读取 Nacos AI Prompt Registry 或 `ai.prompts.*` 兜底；公开配置默认关闭 Registry 与启动同步，不把同一业务 Prompt 同时交给两个控制面编辑。代码中的长 Prompt 不能成为运营主数据。
- 测试分层按 `docs/ai-coding/TESTING_SPEC.md` 执行；核心 Agent 链路不能只靠 mock 或纯对象 `assertThat`，必须补 Spring Boot 级别测试。
- 患者分析 Agent 必须保留医疗安全边界，不能替代医生诊断、治疗、用药或急救判断。
- 多模态附件 URL 默认不可信，必须限制协议、MIME、远端 Content-Type、数量和大小；不得支持本地文件路径、classpath、ftp、jar 等协议。
- `application.yml` 只保留本地启动和 Nacos import 入口。模型部署、上游 provider 凭据与调用治理以 LiteLLM 原生控制台为唯一源；Agent 通过私有 OS 环境持有自己的最小权限 virtual key，Nacos 服务配置只引用占位符与网关连接信息。经明确记录的未迁移 provider 可暂保原直连凭据，但不能据此恢复共享模型密钥导入。数据库、注册发现等基础设施配置继续由 Nacos 管理，所有真实值不得进入 Git。
- `ai-agent-spring.yaml` 位于当前全局 Nacos 配置 group `DEFAULT_GROUP`；不要再新增 `group=test` 的服务配置引用。
- `ai-agent` 不放业务表：自己的库 `github_dev_ai_agent` 里只有 Seata AT 的 `undo_log`（第5阶段起与其他服务一样接入 utils 的动态数据源，数据源块固定 `seata: true`）。表结构只由本服务 `src/main/resources/db/migration` 的 Flyway 迁移管理，已提交的迁移文件不修改，新库保持空库，由首次启动时的 Flyway 建表，utils 在建数据源之前先执行迁移；不手工执行任何公共脚本。
- 身份只来自资源服务器（utils：只收 ai 经令牌交换取得、受众 `github-ai-agent`、`azp=github-ai` 的 RS256 令牌），用户取令牌的 `user_id`，活动租户经 user 服务业务上下文核实（`X-Tenant-Id`），`AgentRequestIdentity.current` 还要求请求正文的用户与租户一致；不恢复 HMAC 服务签名或任何身份请求头。Actuator 运维令牌由 utils 的 `ActuatorSecurityConfig` 统一保护，不在本服务另写过滤器。
- 新增本服务对外 Controller、服务前缀，或新增后续独立 Agent 服务需要经网关访问时，必须同步评估 `../gateway` 的 Nacos `gateway-spring.yaml`；需要 Swagger UI 聚合的服务要先保证对应网关文档路径返回 200，再加入 `springdoc.swagger-ui.urls`。
- 跨服务 Dubbo RPC 接口和 DTO 统一维护在同级 `../rpc-api`；`ai-agent` 只实现或调用契约，不在本服务或 `utils` 复制接口定义。
- 本项目不得引入交易、K 线、下单、账户、行情、Discord、Apple 订阅等量化业务能力。

## 验证命令

```bash
./gradlew -q compileJava
./gradlew test
./gradlew clean build
bash scripts/check-secrets.sh
```

涉及 `rpc-api` 契约、模型 Provider、Prompt、多模态、Nacos 配置或接口契约时，必须执行完整构建或说明不能执行的原因。

## 禁止事项

- 禁止重新引入 Maven 构建。
- 禁止把模型调用散落到 Controller。
- 禁止把 Provider 名称、模型名、URL 或密钥写死在业务代码里。
- 禁止提交真实密钥、数据库密码、Webhook 或生产配置值。
- 禁止在 `ai-agent` 新增业务表、DDL、Entity、Repository 或 Mapper；确需持久化时回到主 `ai`、`rag` 或独立业务服务，并按目标服务表设计规范处理。
- 禁止把用户输入直接拼 SQL、文件路径、URL 目标或系统命令。
- 禁止提交 `.DS_Store`、本机绝对路径、临时日志和无关构建产物。
