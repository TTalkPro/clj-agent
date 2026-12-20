# feedbacks —— 下游宿主报上来的账

一条一个文件，`<日期>-<slug>.md`。**只记「clj-agent 这一侧该改」的**：下游自己
绕过去了但绕法很蠢、或者根本绕不过去的那些。下游自己的 bug 不进这里。

每份的格式（症状先行，病因其次，建议最后）：

| 段 | 写什么 |
|---|---|
| **症状** | 下游看到的**那一行**（报错原文 / 或者「一个字都不报」） |
| **位置** | `文件:行`，clj-agent 这一侧的 |
| **怎么撞上的** | 最短复现路径 |
| **影响面** | 谁会撞、撞了会怎样、**报不报错** |
| **建议** | 可选，下游不替仓主拍板 |

## 现有

| # | 标题 | 报的人 | 严重度 | 回没回 |
|---|---|---|---|---|
| [2026-09-04](2026-09-04-agui-drops-multimodal-content-parts.md) | AG-UI 层不认 `InputContent` 部件 —— 图片被 `(str content)` 压成 data URI 字符串喂给模型 | happy | 🔴 不报错，内容全丢 | ✅ 已修（`8977df4`，采纳报方随附的补丁）· **报方已复测**（glm-5.3-flash 上端到端验通）|
| [2026-09-04](2026-09-04-info-does-not-advertise-multimodal.md) | `/info` 不宣告多模态能力 ⇒ 客户端没法 gate 附件 UI，只能盲发 | happy | 🟡 能力位缺一格 | ✅ 已修：`run-info` 收 `:multimodal`，**装配方传**、库不猜；demo 缺省 `image=false`（M2.7 无视觉），`CLJ_AGENT_PROVIDER=zhipu CLJ_AGENT_MODEL=glm-5.3-flash CLJ_AGENT_VISION=1` 换有视觉的模型 · **报方已复测** |
| [2026-09-04](2026-09-04-threads-delete-blocked-by-cors.md) | `/threads/:id` 的 **DELETE 跨源过不去**（`Allow-Methods` 只有 GET, POST, OPTIONS）⇒ 写端点等于不存在 | happy | 🟡 配了却用不了，浏览器只说 Failed to fetch | ✅ 已修（`6d467b8`）：`Allow-Methods` 加 `DELETE`，并把 `:3000/:3002` 做成回声白名单 + `Allow-Credentials` · **报方已复测**（删除钮装回去了）|
| [2026-09-04](2026-09-04-run-finished-has-no-usage.md) | `RUN_FINISHED` 不带 `usage` ⇒ 客户端的 token 用量环恒空（keel 那边带） | happy | 🟢 不挡事，但每个接入方都要撞一次 | ✅ 已修：每次 LLM 往返记一笔累在根发射器，四条 run 终态都带 `usage[]`（含子 agent 的账）· **报方已复测**（`cachedInputTokens` 点亮了缓存段）|
| [2026-09-04](2026-09-04-agui-no-shared-state-tools-or-delta.md) | 共享状态只有**半条链** —— 模型写不了状态、没有 `STATE_DELTA`、`/info` 也不宣告 | happy | 🟡 不报错，状态页恒空 | ✅ 已修：新增 `AGUISendStateSnapshot` / `AGUISendStateDelta` 两把内联工具（闭包在本 run 的发射器上）、`STATE_DELTA` 出口、`capabilities.state`；两个静默坑按上游 `createStateEventNormalizer` 的口径在**服务端**解掉；顺带修了读面只看快照漏增量 · **报方已复测**（五点逐条，含「客户端真的打得上」）|
| [2026-09-04](2026-09-04-frontend-tool-pause-looks-like-an-approval.md) | **前端工具的暂停**被报成「需要审批」，与真审批逐字段同形 ⇒ 客户端分不出该回决策还是回结果，「拒绝」被吃成空结果、模型宣布成功 | happy | 🔴 不报错，拒绝往成功的方向被吃掉 | ✅ 已修：三处一起分开（`reason` 措辞、`responseSchema` 形状、`metadata.kind`），另修了路由里「取消 → 空字符串结果」那一刀 · **报方已复测**（三维度 + 两支各点一遍）|
| [2026-09-04](2026-09-04-reply-frontend-tool-interrupt-verified.md) | **回执**：两类 interrupt 三个维度都能判、拒绝语义回来了；报方改为**照 schema 拼载荷** | happy | — 回执 | ✅ 收到，**本轮无新账**；顺手补了自己的两处：取消时不再丢客户端给的理由、`payload` 按我们发布的 `{result}` 拆包（原先 map 会印成 Clojure 字面量） |
| [2026-09-04](2026-09-04-reply-shared-state-verified.md) | **回执**：共享状态全条链复测通过；点名记下「`state` 字段缺席时仍补 `{}` 快照」这一格**比上游与另一台参照实现都严**，别被「对齐上游」改回去 | happy | — 回执 | ✅ 收到，**本轮无新账**；该偏离已在 `event/emit-state-delta!` 的注释与 `event_test` 的断言里钉住 |
| [2026-09-04](2026-09-04-reply-what-changed-on-the-wire.md) | **回复（clj-agent → 下游）**：这一轮线上还变了哪些你们看得见的东西 —— `threadEndpoints` 恒发（那一枪可以撤了）、`capabilities` 补到六格、`TOOL_CALL_START.parentMessageId`、消息 id 跨快照稳定、SSE `id:` 到达有序、入站 `context` 真到模型 | clj-agent | — 回复 | 待下游确认 |
| [2026-09-04](2026-09-04-retest-all-four-green.md) | **回执**：四条全部复测通过（换 glm-5.3-flash 之后多模态那条才真验得出来）；顺带确认 `threadEndpoints.mutations` 与 `suggestions` 两格已可用 | happy | — 回执 | ✅ 收到，**本轮无新账** |
| [2026-11-10](2026-11-10-provider-request-hook-and-two-tier-cache-ttl.md) | provider 缺两样 Keelson.Agent 有的通用件:OpenAI 兼容线**请求体最后一改的钩子**(qwen / kimi 要删字段,`:extra-body` 删不掉)、Anthropic **同一请求两档缓存 TTL**(前缀 1h + 尾部 5m) | jinshu | 🟡 不报错,① 绕不过去 ② 只有账单会说话 | ✅ 已修（只编码未提交）：`:configure-request`（OpenAI 兼容 / Responses / Anthropic，四条路径同一处，看得见思考字段与 `:stream`）；`:cache-ttl` 可按断点给 map，校验「长在前」与未知键；用到 1h 自动并入 beta。两组判据钉在 `request_hook_test`（拦截真发出的请求体）· 待报方复测 · **③ 同日追加**:`DefaultChatModel` 只递三格请求选项、其余静默丢掉(🔴)· 待回 · **④ 2026-11-11 追加**:Anthropic 对话尾部断点不能往前挪(🟡)· 待回 |
| [2026-11-11](2026-11-11-agui-server-external-run-driver.md) | AG-UI 路由不认自带 run 驱动的 agent:注册表强制要 runtime、`routes` 不能按 agent 注入 run/stop、`/connect` 帧环私有 | jinshu | 🟡 不报错,锦书已绕(字面量路由盖过、`/connect` 回空流) | ✅ 已修（只编码未提交）：`:external? true` 免 runtime + `/info` 能力位按条目宣告；`:agents` 注入 run/stop；`:connect-source` 经 `deliver` 写帧环与当前流 · ✅ 锦书 0.5.440 复测通过(绕法全删) · ✅ 小缺口已修：体超限由库直接 413，不调外部 `:run`；单路由同口径 · ✅ 锦书 0.5.441 复测通过(自家 nil→413 分支已删,补了超限判据) |
| [2026-11-11](2026-11-11-openai-stream-usage-default.md) | OpenAI 兼容线**流式用量缺省不开**(`stream_options.include_usage`),显式开了又**不分流式与否**都带(非流式请求会被严格端点拒) ⇒ 经 LiteGate / DashScope 这类末块不原生带 usage 的端点,用量恒空 | jinshu | 🟡 不报错,账本与压缩判断按 0 算 | ✅ 已修（只编码未提交）：流式缺省 `include_usage true`，`:stream-options` 可覆盖 / `false`·`{}` 关闭；非流式恒不发 · ✅ 锦书 0.5.441 复测通过(自家钩子已删;请求体判据 + LiteGate 真跑用量对账) |
| [2026-11-11](2026-11-11-deftool-nested-object-and-param-order.md) | `deftool` 的**对象参数写不了嵌套 schema**(`:properties` / `:required` 被静默丢掉),参数 **>8 个时声明顺序丢** | jinshu | 🟡 不报错,嵌套字段对模型不可见 | ✅ 已修（只编码未提交）：对象参数认 `properties`·`required`·`additionalProperties`，嵌套 required 进校验；顶层 properties 按参数声明序，>8 个也保序 · ✅ 锦书 0.5.442 复测:嵌套对象 schema 通过,39 件工具已全部换成 deftool;⚠ 保序只在 eval 下成立,AOT 失效 → 见下一条 · ✅ AOT 那条也已修(加载期构造) |
| [2026-11-11](2026-11-11-deftool-order-lost-under-aot.md) | `deftool` 的**参数保序在 AOT 下失效**:schema 作为常量嵌进元数据,AOT 重建成普通 map(>8 键 hash map);`#ordered/map` 在 AOT 下直接坏(ClassCastException) | jinshu | 🟡 不报错,单测绿、发出去的包里参数顺序乱 | ✅ 已修（只编码未提交）：schema 改**加载期**构造（`tool-meta` + `alter-meta!`），eval 与 AOT 同路径、顺序一致；嵌套属性表给保序写法 `[[:字段 {…}] …]`；`(array-map …)`/`#ordered/map` 的坑写进文档；AOT 判据钉在 `tool_test`（编译成 class 后加载再比顺序，旧实现跑红）· ✅ 锦书 0.5.445 复测通过(AOT 顶层保序,绕法已删);✅ 小缺口已修（只编码未提交）：键值对属性表递归进 `:items` 与更深嵌套对象 |
| [2026-12-10](2026-12-10-chartroom-start-run-runs-inline.md) | `start-run!` 没有「立刻返回」：`dispatch` 在调用线程上调 `chat-async`,模型的 deferred 在挂延续之前就好了 ⇒ 整轮(含工具 / 委派)在调用线程上跑完 | chartroom | 🟠 偶发卡死(判据);生产上请求线程被占一整轮 | ✅ 已修（只编码未提交）：`start-or-supersede!` 把 `dispatch` 丢到虚拟线程上发起（`bound-fn*` 带绑定），装配 + `:run/started` 仍在锁内，`start-run!` / `resume-run!` 立刻返回；判据 `runtime-test/start-run-returns-off-caller-thread-test`（把 `async/vthread` 与模型异步入口换成当场完成，竞态钉成必然；修前红）· ✅ 同账追加（2026-12-12）：`run-detached!` 也离开调用线程，判据 `runtime-test/run-detached-returns-off-caller-thread-test` · ✅ 观澜 0.10.471 复测通过（`off-caller-filter` 已删;`subagent_test` 同一 JVM 300 遍 0 卡） |
| [2026-12-14](2026-12-14-tool-schema-vs-provider-docs.md) | 工具 schema 对照 provider 官方文档：strict 开不了（方言没接 provider）、`:openai-strict` 把可选参数逼成必填、没有 Anthropic 方言、工具名不查、`input_examples` 无入口 | beamai 移植审查 | 🟡 不报错；手工开 strict 即 400 / 可选参数被编值 | ✅ 已修（2026-12-14）：provider 感知的 strict（`:strict` / `:strict-tools`，wire 层选 `:openai-strict` / `:anthropic-strict`，转不了或超上限按非 strict 发 + warning）、`:openai-strict` 可选改可空 + 清理、新 `:anthropic-strict`、`:input-examples` / `:wire-extra`、工具名校验 + 外来名清洗（TS-05～TS-08） |
| [2026-12-14](2026-12-14-coercion-integer-forms.md) | 参数强转：integer 字段 `"9007199254740993.0"` 经浮点偏 1、`"1e3"` 误拒、`:number` 收 `"1d"` / `"0x1p3"` | 外部用户（beamai 同步） | 🟡 不报错，值悄悄偏 | ✅ 已修（1.1.0） |
| [2026-12-15](2026-12-15-chartroom-drop-oldest-keeps-turn-user.md) | compaction：drop-oldest 把这一轮用户的原话丢掉，要 :protect? / :keep-last-user? | chartroom | 🟡 长循环里答非所问 | ✅ 已修（1.1.2，`:keep-last-user?` / `:protect?`） |
| [2026-12-16](2026-12-16-keelson-return-direct-ignores-failure.md) | `:return-direct` 不看工具成败：抛异常 / 参数校验不过 / 业务打回的那句话都被当成最终答案收尾，模型没有下一轮重做（`react.clj:203` 只看声明） | Keelson（替锦书转报） | 🔴 不报错，打回原文成了答案 | ✅ 已修（1.1.3）：出错 / 被拒不算交卷照常回灌；`:return-direct` 收谓词；新增 `tool/end-turn` |
| [2026-12-17](2026-12-17-resume-drops-frontend-tools.md) | **resume 续跑不带前端工具** ⇒ 前端工具答完之后模型手上没有任何前端工具，「检查 → 改 → 再检查」断在第 2 轮 | happy | 🔴 不报错 | ✅ 已修（1.2.1）：续跑与新 run 同一份 `:tools`（五支续跑都带）；挂起分类顺带修好 · 待报方复测 |

> 背景：happy（ClojureScript + UIx 的 AG-UI 客户端）2026-09-03/04 拿
> `examples/copilotkit/demo_server.clj`（`:4002`）做主力联调后端，逐页对着
> CopilotKit 的参照实现比。上面几条是那趟路上 **clj-agent 这一侧**留下的账。
