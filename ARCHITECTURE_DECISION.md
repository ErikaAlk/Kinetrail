# Kinetrail（身迹）架构决策

日期：2026-09-14。状态：**离线研究定案；阶段 0–3 已按本决策实现并在本地 workerd 验证；真实数据与上线资格（G1–G5）未验证**。实现阶段的变更见文末“实现阶段变更”。

本轮完整阅读原任务书。文档中的建议和历史“已核实”陈述作为待检验材料，不作为已执行授权。用户随后明确：真实凭据尚未配置，先交付离线 spike、fixture 驱动测试与架构文档，保留真实验证 gate；目标 ChatGPT Project 是“减肥计划”。本轮未部署、未登录 FitDays、未接触真实健康数据，也未编写生产服务。

## 决策

**V1 实现目标选择 Cloudflare Worker + D1 + OAuth Provider 的 KV + Cloudflare Access OIDC。** 这是离线证据支持的实现选择，不是云端上线验收通过。Node 22 Docker + SQLite 作为明确回退路线。若真实 CN 网络、资源上限或鉴权 gate 失败，先用最小复现确认，再切换；不能为了守住预选平台截断测量数据。

理由：SDK 的 crypto、UUID、fetch、数值无损 JSON、MCP Web Standard transport 已在 workerd 实际通过；D1 raw 往返和 batch 约束失败回滚通过；Provider 已完成本地合成 OAuth 授权码/PKCE/降权测试。Worker 减少单用户常驻服务器运维。真实六年数据规模、CPU/内存、Access 登录、CIMD 和 ChatGPT 回调未验证，保留阻断上线的 G1–G5。

```mermaid
flowchart LR
    C[ChatGPT 项目聊天] --> O[OAuth 与 MCP Worker]
    A[Access OIDC 本人登录] --> O
    O --> Q[快照查询与训练事务]
    O --> S[独立刷新任务]
    S --> F[FitDays 只读接口]
    F --> R[内存中筛选与秘密阻断]
    R --> D[(D1 测量版本与训练事实)]
    Q --> D
    O --> K[(KV 仅 OAuth 状态)]
```

### 组件取舍

| 组件 | 决定 | 放弃项与理由 |
| --- | --- | --- |
| FitDays | 固定 `fitdays-api@1.0.4`，自有小适配层注入 `fetchImpl`，调用公共 `request()`；不 fork | 不 fork 两个仓库，不延续摘要/内存缓存/stdio 子进程体系；现有扩展点够用 |
| MCP | ~~直接用 SDK 的 Web Standard Streamable HTTP~~ 实现阶段改为自带无状态 JSON-RPC 处理（见文末）；V1 无 UI | 不使用 supergateway 和常驻子进程；不引入 Agents、Durable Object 仅为协议包装 |
| 数据库 | D1 保存测量版本、批次、索引、训练版本/事件/幂等结果 | KV 最终一致性不适合事实、锁或幂等；不从 KV 读取即时训练结果 |
| KV | 仅 Provider 所需 `OAUTH_KV` | 不存 FitDays 密码、邮箱、token；OAuth 状态属于独立受保护域，不属于 raw_records |
| R2 | 暂不需要 | 原始记录超出 D1 单行限制时优先 D1 分块；加密离站备份目标由部署阶段指定，不为预期规模先加对象存储 |
| 身份 | Access for SaaS OIDC，固定本人 `(issuer, sub)` 白名单 | 不自建密码库。不能直接把 Access HTML 登录墙挡在 MCP/token/metadata 前，也不能把 Access token 当 MCP token |
| Node 回退 | Node 22.23.2 + 单容器服务 + SQLite WAL + TLS 反代；外部标准 OAuth AS | Docker 本机未安装，镜像、AS 和部署全部未验证；不因 JS 在 Node 22 跑通就标 Docker 通过 |

