# 借鉴 Spring AI 2.1 / Spring AI Agent 0.8（总览）

> 日期：2026-12-06。对照对象：Spring AI **2.1.0 GA**（2026-11-20）与孵化中的
> **Spring AI Agent 0.8.0**（2026-12-03）。范围：把其中**clj-agent 还没有、或 Spring 的
> 设计明显更好**的部分立项，只编码不提交。编号前缀 `SA`，任务单 `tasks/SA-03.md`～`tasks/SA-09.md`（SA-01 / SA-02 Session 已撤回，见 §3）。
> 状态：✅ 已实施（2026-12-06；只编码，未提交）。

## 1. 原则（沿用）

- 库只定协议 + 进程内缺省实现；落盘实现留给外部库（同 PauseStore / CompactionStore / TaskStore）。
- 所有新能力**缺省关闭或缺省行为不变**；公开 API 向后兼容。
- 不加重依赖：本轮零新依赖。
- AG-UI 运行时仍是有状态的（PauseStore）；`filter.compaction` 仍缺省不改写。
- 会话管理（存储、压缩时机、回溯检索）属于上层，不进 agent 底层（2026-12-06 用户定，见 §3）。

## 2. 差距表

| # | Spring 特性 | clj-agent 现状（ns） | 判定 | 决定 |
|---|---|---|---|---|
| 1 | Session API：只追加事件日志 + 带版本的追加 + 投影视图 + 边界式压缩 + 回忆 | `memory`（ChatMemory）、`filter.compaction`（不改写，可插拔 CompactionStore） | 不适用 | **不做（已撤回）**：会话怎么存、何时压缩、能否回溯检索属于上层应用的决策，由宿主（Keelson、beamai_extra 等）用 filter + 现有记忆挂点实现；clj-agent 作为 agent 底层不为它定接口（§3） |
| 2 | 消息有序部件（text / reasoning / tool-call / tool-result / media / unknown）+ 不透明载荷原样回放 + 流式暂定工具调用部件 | `model.message`：`:content` 字符串或部件向量（text / file）、`:tool-calls`、`:blocks`（Anthropic thinking 签名 / Gemini thought signature 原样回放）；厂商原生块（`:type` 字符串）原样透传 = unknown。**流式没有工具调用增量** | 部分 | 有序部件：现有形状已覆盖回放语义，不重做消息模型（破坏面太大、收益只是换个形状）；SA-05 只补**流式暂定工具调用增量** |
| 3 | FinishReasonCategory（COMPLETED / TRUNCATED / TOOL_CALL / FILTERED / OTHER / UNSPECIFIED）+ 原词 | `model.response/normalize-finish-reason`：细粒度关键字（:stop / :tool-use / :max-tokens / :content-filter / :refusal / :pause / …），**原词丢失** | 部分 | SA-03：`finish-category` + `:raw-finish-reason` |
| 4 | 工具确认：元数据标记、整批暂停、逐件决定、无状态续跑、按名 / 参数判、孤儿调用补结果 | `approval`（`sensitive-policy` 按元数据、`rule-policy` 按名字 glob + 参数谓词、`hint-policy` 按 MCP 注解）、react 的 gate 暂停（**一件要问则整批不执行**）、`resume` 逐件决定（approve / reject 带理由 / reply / 改参数）、`:loop-state` 可 EDN 往返（PauseStore）、`heal-dangling-tool-calls!` | **已有** | 不做。差别只在叫法（`requires-confirmation` = `deftool {:sensitive true}`）；clj-agent 还多了改参数、会话缓存、拒绝熔断、模型审阅者 |
| 5 | 每回合工具调用上限（每工具 40 / 合计 150，throw 或告诉模型）+ usage 跨轮合计 | `max-iterations` 只限轮数；usage 只在有 `:on-event` 时累计、结果里没有 | **缺** | SA-04 |
| 6 | 护栏拒答 = 标成拒答的回复；结构化输出重试不重试它、缓存不存；统一错误家族 ContentFiltered ⊃ GuardrailRefusal | `safeguard-turn-filter` 回一条普通回复；`completion-gate-filter` / `validation-turn-filter` 会对它重试；没有错误类型 | **缺** | SA-03：`mark-refusal` / `refusal?` / `cacheable?`；`:content-filtered-error` ⊃ `:guardrail-refusal-error`；闸门跳过拒答 |
| 7 | DecisionModel（是非 / 单选 / 打分，带概率，一次调用，单题可拒）+ 重排 / 筛选 / 选工具 / 评审 + 自我修正 | 无 | **缺** | SA-06 `decision`：协议 + ChatModel 缺省实现（JSON 自报 / logprobs） |
| 8a | Agent 图：parallel 节点 + 选取策略 | `subagent.delegate/fanout-tool`：等全部、顺序汇总 | **缺** | SA-07 `parallel` + fanout `:select` |
| 8b | 子 agent 上下文传递 DELEGATED / FORKED / ISOLATED / 自定义 | 只有 ISOLATED（`:memory false` + 新会话 id） | 部分 | SA-07：delegate / fanout 的 `:context-mode` |
| 8c | 每节点 / 每轮 checkpoint、从最后完成的一步续跑 | PauseStore 存**暂停**快照（HITL / 环境类失败 / 子 agent 挂起）；崩溃中途不存 | 部分 | 不做：工具副作用不可重放，「从最后完成的一步续跑」要求工具幂等 + 每轮写盘，代价落在每个回合上；崩溃后的历史由 ChatMemory 持久化 + heal 悬空调用 + 重问兜底 |
| 8d | 扩展模型：同步 fail-fast hook / 同步拦截器（model / tool / conversation）/ 异步隔离监听 | filter 洋葱（`:chat` / `:tool` / `:iteration` / `:turn` = 拦截器，抛错即 fail-fast）、callbacks + `:on-event`（观察者，异常吞掉） | **已有** | 不做 |
| 8e | 节点迭代预算（缺省 100） | `:max-iterations`（缺省 10） | **已有** | 不做 |
| 9 | MCP：不可达 server 的工具冷却期内摘掉、不让请求失败；每连接客户端作用域 per-request / shared / custom | `mcp.tools/connect-servers` 只在装配期跳过挂掉的；运行中挂了每次调用都撞超时；客户端恒为共享 | **缺** | SA-08 `mcp.tools/server-pool` + core `flt/tool-availability-filter` |

