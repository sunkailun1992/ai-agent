# GitHub 环境配置入口规范

个人项目与美联公司开发环境分别维护。代码只用 main（正式主干）和短功能分支，不再建 test、preprod 长期分支（见 `BRANCHING_SPEC.md`）；Git 阶段不自动切换 Spring profile 或 Nacos namespace，也不代表环境已部署。

| profile | Nacos 地址 | 命名空间（环境名） |
|---|---|---|
| dev | `${GITHUB_NACOS_SERVER_ADDR:<现在这台 Nacos 的 host:port>}` | `${GITHUB_NACOS_NAMESPACE:github-dev}` |
| test | 同上 | `${GITHUB_NACOS_NAMESPACE:github-test}` |
| prod | 同上 | `${GITHUB_NACOS_NAMESPACE:github-prod}` |

连 Nacos 的地址、命名空间、账号、口令写在三个 profile 的 `application-<profile>.yml` 里当缺省值（维护者 2026-12-25 定），拉下代码、选好 profile 就能连上，不靠开发机上的私有文件；四项都写成 `${变量:缺省值}`，同名变量可以覆盖。每个 profile 只连自己的环境（`dev` 连 `github-dev`，`test` 连 `github-test`，`prod` 连 `github-prod`），账号是该环境的应用账号 `<环境名>-app`（不是管理员）；dev 与 test 带口令缺省值，生产环境还没有建，口令不带缺省值、由部署给。本仓库公开，写在这里的地址与口令随之公开，靠的是这台 Nacos 只在内网可达；换地址或口令时 9 个服务一起改，utils 的配置校验会点名漏改的服务。`GITHUB_NACOS_DEV_SERVER_ADDR`、`GITHUB_NACOS_DEV_NAMESPACE` 不再读，更早的 `NACOS_NAMESPACE` 同样不读。profile 只决定加载哪个 `application-<profile>.yml`，`test`、`prod` profile 名称不代表已经建立或部署对应环境；不得指向公司 dev 临时替代。公共约定以 utils 的 `docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md` 为准。

application.yml 仅保留端口、服务名、默认 APP_ENV=dev 与 GITHUB_NACOS_GROUP。application-*.yml 同时声明连接地址、namespace、config/discovery 绑定和本 profile 的 spring.config.import。真实中间件、业务开关和密钥仍在对应 Nacos；不将业务配置搬回本地 profile。

config 与 discovery 共用 custom.nacos-ip/custom.namespace。Dubbo、Nacos AI Registry 和 Prompt SDK 也必须显式引用它们；独立 SDK 的 username/password 不能假设继承 Spring Cloud 配置。Gateway 不承担业务认证。

个人环境的可提交模板、私有渲染、CAS 发布、数据库与统一 X File Storage 入口统一见同级 utils/ops/README.md。私有配置保存在 ~/.config/kellen-github/，本机 dev 不需要引导文件（连接信息在 application-dev.yml 里有缺省值），要覆盖时用各服务根目录的 config/application-dev.yml（也可用 .yaml，旧的 config/application-dev.properties 仍兼容），三种文件名都已加入 .gitignore，权限必须为 0600；两者都不进 Git。前端不连接 Nacos，后端 base URL 沿用 http://localhost:7100。