Worker 内存上限为 128 MB；免费 CPU 预算远低于付费档。不能根据 1 KB 合成样本推算真实账户一定适合免费档。[Workers 限制](https://developers.cloudflare.com/workers/platform/limits/)

D1 单行/字符串/BLOB 上限 2,000,000 bytes，单查询最多 100 个绑定参数；事务使用固定 `batch()`，不能模拟跨请求 BEGIN/COMMIT。将单份 raw 文本按 256 KiB 分块，manifest 保存完整哈希和长度；先写分块，原子发布完整版本，未发布块不可查询。事务的 CAS、冲突回滚、发布原子性仍须在最终 D1 schema 验收。[D1 限制](https://developers.cloudflare.com/d1/platform/limits/)、[D1 Database API](https://developers.cloudflare.com/d1/worker-api/d1-database/)

KV 不用于训练 read-after-write、唯一性判定或分布式锁。[KV 一致性](https://developers.cloudflare.com/kv/concepts/how-kv-works/)

## 当前上游证据

2026-09-14 通过匿名 HTTPS clone 并读源码，两个 checkout 保持无改动。第三方参考位于 `Workspace/vendor/`，不混入项目实现。

| 仓库 | HEAD /提交时间 | 当前包与实现 |
| --- | --- | --- |
| [fitdays-api](https://github.com/roquerodrigo/fitdays-api/tree/e448d72db0a2f7cea88a4e4a1fd63681b730d7d0) | `e448d72db0a2f7cea88a4e4a1fd63681b730d7d0` / 2026-09-07T19:14:36-03:00 | 1.0.4；Node >=22；无运行时依赖；MIT；lockfile v3 |
| [fitdays-mcp-server](https://github.com/roquerodrigo/fitdays-mcp-server/tree/143207e5c4d32874e14fc09e1742d01370ac8485) | `143207e5c4d32874e14fc09e1742d01370ac8485` / 2026-09-10T07:00:43-03:00 | 1.2.0；SDK 1.30.0、fitdays-api 1.0.4、zod 4.4.3；MIT；lockfile v3 |

源代码修正了任务书的部分假设：

- MCP `src/index.ts` 是 **stdio**；Dockerfile 的 `supergateway@3.4.3` 包装 Streamable HTTP，当前基镜像是 `node:26-slim`，不是 Node 22。镜像并未按 digest 固定。
- SDK README 提及 `loginWithPhone()`，但当前导出的类并无此方法；只有 `login(email,password)` 向 login body 发送 `email`。手机号能否放在该字段登录 **未验证**，不能承诺支持或猜 phone endpoint。
- SDK `request()` 已公开，能避开 `parseSyncFromServerData()`；但仍先 JSON.parse。严格数值保真必须在 fetch response text 层捕获。
- `parseSyncFromServerData()` 把缺失/null 列表改成 `[]`，且 malformed ext_data 会抛错终止整批。已用 mock 复现。
- `request()` 对 JSON `code:302` 无域名白名单、无跳数上限地递归；HTTP redirect 又默认跟随。所有调用先经固定 HTTPS origin/path 白名单、`redirect:manual`、总跳数/超时/字节预算后才能发送。已验证恶意第二跳未发送。
- `FitDaysApiError.response` 保存完整响应，非 JSON 错误 message 带响应前缀；上游示例的 `console.error(err)`、签名 URL 日志及 test-sync 原始落盘路径禁止复制。
- 上游五个工具裁剪字段、设备工具暴露 MAC、history 默认包含删除记录、查询会懒加载全量同步。这些语义不继承。
- refreshToken 仅被接收并存入 session，未找到刷新方法；token 有效期、失效代码、真实编辑/删除行为均 **未验证**。
- `syncAll()` 实际为 2160 天，不是从账户起点开始的“全部历史”。首次同步必须指定明确起点并验证覆盖范围。

不依赖 `nibu147/fitdays-mcp-worker`：没有取得可审计代码；本次网页请求失败也不证明它当前可读，继续排除。

### 依赖与许可证

spike 固定 Provider 0.10.3、SDK 1.30.0、FitDays 1.0.4、Zod 4.4.3，Inspector 2.6.0、esbuild 0.28.2、Miniflare 5.20260911.1-alpha；准确解析版本/完整性在 `research/spike/package-lock.json`。上游 MCP 运行时 lock 审计和本轮全部 spike 依赖审计均为 0 个已报告漏洞，见 `research/*audit.json`；这不等于不存在漏洞。

Miniflare 4.20260730.0 曾被审计检出 sharp/undici 高危项，改用当前修复的 alpha 后重跑通过。5.x 需官方 `convertV4MiniflareOptions`，旧 README 简例不能直接当新 API。宿主 Node 24.16.0 下 Inspector 在输出后出现 Windows libuv 退出崩溃；Node 22.23.2 同样流程正常退出。因此复现命令固定 Node 22。生产无 Inspector/Miniflare。

两个上游 MIT 允许复用，但分发复制的代码须保留版权及许可文本。完整第三方清单由 lock 实际依赖生成，禁止用“顶层 MIT”代表所有传递依赖。FitDays API 的服务条款/逆向访问许可与开源代码许可证是两回事；真实条款接受性 **未验证**，不作法律结论。

## OAuth 定案

以 `https://<部署域名>` 为 issuer，resource 精确为 `https://<部署域名>/mcp`。地址为占位方案，不代表已部署。

| 路径 | 实现与边界 |
| --- | --- |
| `/.well-known/oauth-protected-resource/mcp` | Provider 提供 RFC 9728 metadata；最低只读 scopes，不能无差别要求写权限 |
| `/.well-known/oauth-authorization-server` | Provider 提供发现；S256、真实 client 方法、准确 issuer |
| `/authorize` | handler 验证 client/redirect/resource/PKCE；上游本人登录后展示明确 consent |
| `/callback` | Access OIDC 回调；校验 state/nonce、签名、iss/aud/exp 与本人 sub；上游 token 不进入 MCP |
| `/oauth/token` | Provider 授权码交换、刷新；验证资源绑定；撤销按其实际 metadata 指定 endpoint |
| `/oauth/register` | Provider 提供 RFC 7591 动态注册；`registrationPolicy` 只接受 `https://*.chatgpt.com` 回调，注册客户端不自动过期 |
| `/mcp` | Provider 先验 token，然后每工具检查当前 token.scope 与 owner；不是 grant.props 中旧 scopes |
| `/healthz` | 自有探活，只返回存活状态，不调用 FitDays，不暴露身份/数据；不是 OpenAI 强制标准路径 |

Access 的 OIDC authorization/token/JWKS 路径从实际控制台复制，当前形式为团队域名下 `/cdn-cgi/access/sso/oidc/<CLIENT_ID>/{authorization,token,jwks}`。部署时先走本人身份绑定，不能用模型提供的 email 或 `_meta.openai/subject` 作为授权证据。[Cloudflare MCP 身份方案](https://developers.cloudflare.com/cloudflare-one/access-controls/ai-controls/secure-mcp-servers/)

客户端身份用静态预注册加受限动态注册，**不启用 CIMD**（`clientIdMetadataDocumentEnabled:false`）。原因：CIMD 要求 Worker 抓取 `https://chatgpt.com/oauth/client.json`，而 Cloudflare 运行时会强制给子请求加 `Cf-Worker` 头（代码无法覆盖，2026-10-25 实测 `Headers.delete`/空值都不生效），chatgpt.com 对该头返回 403，同一出口 IP 用 curl 与 Node 请求同一 URL 都是 200。CIMD 解析失败会让 `/authorize` 只回「客户端或回调地址无效」（生产 `/oauth/token` 对该 client_id 返回 `invalid_client`），重新授权必然失败。现在 ChatGPT 的客户端在 `src/clients.ts` 里按 Provider 的 KV 形状静态登记，由 Worker 在 `/authorize`、`/oauth/token` 前写入，其余客户端走 `/oauth/register`。公开发现、resource 参数、每请求 bearer 和 audience 校验仍是协议义务。[MCP 2026 授权](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization)

OpenAI 当前文档支持 CIMD 的 `none`/`private_key_jwt`；Provider 0.10.3 的 CIMD 路径采用 `none`，本实现不使用该方法。ChatGPT 回调必须复制连接界面实际值；静态登记的回调是 `https://chatgpt.com/connector_platform_oauth_redirect`，OpenAI 改地址时必须同步改 `src/clients.ts`。[OpenAI Authentication](https://developers.openai.com/plugins/build/auth)

注意版本差异：GitHub main 已出现 `validateToken()`，安装的 0.10.3 暴露的是 `env.OAUTH_PROVIDER.unwrapToken()`；用其 `scope` 建权限上下文，**不能用 `grant.scope` / `grant.props.scopes`**。本地 downscope 测试已验证。Provider 的 opaque token 不按 JWT 解码；由固定 issuer 的 Provider 校验存在性/有效期和 audience。OIDC JWT 才做签名/iss/aud/exp 验证。[Provider 项目](https://github.com/cloudflare/workers-oauth-provider)

## 同步与失败策略

只有 `refresh_data` 和后台定时刷新会访问 FitDays 并写镜像；所有查询只读已发布快照，缺少数据返回 EMPTY，过期返回 stale。默认不在 read 工具里偷偷重登/拉取。

第一版候选：增量重叠 7 天、每周一次指定起点至今的 reconciliation；这是待真机校准的策略值，不是已证明可靠的 API 保证。`start_time` 映射 newest，`end_time` 映射 oldest，源码已证实映射，服务端包含端点/截断/分页未验证。保留窗口 manifest、记录数、coverage 状态；缺失记录不推断为删除。来源明确 tombstone 才产生新删除版本。

一次同步先 staged 写完整记录版本，全部校验后发布批次；中途失败不推进 checkpoint，不让查询见到半个新快照。数据库 lease + fencing generation 防止重叠刷新及旧任务晚到覆盖新结果；不拿 KV 充当锁。普通刷新冷却 60 秒、full 24 小时；每次请求 15 秒、整个任务 120 秒、上游最多两次有限退避重试，值均需真实 gate 校准。鉴权失败只允许一次重新登录；不猜 refresh endpoint。

真实凭据只通过 `SecretReader` 接口：`FITDAYS_LOGIN`、`FITDAYS_PASSWORD`、`FITDAYS_REGION`（cn）。Worker 用 Secret bindings；Docker 用只读 `/run/secrets/...`。不用普通 `.env`、tool 参数或 CLI 参数。登录结果/token/等价密码摘要仅存请求内存；日志禁完整 URL、body、headers、上游 error 对象。阻断重定向不需泄露目标 URL，仅记稳定错误码。[Workers Secrets](https://developers.cloudflare.com/workers/configuration/secrets/)

## 备份、恢复与回退

D1 Time Travel 免费 7 天、付费 30 天；它不是长期独立备份。[Time Travel](https://developers.cloudflare.com/d1/reference/time-travel/)

实施要求：每日加密导出（公钥加密，解密私钥不在 Worker），保留最近 30 个日备份及 12 个月备份，存入用户确认的独立存储；恢复到隔离数据库，校验记录数、raw hash、事件链、幂等收据和查询结果后切换 binding。恢复会改变数据，须具体审核。彻底删除需撤销 OAuth、移除 DB/分块/备份并等待平台保留期，不能声称单条 SQL 已清除所有副本。当前导出/恢复演练 **未验证**。

若 Worker gate 失败：同样的 raw/event contract 放到 SQLite，Node 22 直接 Streamable HTTP，不采用上游 stdio 网关。AS 优先托管标准 OAuth（例如 Auth0 的静态公开客户端，具体计划/配置未验证），复用 Access OIDC 也必须补独立 AS；不把 OAuth Provider 当通用 Node 包。若不愿增加托管 AS，需单独评估 oidc-provider，不能在本阶段宣布完成。SQLite 单实例 WAL、在线备份 API 和加密离站副本；不是直接拷贝运行中的 db 文件。

CSV 降级是新增 `source=manual_fitdays_csv` 导入适配器，经过相同归一化/趋势层，记录列名、单位与缺失指标。CSV 无法提供原始阻抗等未导出字段时显式 `coverage=partial`，不冒充 FitDays full。同样不得将 CSV 中计划或建议导成训练事实。

## 验证与阻断关卡

| 项目 | 本轮状态 | 证据/剩余条件 |
| --- | --- | --- |
| SDK raw/parsed、未知字段、null/missing/[]、错误 JSON | 已验证，合成 | `research/spike/fitdays-check.mjs` |
| 数值 lexeme、MD5/UUID/fetch | 已验证，Node 22 + workerd | `research/spike-results.json` |
| Inspector tools/list + read | 已验证，Node HTTP + Worker | `research/node-results.json`；Worker 使用回环代理内存注入合成 token |
| OAuth 发现、S256、code replay、invalid bearer、错误 audience、降权 | 已验证，本地静态 client/合成身份 | `research/spike/check.mjs`；不是 Access/ChatGPT 验收 |
| 客户端身份登记（静态记录 + 动态注册准入） | 已验证，workerd | `tests/oauth-client.test.ts`；抓取 chatgpt.com 被 Cf-Worker 拦的结论来自生产 `/oauth/token` 的 `invalid_client` 与本机 workerd 复现 |
| 训练 record→append→amend→finalize→read/reopen | 已验证，SQLite fixture；实现后 workerd D1 全链 | `research/spike/core-check.py`；`tests/workouts.test.ts`（含 guard CAS 抢先提交、并发创建、提交后断流、状态未知） |
| D1 raw 往返、batch 失败回滚 | 已验证，workerd 模拟 D1 | 实现后的发布原子性/fencing 见 `tests/measurements.test.ts`；**云端 D1** 事务仍未验证 |
| G1 真实 CN | **未验证/阻断** | 用户未配置 Secrets；列表字段/数据量/join/分页/边界/token/增量/全量/账号条款 |
| G2 生产资源与恢复 | **未验证/阻断** | 云端峰值 CPU/内存、大小、D1事务、加密备份恢复、日志泄漏扫描 |
| G3 真实 OAuth | **未验证/阻断** | Access 本人、ChatGPT 重新连接、精确回调、刷新降权、撤销、过期与错误 issuer、外部限流 |
| G4 “减肥计划”双聊天 | **未验证/阻断** | 项目链接待提供；工具可见性、选择来源、同意、训练写入及新聊天查询 |
| G5 事实选择与重试 | **未验证/阻断** | ChatGPT 对完成/计划/引用/否定的实际选择，超时丢收据和同键重放 |

OpenAI 当前入口为 Settings → Security and login → Developer mode，再到 Plugins 添加 MCP；是否开放由账户及 workspace policy 决定。文档要求新聊天从工具菜单加入连接；项目共享来源并不是每个聊天自动调用工具的保证。[连接测试](https://developers.openai.com/plugins/deploy/connect-chatgpt)、[Projects](https://learn.chatgpt.com/docs/projects)

## 第 11.1 节逐项对应

1/11/13：本文件 OAuth 与接入、MCP_CONTRACT；2：具体端点与 Access；3/4/5：组件、spike 和回退；6/7：上游审计与 DATA_CONTRACT；8：字段清单仅源码/合成，真实明确未验证；9/10：同步策略及 MCP 限制；12：非官方风险/CSV；14–17：MCP_CONTRACT 的幂等、状态机与单位；18：DATA_CONTRACT 的可复现统计口径。

架构关键假设已由显式调用的 GPT-6 Astra `ultra` 子代理只读复核；主代理完成上游检查、spike 和文档整合。未调用 Opus 5。最高档调用不代替任何实测证据。

## 实现阶段变更（2026-09-14，Opus 5）

以下变更都没有改变数据语义；没有遇到“契约与真实上游行为冲突”（真实上游尚未接入）。

1. **MCP 协议层不再使用 `@modelcontextprotocol/sdk` 的 Server/transport。** 证据：`wrangler deploy --dry-run` 产物中 `new Function(` 出现 1 次，来源 `node_modules/ajv/dist/compile/index.js`，由 SDK 1.30.0 `server/index.js` 静态 `import { AjvJsonSchemaValidator }` 引入（即使传入 cfworker 校验器也会打包）。这违反 IMPLEMENTATION_PLAN 阶段 0 的“无 eval/unsafe-eval 依赖”。V1 只需要无状态 JSON 响应的 `initialize/ping/tools/list/tools/call` 与通知，改为 `src/mcp.ts` 自行处理，逐项对齐 SDK 的 406/415/协议版本头 400/批量行为。结果：bundle 993 KiB → 388 KiB，`new Function`/`eval` 为 0，运行时依赖去掉 SDK 与 zod。互通证据：`research/spike/production-inspector-check.mjs` 用 wrangler 生产 bundle + workerd + 官方 MCP Inspector CLI 2.6.0（Node 22.23.2）完成 tools/list（19）、结构化输出被客户端接受、scope 拒绝、写入后读回（`research/production-inspector-results.json`）。
2. **授权页绑定模式。** `OWNER_OIDC_SUB` 为空时，Access 登录后只向登录者显示其自己的 `sub`，不创建 consent、不签发，用于首次部署取得本人 `(issuer, sub)`。
3. **每次同步尝试使用独立 batch_id。** cron 回收被截断的尝试时新建 batch 重试；只有仍持有 lease 的尝试能发布或写入错误状态。起因是独立审查发现同 batch_id 重排时旧尝试晚到的失败处理会把已发布批次标成失败。
4. **首次全量冷却 10 分钟。** 没有检查点时（首批失败或 partial）incremental 请求实际执行全量，冷却按实际模式计算。
5. **身份白名单之外的补充**：consent 页以回调 origin 为主要核对信息，客户端自报名称只作参考（静态记录与动态注册的名称都能被任意填写）。

独立审查：Claude 子代理（模型 Opus；GPT-5.6 Sol 所需的 codex 连接当次不可用）对提交 6840429 做只读审查，报告 2 HIGH / 4 MEDIUM / 6 LOW 与 3 处偏弱测试，全部修复并补回归测试（每条确认撤掉修复会失败）。第二轮对 50a2dd9 复核：确认前轮修复有效，另报无法解析字符串中的不透明值未 fail-closed、JSON-RPC 批量放大、历史页未计会话对象字节、备份未签名、中断后明文残留，均已修复（批量限 4 条且合计响应受限、HTTP 层限流、备份 Ed25519 签名、启动清扫临时目录）。第三、四轮只复核前一轮修复：把“无法解析的 JSON 样字符串”判断改为线性、容忍截断、区分对象/数组并解码转义的词法分析；批量里禁止写工具、超限结果逐项替换；备份清扫不跟随符号链接、只处理本用户的陈旧目录。第四轮的问题修复后未再送审，该词法判断仍是兜底规则而不是通用秘密识别器，真实 CN 字段目录（G1）核实后应收紧已知字段表。剩余推测项：被接管的旧尝试若先插入同一条新 raw_records 身份行，重试会因唯一约束失败并在下一次 cron 重排，只造成延迟。这不是 Astra 复核，也不替代 G1–G5。

## 部署阶段变更（2026-09-14 至 15，Opus 5）

1. **定时调度改由 Durable Object alarm 驱动。** 证据：cron `*/10` 经 `/schedules` 与控制台确认已注册、`handlers` 含 `scheduled`，但 14:50–15:20 各窗口都没有投递（D1 中已过期的 `auth_pending` 始终未被清理、无 `scheduled` 调用），清空后重注册仍无效；Cloudflare 社区有同类未解决报告。新增 `SyncScheduler`（SQLite 存储、单实例），alarm 每 10 分钟调用与 cron 相同的 `runScheduledTasks`，执行失败也续约。首个 alarm 由 fetch 按 isolate 补挂、10 分钟后才执行，请求本身不触发同步。cron 保留；两条路径都经过同一个 D1 lease，恢复后同时运行不会重复发布。上线后 alarm 连续 55 次按时执行。这是调度方式的变化，同步语义、lease/fencing 与补偿逻辑未变；文首“不引入 Durable Object 仅为协议包装”仍成立。
2. **未知上游数据集在 manifest 中记录结构。** 首次真实全量因每个窗口都有未登记的 `report_list` 而 partial，但原实现只记名字，无法按 DATA_CONTRACT 第 3 条分类。现记录形态、条数、键名和类型（可疑键名脱敏，不记值）。记录后确认 `report_list` 在全部 18 个窗口都是空数组，因此空的未知数据集不再标 partial。
3. **只存本人数据（用户决定）。** 同一 FitDays 账户下有 6 个成员，用户要求只保留自己并删除其他人。新增 `PROFILE_ALLOWLIST`，在消毒前丢弃其他成员与无 suid 的记录及昵称。已入库的 108 条其他成员记录（含 6 条 `p_unknown`，归属无法证明）与 5 个昵称，由 `scripts/purge-non-owner-profiles.sql` 临时移除禁止删除触发器后物理删除，再恢复触发器并验证拒绝删除。这是“事实表不物理删除”的一次性例外；D1 Time Travel 保留期内仍有副本。
4. **关闭周期同步（用户决定，计划迁移到 FitDays+）。** 用户反馈每次同步都把手机 App 顶下线。实验证实 FitDays 与 FitDays+ 都是同一账号只保留最后一次登录的 token，更换 client_id 或 os_type 都无效（`research/FITDAYSPLUS.md`）。新增 `PERIODIC_SYNC`，线上为 `off`：调度仍回收中断任务、执行 `refresh_data` 排队的任务，但不再每 6 小时自主登录。代价是读工具的 `stale` 基本常为 true，项目指令要求只在用户明确要求时刷新。用户随后决定迁移到 FitDays+；已静态分析 FitDays+ 1.14.1 还原登录与读取请求并用测试账号验证，适配器待迁移后按真实数据结构实现，迁移前 D1 书签记录在运维手册。
5. **体测改为 Health Connect 推送（用户决定，2026-09-15）。** 顶号无法绕过，FitDays+ 云端又只存 weight/bmi/pbf。静态分析 FitDays+ 1.14.1 并在用户手机上实测（G-HC1–G-HC4，`research/HEALTHCONNECT.md`）：Google 渠道包在保存主用户称重时写入 HC 6–7 个类型，不回填、不同步 App 内删除。新增只写端点 `POST /ingest/health-connect`（设备令牌、严格 schema、已存值不可变、HC 删除写 tombstone），复用暂存/发布/lease；手机端为自写最小 App（`android/`，打开即同步，无后台任务）。`refresh_data` 下线，stale 阈值 36 小时；FitDays 拉取代码保留但无入口。`wip/fitdaysplus-adapter` 不合并。未改变 D1 表结构。
6. **体脂秤网关与手机上物理删除称重（用户决定，2026-09-22）。** 用户要求上秤不用手机、在手机上管理并物理删除称重。沃莱 P3 的 BLE 协议与 WLA37 算法此前已逆出并对账（`research/P3.md`），常驻主机上的网关（`gateway/`，Python + bleak，systemd）只读连秤、算体成分，推送到新入口 `POST /ingest/scale`（独立令牌；体重与阻抗由服务端从 A7 帧自己解；身份按帧内容哈希）。A7 没有用户标识，用户同意把「只存本人」对这个来源放宽为体重窗口筛查 + 手机删除（DATA_CONTRACT 第 10 节）。`SCALE_ACCEPT_AFTER` 同时是 HC 来源的终点，两个来源不重叠。物理删除走 `POST /app/measurements/delete`（手机令牌再次扩权），迁移 0003 把两个禁止删除触发器改为只放行授权表里的记录，并新增墓碑挡住重推；只开放 `hc:`/`ble:` 来源（DATA_CONTRACT 第 11 节）。Astra（gpt-6-astra）实现前复核了设计，采纳：删除只开放新来源、帧内容做身份、按时间切换来源、暂存每批验 lease、调度不重排网关批次、帧解码校验声明长度、同步更新恢复校验与旧 purge 脚本；未采纳：删除时使旧 cursor 失效（改为在契约里写明被删记录会缺失）。MCP 工具定义未变，不需要在 ChatGPT 里重建连接。