不搬（理由）：

| Spring | 理由 |
|---|---|
| Spring Boot 自动配置、Micrometer 观测 | 框架特有；clj-agent 的观测是 `:on-event` + `events/metrics-collector` |
| VectorStore / 向量检索 ToolIndex | 与本仓「只留挂点」的一贯取舍一致（`filter.tool-search` 的 `IToolIndex` 已是挂点；SA-06 给了一个判别式索引） |
| 各 provider 专门的判别 API（托管 decision / rerank 端点） | 测不了、绑厂商；SA-06 用协议 + ChatModel 缺省实现，宿主可 `reify DecisionModel` 接自家端点 |
| 消息模型整体改成 parts 列表 | 见差距表 #2：回放语义已有，换形状要动 wire 层与所有 store 的存量数据 |

## 3. ~~SA-01 / SA-02 Session~~（已撤回，2026-12-06）

初版按 Spring AI 2.1 Session API 加了 `im.ttalk.agent.session`（只追加事件日志、带版本的追加、
投影视图、`session-memory`、`conversation-search-tool`）与 `session.compaction`（边界式压缩），
已实现并通过测试；之后用户定**整体撤掉**，代码、测试、任务单与文档均已删除。

理由：
- clj-agent 是 agent 的底层（模型调用、工具循环、filter 链、记忆挂点）。会话怎么存、何时压缩、能否回溯检索属于上层应用的决策，由宿主（Keelson、beamai_extra 等）用 filter + 现有记忆挂点实现；clj-agent 作为 agent 底层不为它定接口。
- 底层挂点已经够用：上层用 filter + `memory` / `filter.compaction`（含 CompactionStore）即可自建会话管理；
  底层再定一套 SessionStore 等于替上层规定会话形状。
- 初版事实上是**第二套记忆**（两套压缩、两套存储接口），还得靠 `session-memory` 包回 ChatMemory 才接得上——
  说明它不属于这一层。Spring 把 Session 放进核心是因为它是全家桶框架，分层与本仓不同。
- `conversation_search` 回溯检索工具随之删除；需要时由上层基于自己的日志实现。

## 4. （并入 §3，已撤回）

## 5. SA-03 收尾原因大类 + 拒答 + 内容被拦错误家族

- `response/finish-category`：`:completed :truncated :tool-call :filtered :other :unspecified`；
  `make-response` 在 record 扩展键上留 `:raw-finish-reason`（不改定位构造器）。
- `response/mark-refusal`、`refusal?`（标过的，或大类 `:filtered`）、`refusal-by`、`cacheable?`
  （拒答 / 截断 / 空补全不缓存——clj-agent 自己没有响应缓存，给宿主的缓存用）、`throw-if-filtered!`。
- `model.error`：`:content-filtered-error`、`:guardrail-refusal-error`（都不可重试）；
  `content-filtered?` 认两者、`guardrail-refusal?` 只认后者；`content-filtered-ex` 构造。
- `safeguard-turn-filter`：回复经 `mark-refusal`（`:refusal/by :safeguard`）；`:throw? true` 改抛护栏拒答。
- `completion-gate-filter`（含 `validation-turn-filter`）：响应是拒答时不问闸门、不重试。
- simple-agent 的完成结果在拒答时带 `:refusal? true`。

## 6. SA-04 工具调用上限 + usage 合计

- `:tool-call-limits`（react invoke / resume opts、simple-agent `create-agent` / `chat`）：
  `true` = `{:per-tool 40 :total 150 :mode :tell}`；map 与缺省合并；`:tools {"名字" n}` 单独上限。
  **缺省开**（2026-12-06 用户定，同 Spring）：不给 / nil = 缺省值，`false` = 不设限。