本机直接启动时不需要任何私有文件：地址、命名空间、账号、口令取 application-dev.yml 里的缺省值，分组缺省 DEFAULT_GROUP。要换成别的值时用同名变量覆盖（GITHUB_NACOS_SERVER_ADDR、GITHUB_NACOS_NAMESPACE、GITHUB_NACOS_GROUP、GITHUB_NACOS_USERNAME、GITHUB_NACOS_PASSWORD）：OS 环境变量优先，其次是私有引导文件，都没有才用缺省值；私有引导文件同目录 yml 与 properties 并存时，同名属性以 properties 为准。开发机上已有的私有引导文件与托管启动给的同名变量照旧生效，所以只改 yml 里的缺省值时，要同时改掉或删掉私有的那一份。IDE working directory 必须为当前服务仓库根；bootRun 默认使用该目录，java -jar 也从该目录执行。无需修改 application.yml 或预先 export。服务器、容器与 Kubernetes 上由进程环境变量给（Kubernetes 经 values 与 Secret），显式启用 test/prod 时不读取 dev 私有文件，用对应 profile 文件里的缺省值，进程环境变量可以覆盖；生产环境还没有建，口令不带缺省值，不给时启动失败。服务器、容器与 Kubernetes 上必须显式给 `APP_ENV=test` 或 `prod`；不给时缺省是 `dev`，那是开发机形态：网关不注册、主端口只监听 `127.0.0.1`，别的机器连不上；其余 Java 服务改用灰度服务名 `<服务名>-canary-<标签>`，按原服务名找不到，没带灰度授权的业务请求一律拒绝，Nacos 的 `local-canary.yaml` 没标就绪时也不注册；`test`、`prod` 没有这些设置，网关在 `prod` 下另外缺省关闭 Swagger UI 与 OpenAPI 文档。变量设成空串不算没提供：不报错、也不用缺省值，Nacos 客户端把空地址回落到 127.0.0.1:8848、把空命名空间当成 public，所以私有文件与环境里不要留空的键。

当前个人 Nacos 的控制台使用 18080，Spring Cloud/SDK server-addr 使用 8848，客户端 gRPC 使用 9848；控制台 URL 不能直接作为 server-addr。命名空间 ID 与环境名相同（开发环境是 github-dev），与显示名一致。Nacos 的地址与开发、测试环境应用账号的口令写在引导配置里（见上）；管理员账号、生产环境的口令与别的凭据只放在部署方的私有输入里（本机私有文件、目标机的环境文件或集群 Secret），不进仓库。

只读校验：在 utils 运行 python3 ops/scripts/verify_configuration.py。发布前读回旧配置，已有内容更新必须 CAS；发布后逐项读回，不能以命令成功代替运行验收。

## 服务间熔断与超时（0.6.5 起）

本服务新加的键如下，都绑定在 `AgentProperties`（前缀 `ai.agent`），没配时用代码里的缺省值，Nacos 不用加；要改就写进 `DEFAULT_GROUP/ai-agent-spring.yaml`，启动时读一次，改了要重启 ai-agent。值留空按缺省值；超出下面的范围时启动失败，消息只写键名；写的不是时长格式（如 `abc`）时，Spring Boot 连同原值一起报错。utils 2.5.0 带来的公共键（`fleet.resilience.*`、`fleet.http.internal.*`、Redis 超时等）见同级 utils 的 `docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md`“服务间熔断与超时（2.5.0 起）”。

| 键 | 在哪 | 没配时 | 模板值 | 改后 |
|---|---|---|---|---|
| `ai.agent.model-idle-timeout`（模型连续多久没有任何返回就结束这一轮；正文、思考内容都算，开头等第一块也算；只限间隔，不限总时长） | `DEFAULT_GROUP/ai-agent-spring.yaml`（模板未写） | 180s | — | 重启 |
| `ai.agent.attachment.connect-timeout`（取附件建连接） | 同上 | 5s | — | 重启 |
| `ai.agent.attachment.read-timeout`（取附件时两次收到数据的间隔，等响应头也算；不是整份附件的总时长） | 同上 | 15s | — | 重启 |

- 模型无返回的时限要大于 0；附件的两个超时按整毫秒交给连接（0 表示不限），所以要在 1 毫秒到 int 能表示的毫秒数（约 24.8 天）之间。
- 借数据库连接最多等多久（`spring.datasource.dynamic.druid.max-wait`）由 3000 改为 1000 毫秒，写在本仓库 `application.yml`，随版本发布。
- 心跳间隔（15 秒）写在 utils 的 `SseHeartbeat` 里，不是配置项。
