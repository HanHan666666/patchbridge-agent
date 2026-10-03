# Demo 使用与验收

## Demo 使用与验收入口

Demo 是一个模拟企业设备系统，正常配置使用真实模型和真实 MCP endpoint。协议故障验收另有显式启动的本机测试夹具；它不参与 Demo 默认装配，也不提供运行时降级。

### 启动

~~~bash
export PATCHBRIDGE_AGENT_MODEL_API_KEY='<你的 DeepSeek API Key>'
export PATCHBRIDGE_AGENT_MODEL_CONTEXT_WINDOW_TOKENS='1048576'
export PATCHBRIDGE_AGENT_MCP_ENCRYPTION_KEY='<独立生成的 32 字节 Base64 密钥>'
export PATCHBRIDGE_AGENT_MCP_TOOL_VERSION_KEY='<另一份独立生成的 32 字节 Base64 密钥>'

cd java
mvn install -DskipTests
mvn -pl patchbridge-agent-demo spring-boot:run
~~~

不要使用占位符本身启动。Demo 的两个部署目标分别调用 DeepSeek Flash 的 OpenAI Chat 与 Anthropic Messages 接口，API Key、真实上下文窗口和两份独立 MCP 密钥是启动前置。当前 DeepSeek 文档给出 Flash 1M 上下文；模型更新时请重新核对[官方模型表](https://api-docs.deepseek.com/quick_start/pricing/)。

Demo 默认使用 `jdbc:h2:file:./data/demo-db`。已经成功保存的完整 Conversation 在进程重启后
继续存在；浏览器中仍在运行、失败或尚未保存的 Execution 不是服务端会话数据，刷新页面或
重启后不会恢复。

### 入口

| 入口 | 地址 | 可观察内容 |
| --- | --- | --- |
| Demo 首页 | <code>http://localhost:8080/</code> | 设备业务页、聊天、主题、Runtime 指标与 30 次模型调用预算 |
| Tools 调试 | 首页页签 | 当前 Registry/Execution 快照 |
| 调用轨迹 | 首页页签 | Browser Call Trace |
| Admin | <code>http://localhost:8080/ai-admin/</code> | Audit/Trace 和 Global MCP |
| Java 单次模型调用 | <code>POST /demo-api/model-invocations/text</code>、<code>/image</code> | 同 JVM Gateway 的文本同步与图片异步示例 |
| 登录 | <code>http://localhost:8080/login</code> | Demo Spring Security 表单 |

Demo 源码定义 admin、operator、user、auditor 四个内存用户及不同角色/权限。它们的固定测试凭据不是 Starter 默认账号，也不是生产建议；本文不复制密码。账号能力应从 Demo 的 <code>SecurityConfig</code> 和两个 Demo Policy 读取。

### 功能验收路径

1. 以不同 Demo 用户登录，比较 Tool discovery 和 restart 权限。
2. 在聊天中触发只读查询，观察结构化流和会话保存；空闲时使用 Widget 的模型选择器在两个 DeepSeek Flash 协议目标间显式切换，再发送下一轮消息。带思考的工具历史若依赖原协议私有状态，应在保存前明确拒绝切换；先在原目标下压缩，再按实际保留尾部重新尝试。
3. 触发破坏性 Tool，验证 HITL 批准/拒绝；再确认服务端仍执行 canInvoke。
4. 刷新页面，确认只恢复最后完整 Conversation，而不恢复未完成的 Execution。
5. 在 Tools 调试页签比较空闲 Registry 和运行中冻结快照。
6. 在支持 <code>document.modelContext</code> 的浏览器验证 WebMCP；不支持时应显示不可用。
7. 在调用轨迹页签查看 message-stop 后的模型完成、Tool、确认、耗时和 token。
8. 进入 Admin 检查 Audit/Trace；在 JDBC 模式创建占位测试 Server，验证 test/refresh/enable/revision。
9. 用 Demo 业务端点发起一次真实文本和图片模型调用，确认结果没有进入 Conversation 或 Audit。
10. 让真实 Browser Agent 产生一次 <code>max-tokens</code>，确认 Widget 显示可定制的截断提示，已封闭消息和 ModelState 仍保存；其他底层守卫通过 Runtime/Provider 契约测试验收，不另建 Demo 页。
11. 完成一次正常模型响应后展开 Widget 顶栏上下文面板，确认显示 Provider token、窗口、80% 阈值与近期预算；点击“立即压缩”，确认消息数量不变、检查点出现且来源临时变成压缩后估算。
12. 继续发送一条消息，确认上下文来源恢复为 Provider 计量；自动 80% 路径、Tool 原子切分和失败不变通过 ContextManager / Provider 契约测试验收。

### Demo 安全边界

Demo 对 <code>/ai/**</code> 和 logout 关闭 CSRF，是同源 SameSite Cookie 演示决策，不是 Starter 要求。生产 Cookie Session 必须按宿主威胁模型配置 CSRF token、Origin/Referer、SameSite 和 CORS；Bearer 模式应复用宿主既有安全链。

---

## Demo 验收清单

- 首页“聊天”可以让真实模型调用后端 `@AiTool`；当前模型选择器显示服务端脱敏目录，空闲时可切换，切换后刷新仍使用保存的目标。
- 首页 `frontend.device_search` 可以调用 `/demo-api/devices`，Network 中没有 `/ai/tools/call`。
- 支持 WebMCP 的浏览器中，`page.open_tools_tab` 出现在 Tools 列表且调用前要求确认；不支持时显示真实状态。
- `/ai-admin/` 可以创建真实 Global MCP Server，并测试、刷新、启停、修改、删除。
- “Tools 调试”展示上述所有已启用来源，列表随同一 Registry revision 更新。
- “调用轨迹”按执行展示用户输入、模型调用、Tool 调用、确认、耗时与 token；每条已完成模型调用右侧显示首 token 延迟和首 token 后平均输出 tok/s；刷新后从本浏览器 localStorage 恢复，ℹ️ 弹窗解释不写后端的原因。
- 首页顶栏可实时切换 8 种主题（深蓝企业为默认，另有青绿科技、暗色、高对比度、赛博朋克、Win98 复古、奇幻 RPG、NES 像素），页面外壳与 Widget / Inspector / Call Trace 同步换肤；组件侧全部由宿主 CSS Variables 与 `::part` 完成，没有修改 Widget 内部 class，选择记忆在 localStorage。对话流中的工具调用 / 执行结果块也通过 `::part(tool-call-block)` / `::part(tool-result-block)` 参与换肤（如 Win98 的凹陷面板、赛博朋克的双色虚线发光框）。赛博朋克 / NES / RPG 三个主题的页面特效与素材来自本地 vendor 的第三方库（cybercore-css / NES.css，MIT；RPGUI，zlib；Press Start 2P 字体，OFL），各自的样式表仅在对应主题激活时启用。
- 左侧 Runtime 状态显示 Hook 最后事件及 Model / Tool Interceptor 的真实触发次数；Demo 显式把
  单次 Execution 的 `maxModelCalls` 配为 30，框架公共默认值仍为 16。
- `local.device_restart` 演示 HITL；流式时“停止”演示取消；刷新后继续对话演示
  完整消息与 `ModelContext` 同 revision 恢复。
- Widget 顶栏展示当前 token / 窗口占比、80% 自动阈值、近期预算和最近检查点；“立即压缩”
  成功后聊天消息数量不变，下一次正常响应把估算计量替换为 Provider 计量。
- 真实模型返回 `max-tokens` 时，Widget 保留并保存已封闭内容，同时显示“内容可能不完整”提示；
  其他底层执行守卫以 Runtime/Provider 契约测试为验收入口，不增加与业务无关的 Demo 页。


## 多目标 Browser 验收复现

使用独立 Demo 数据库和测试账号，密钥只从环境变量注入。为在短会话中验证压缩，可在启动命令中临时增加以下参数；真实窗口、自动阈值和输出预留保持原配置：

~~~bash
java -jar patchbridge-agent-demo/target/patchbridge-agent-demo-0.1.0-SNAPSHOT.jar \
  --server.port=18080 \
  --server.address=127.0.0.1 \
  --patchbridge-agent.models.targets.deepseek-anthropic.keep-recent-tokens=256 \
  --patchbridge-agent.models.targets.deepseek-openai.keep-recent-tokens=256
~~~

这些参数只用于短会话验收，不修改部署默认近期预算。打开 <code>http://localhost:18080/</code> 并登录后：

1. 新建会话；在草稿中选择 OpenAI Chat，再选回 Anthropic Messages，确认没有保存错误。
2. 发送“请分别使用 frontend.device_search 和 local.device_list 查询注塑车间的设备和告警，可以一次发起两个工具调用，拿到结果后总结”。确认两个工具结果与最终回答出现；Network 中前端工具请求 `/demo-api/devices`，后端工具请求 `/ai/tools/call`，随后第二次模型请求结束。
3. 尝试直接切换 OpenAI Chat。含思考的工具历史缺少新协议私有状态时，应收到 `409 MODEL_TARGET_INCOMPATIBLE`；刷新后核对原目标、完整消息、私有状态和 revision 未变。
4. 保持原目标，展开上下文面板并点击“立即压缩”。确认 `/ai/model/compact` 与保存返回 200；完整消息不变，checkpoint 与保留边界已保存，usage 为 `estimated` 且 `toolDefinitionTokens` 为 0。
5. 保留尾部不再包含依赖旧状态的工具调用后切换 OpenAI Chat，确认切换成功、完整历史与 checkpoint 保留、旧私有状态清除。
6. 发送“请调用 local.device_get 查询序列号 100000000001 的设备详情”。确认调用以框架原名显示、执行结果回填、最终模型回答完成，usage 恢复 `provider`。OpenAI 出站别名不会进入公开消息。
7. 刷新页面，再重启 JVM 并重新登录，确认持久化会话、目标、checkpoint 和私有状态共同恢复；继续一轮查询验证真实续接。
8. 对隔离 Demo 发起 `local.device_restart`：第一次点击“拒绝”，确认没有后端执行请求，结果为 `error + not-executed`；第二次点击“允许执行”，确认只有一次后端请求，结果为 `success + completed`，再查询核对告警已清除。自然语言是否触发工具取决于模型；必要时明确说明框架在工具调用后自动弹出确认按钮，不能把模型的文字确认当作 HITL 验收。
9. 请求一段长文，生成中点击“停止”；确认模型连接中断、整轮轨迹为“已取消”，随后新的工具查询正常完成。
10. 在 OpenAI Chat 下再次压缩，切回 Anthropic Messages，继续一次工具查询，再刷新核对完整 Context。

比较 JSON 时按字段语义比较，不以对象属性顺序判断变化。检查响应正文时只记录状态码、稳定错误码、目标、revision、消息数量和状态是否存在；不要把 Cookie、API Key 或完整协议私有状态复制进验收材料。


### 2026-10-03 实际验证记录

基线为 `f117e7e`，结果包含与本记录一起提交的修复；使用 Corretto 8、默认 Demo 配置、环境变量密钥、独立持久化 H2 和两目标 `keep-recent-tokens=256` 临时参数。由浏览器实际点击、填写与发送完成，Network 核对 HTTP/SSE 路径；没有用接口脚本代替页面全链路。

| 验证项 | 实际结果 |
| --- | --- |
| 登录、脱敏目标目录、草稿切换 | 页面显示两个协议目标；空草稿来回切换成功 |
| Anthropic 双工具循环 | 同一轮 `frontend.device_search + local.device_list`，两次模型调用、两个工具结果和最终回答完成；前端请求业务端点，后端请求 Tool Gateway |
| Anthropic JVM 重启后续接 | 已保存工具历史与签名状态从独立磁盘库恢复；重新登录后下一轮真实响应成功 |
| 不兼容历史的直接切换 | `409 MODEL_TARGET_INCOMPATIBLE`；原 revision 为 0，原目标、完整消息和 ModelContext 按字段语义精确不变 |
| Anthropic 压缩后切换 | 摘要与保存返回 200；完整历史不变，estimated 工具基线为 0；切换成功且 checkpoint 保留、旧私有状态清除 |
| OpenAI 真实工具循环 | `local.device_get` 经过模型、Tool Gateway 和第二次模型响应；公开名称保持原名，持久化状态为 `openai-chat-reasoning/v1`，usage 恢复 provider |
| OpenAI HITL 拒绝 | 拒绝后后端执行请求为 0；保存 `status: error, execution: not-executed`，模型正常说明未执行 |
| OpenAI HITL 批准 | 批准后后端执行请求为 1；保存 `status: success, execution: completed`；后续查询确认告警已清除 |
| OpenAI 生成中取消与继续 | 浏览器模型连接 `net::ERR_ABORTED`，轨迹整轮显示已取消；随后真实工具查询及最终回答完成 |
| OpenAI 摘要与反向切换 | 第二次 checkpoint 成功保存；切回 Anthropic 返回 200，24 条原展示消息和 checkpoint 保留，旧状态清除；新的 Anthropic 工具循环完成 |
| 最终刷新恢复 | revision 10、28 条完整消息，目标、checkpoint、usage 和私有状态按字段语义精确一致 |
| 本地回归 | Corretto 8 `mvn -f java/pom.xml clean verify` 281 tests、Web 五包 `npm test` 262 tests 通过 |

本轮页面链路发现并修复四项阻断：Anthropic 把同批工具结果拆成多条 wire user 消息；handoff 保存不合法的非零 estimated 工具基线；缺少目标协议私有思考状态的工具历史未在切换保存前拒绝；OpenAI 出站直接使用带点的工具全名而被供应商拒绝。另修正 Git 忽略规则，确保 Router 回归源码可以提交。

当时的剩余观察：Call Trace 的整轮终态正确，但取消／失败模型子行仍可能显示“流式生成中／进行中”，登记为 BV-01；后续修复和补验收见下一节。本文记录的路径不代表远程 MCP、全部用户权限或真实宿主项目已验收；当前状态见[路线图](../roadmap.md#r18--部署模型目录按会话路由与显式切换实施中)。

### BV-01 与协议矩阵补验收

仍以 `f117e7e` 加本次修改为基线；真实模型、独立磁盘库、Corretto 8 和短尾部参数沿用上一节。图片使用仓库的[双色测试图](../../test-fixtures/model-image-two-panels.png)，文件名不包含颜色。分别上传到两个协议目标，只询问左右颜色，避免用文本提示代替识图。

| 验证方式 | 验证项 | 结果 |
| --- | --- | --- |
| 真实 DeepSeek + Browser | 两协议图片理解 | 两个目标均回答左红、右蓝；消息显示附件，刷新后图片与完整 Context 精确恢复 |
| 真实 DeepSeek + Browser | 图片历史切换 | Anthropic 图片会话切到 OpenAI 返回 200；完整消息保留，旧私有状态清除，随后 OpenAI 图片回答正常 |
| 真实 DeepSeek + Browser | OpenAI JVM 重启续接 | 重启前后 10 条消息、两张图片和 `openai-chat-reasoning/v1` 状态按字段语义精确一致；下一轮 `local.device_list` 与最终回答完成 |
| 真实 DeepSeek + Browser | 复杂工具历史切换 | 含思考和工具的 OpenAI 历史直接切换返回 409；在原目标压缩后切换返回 200，14 条完整展示消息不变 |
| 真实 DeepSeek + Browser | 二次压缩与长历史 | 增加 120 条、6,599 字符的验收记录；两次压缩保留完整消息，checkpoint 计数为 2；压缩后准确回答标识 `PB-LONG-20261003` 和抽检总数 120 |
| 真实 DeepSeek + Browser | Anthropic 取消与继续 | 生成中停止，整轮和未封闭模型子行均显示已取消；随后 `local.device_list` 和 `local.device_get` 正常完成 |
| 真实 DeepSeek + Browser | 长历史重启恢复 | 31 条消息、两张图片、两次压缩检查点与 Anthropic 私有状态在 JVM 重启后按字段语义精确一致；重启后继续工具循环 |

这组长历史用于检查图片、工具、取消、检查点和状态的组合恢复，不是百万 token 窗口或生产规模的压力测试。模型可能再次调用只读工具；验收核对实际每个 callId 的调用事实，不把自然语言要求当作模型一定只调用一次的保证。

#### 受控上游复现

真实模型不能稳定生成指定的工具交错、畸形批次或断流。以下用独立测试上游固定这些输入，再由真实 Demo 页面经过 Widget → Browser Runtime → Starter → 两个实际协议 Adapter 执行；不以直接调用接口代替页面，也不把夹具结果写成真实供应商故障验证。

在仓库根目录启动，仅监听本机：

~~~bash
node web/tools/protocol-fixture-server.mjs 18081
~~~

另一个终端在 `java/` 下启动独立 Demo。先按本文启动前置生成两份独立 MCP 密钥；模型凭据只使用下面的夹具值，数据库目录必须新建：

~~~bash
export PATCHBRIDGE_AGENT_MODEL_API_KEY='fixture-only'
export PATCHBRIDGE_AGENT_MODEL_CONTEXT_WINDOW_TOKENS='1048576'
matrix_data_dir="$(mktemp -d)"
export SPRING_DATASOURCE_URL="jdbc:h2:file:${matrix_data_dir}/db;AUTO_SERVER=TRUE"
java -jar patchbridge-agent-demo/target/patchbridge-agent-demo-0.1.0-SNAPSHOT.jar \
  --server.port=18080 --server.address=127.0.0.1 \
  --patchbridge-agent.models.targets.deepseek-anthropic.base-url=http://127.0.0.1:18081/anthropic \
  --patchbridge-agent.models.targets.deepseek-anthropic.api-key=fixture-only \
  --patchbridge-agent.models.targets.deepseek-openai.base-url=http://127.0.0.1:18081/openai \
  --patchbridge-agent.models.targets.deepseek-openai.api-key=fixture-only
~~~

测试进程保留原 targetId 和页面标签，因此此时“DeepSeek Flash”只是目录标签，响应来自本机夹具。停止该进程后才能恢复正常真实配置，不能把测试 endpoint 带进日常部署。夹具不记录请求正文或认证头，不访问外网。

在夹具终端输入 `mode <场景>`；每个场景分别选两种协议，新建会话并发送“验证两个设备查询工具”。在聊天、调用轨迹与 Network 核对结果：

| 场景 | 夹具输入 | 必须核对的行为 |
| --- | --- | --- |
| `interleave` | 两个工具参数增量交错，Anthropic 内容块逆序结束 | `local.device_get` 的 sn 为 `100000000001`，`local.device_list` 的 keyword 为 `注塑`；两个 callId 各调用一次，两个结果后正常最终回答 |
| `http-error` | HTTP 503 | 明确失败，无工具执行；整轮和未完成模型子行都显示失败 |
| `stream-error` | 思考增量后 SSE error | 不提交半条 Assistant 或新私有状态，无工具执行，明确失败 |
| `truncated` | 思考增量后 EOF，无完整终态 | EOF 不算成功，不保存部分思考，无工具执行，明确失败 |
| `invalid-batch` | 第一个工具参数合法，第二个 JSON 不完整 | 完整批次预检失败，两个工具都不能开始，不能执行合法的前半批 |
| `slow` | 保持模型连接 30 秒 | 生成中点击停止，夹具 `aborted` 增加；整轮与模型子行显示已取消，切回 `interleave` 后新一轮正常 |

输入 `status` 可读取场景、请求数和未完成连接取消数；输入 `stop` 关闭夹具。正常模型完成后浏览器也会主动释放 SSE reader，不能只凭浏览器 `net::ERR_ABORTED` 判断用户取消；`slow` 的未完成上游连接计数提供单独证据。

最终代码实际执行 14 个受控页面用例：六种场景各验证两协议，再分别验证同一会话取消后继续。结果如下：

| 场景 | Anthropic Messages | OpenAI Chat |
| --- | --- | --- |
| 交错工具与最终回答 | 两个 Tool 各 1 次、参数正确、两次模型调用、5 条稳定消息 | 两个 Tool 各 1 次、参数正确、两次模型调用、5 条稳定消息 |
| HTTP 503 | `MODEL_FAILED`，工具请求 0，保存请求 0 | `MODEL_FAILED`，工具请求 0，保存请求 0 |
| SSE error | `MODEL_FAILED`，无稳定半条思考，工具请求 0、保存请求 0 | `MODEL_FAILED`，无稳定半条思考，工具请求 0、保存请求 0 |
| 提前 EOF | `MODEL_FAILED`，明确缺少 message_stop，工具请求 0、保存请求 0 | `MODEL_FAILED`，明确缺少 finish_reason，工具请求 0、保存请求 0 |
| 第二个工具参数非法 | 第一个合法工具已封闭后仍整体拒绝，工具请求 0 | `MODEL_PROTOCOL_ERROR`，工具请求 0 |
| 静默取消和同一会话继续 | 上游取消计数 0 → 1；取消模型子行显示已取消；下一轮两工具与最终回答完成 | 上游取消计数 1 → 2；取消模型子行显示已取消；下一轮两工具与最终回答完成 |

验收最初发现页面取消后静默上游仍完成 30 秒响应，取消计数始终为 0。修复 MVC 生命周期后，初始及每五秒的注释心跳触发断开检测，上游取消计数如上；不承诺网络层瞬时取消。心跳任务在完成、失败与取消时移除，容器关闭时释放共享调度器。另修正写入失败路径，取消句柄在会话锁外执行，避免与上游转发锁形成回环。原因与 Servlet 限制见 [Spring MVC 断开说明](https://docs.spring.io/spring-framework/docs/5.3.32/reference/html/web.html#mvc-ann-async-disconnects)。

底层契约补充覆盖 URL/Base64 图片的准确 wire 映射、OpenAI 工具身份／参数分片、Anthropic 交错块与私有签名的原始编号顺序；能力和预算拒绝由 `ModelHandoffServiceTest` 检查：保留图片／工具拒绝能力不符目标，已压缩前缀不阻止纯文本切换，更小窗口拒绝时源目标、历史和私有状态均不变。

本次关键回归：Corretto 8 `mvn -f java/pom.xml clean verify` 共 293 tests，Web 五包 `npm test` 共 264 tests 通过；五包构建与四份 Starter Bundle 一致。`ModelStreamDisconnectTest` 在随机本机端口运行真实 Servlet，关闭静默流 TCP 连接后验证唯一上游取消和唯一 `ABORTED` 审计，不能用 MockMvc 的表面终态替代该断开证明。