- 判定在批前：本回合已做的调用（records，含被拒的）+ 这一批按顺序累加；超的那几个——
  `:tell`：不执行，结果是「已达上限」说明（走 gate 的 `{:reject … :text …}` 分支，records 记 `:rejected`）；
  `:throw`：抛 `{:reason :tool-call-limit-exceeded :over […] :limits …}`，整批不执行（同 max-iterations 的抛法）。
- usage：react 每轮恒累计，`invoke` / `resume` 结果带 `:usage`（各轮合计），simple-agent 完成结果同样带。

## 7. SA-05 流式暂定工具调用增量

OpenAI 兼容流与 Anthropic 流在工具参数增量处发 `{:tool-call-deltas [{:index :id? :name? :args-delta}] :partial? true}`：
只给界面预览（参数边到边显示），**从不被当成调用、不进记忆**（token-data 本来就不进记忆），
最终调用以累积结果为准。`:partial?` 的 token-data 不算「已交付」：ChatModel 与 stream-client 的
「只在首个 token 前重试」不因它关闭（重试后预览会从头再来）。消费方按 key 分派（agui `token-fn`
等）天然忽略它；AG-UI 仍在响应后发 `TOOL_CALL_*`（不改，避免重复事件）。

## 8. SA-06 DecisionModel

`im.ttalk.agent.decision`：题型 `yes-no` / `choice` / `score`；协议 `DecisionModel/decide`（同序返回、
单题可 `refused`）；缺省实现 `chat-decision-model`：

- `:json`（缺省）：一次调用、模型自报概率（**未校准**，只适合排序 / 粗筛）；
- `:logprobs`：每题一次、只答一个记号，读 OpenAI 兼容 `logprobs.top_logprobs`（`:logprobs` /
  `:top-logprobs` 选项已在 openai-compat 的白名单里）；
- `:auto`：先试 logprobs，没有就整组退回 json。

现成用法：`rerank`、`filter-documents`（`relevance-criterion` / `injection-criterion`）、
`decision-tool-index`（实现 `filter.tool-search/IToolIndex`：单选 + 「都不需要」）、`judge`（多标准一次判，
各自阈值）+ `self-refine`（不过就带反馈重写，有轮次上限）。

## 9. SA-07 并行选取策略 + 子 agent 上下文传递

- `im.ttalk.agent.parallel/run-parallel`：虚拟线程上跑一组 thunk；策略 `all` / `first-n` /
  `first-matching` / `at-least` / `succeeded-within` / `with-timeout`，在开始、每个完成、到点时问；
  收时取消未结束的（`:on-cancel`）；结果按声明顺序，没采用的为 nil，另有 `:status` / `:errors` /
  `:timed-out?` / `:satisfied?`。
- `fanout-tool :select`：每路一个分支等自己的子 agent，策略收时 kill 其余，`:timeout` 叠作总死线。
- `delegate-tool` / `fanout-tool :context-mode`：`:isolated`（缺省）/ `:forked` / `:delegated` /
  `(fn [parent-msgs args ctx] -> 种子)`；`:forked` 要 `:parent-memory`，从父历史副本（去掉悬空的
  发起调用）开始，子 agent 的过程不回写。**`:delegated` 等价 `:forked`，保留为别名（2026-12-06 用户定）**：在 clj-agent 里委派本身
  就是父的一次工具调用，「请求」与「最终答案」以 tool_call / 工具结果进父历史——正是 Spring
  DELEGATED 回写的两样；在工具执行中途往父历史里另插消息反而会劈开调用与结果。

## 10. SA-08 MCP 连接池

`mcp.tools/server-pool`（`:cooldown-ms` 缺省 30 s、`:client-scope` `:shared` / `:per-call` / `(fn [spec] client)`）：
`refresh!` / `pool-tools`（当前可用 server 的工具）、`available?` / `available-tool-names` / `pool-status` /
`close-pool!`。调用时**传输层**失败（不是 server 回的 JSON-RPC 错误）⇒ 冷却；冷却中快速失败（不碰网络），
`flt/tool-availability-filter`（core，`:chat` filter）按谓词把它们从这一轮的 `:tools` 里拿掉。
MCP 模块仍不依赖 agent 侧任何模块（谓词是普通函数）。

限制：工具在装配期进注册表；起服务时就挂着的 server，它的工具要等宿主下次组装（`pool-tools`）才出现。

## 11. 待用户定

1. ~~工具调用上限缺省关还是开~~ —— 已定（2026-12-06）：缺省开，同 Spring 40 / 150，`false` 关闭。
2. ~~`:mode` 缺省 `:tell` 还是 `:throw`~~ —— 已定（2026-12-06）：缺省 `:tell`（beamai 同步改为 `tell_model`）。
3. ~~Session 落盘实现要不要进 client~~ —— 已定（2026-12-06）：Session 整体撤出 clj-agent（§3），会话管理归上层。
4. AG-UI 要不要消费 SA-05 的暂定工具调用增量，把 `TOOL_CALL_ARGS` 改成边流边发（要改发射器的去重逻辑）？
