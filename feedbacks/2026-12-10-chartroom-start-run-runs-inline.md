# start-run! 没有「立刻返回」：模型的 deferred 先好了 ⇒ 整轮在调用线程上跑完

- 来自：chartroom（观澜），clj-agent-agui **0.8.466**
- 严重度：🟠 偶发卡死（判据），生产上是 HTTP 请求线程被占满一整轮
- 日期：2026-12-10

## 现象

观澜全量 `bb test` 偶发卡死在 `subagent_test`（0% CPU 十几分钟）。压测同一个 ns，**第 112 遍**卡住，线程转储：

```
"main" TIMED_WAITING
  chartroom.agent.run.subagent$await_child          ← 委派工具在等子 agent（子 agent 的模型桩故意吊着，等测试按停）
  ...
  im.ttalk.agent.react.VirtualThreadToolCallingManager.execute_tool_calls
  im.ttalk.agent.react$run_tool_loop_STAR_$iteration_terminal ...
  java.util.concurrent.CompletableFuture.uniApplyNow  ← thenApply 挂上去时 future 已经完成 ⇒ 当场续
  ...
  im.ttalk.agent.simple_agent$chat_async
  im.ttalk.agent.agui.runtime$launch_BANG_$fn           ← :dispatch
  im.ttalk.agent.agui.runtime$start_or_supersede_BANG_
  im.ttalk.agent.agui.runtime$start_run_BANG_
  chartroom.agent.run.driver$start_BANG_
  （测试线程）
```

`start-run!` 的文档说「**立刻返回**，run 在后台跑」，但 `start-or-supersede!` 是在调用线程上 `(dispatch)` ⇒ `agent/chat-async`。
模型调用走 `async/vthread` 兜底（或原生异步）时，只要它在 `thenApply` / `thenCompose` 挂上之前就完成了（假模型、本地小模型、
恰好很快的端点），CompletableFuture 就在**调用线程**上把延续当场续下去 —— 工具循环、工具执行（含委派 → 等子 agent）全在那根线程上，
`start-run!` 要等这一轮跑完才返回。`launch!` 的注释里其实已经写了「provider 是同步的时整轮就在调用线程上跑完」，只把锁挪了出去，没挪线程。

后果：
- 判据：测试线程卡在 `start!` 里，拿不到句柄去按停，吊着的子 agent 永远等不到取消 ⇒ 整套测试卡死。
- 生产：HTTP 层在请求线程上调 `start-run!` ⇒ 这一轮跑完之前拿不到返回值、订阅不上（`:since` 能补帧，但请求线程被占住一整轮）。

## 建议

`dispatch` 本身挪到虚拟线程（或 runtime 的 executor）上发起：`(async/vthread dispatch)` / `(.execute exec dispatch)`，
`start-run!` 只负责装配（锁内）+ 认领槽位 + 发 `:run/started`，然后返回 —— 与文档一致，也不再依赖模型 deferred 的完成时机。
判据：provider 实现 `IAsyncLLMProvider` 且回**已完成**的 future、第一轮回一个会阻塞的工具调用 ⇒ `start-run!` 仍应在毫秒级返回。

## 观澜这边的绕法

`chartroom.agent.run.agent/off-caller-filter`：主 agent 的 chat-client 上挂一个 `:turn` filter，
`(flt/fbind (async/vthread #(chain req)) identity)` —— 整轮挪到虚拟线程，调用线程只挂延续就回。库修好后删掉。

## 处理（2026-12-10，只编码未提交）

- `runtime/start-or-supersede!` 的 `:launch` 分支：`(dispatch)` ⇒ `(Thread/startVirtualThread (bound-fn* dispatch))`。
  装配（认领槽位 + `:run/started`）照旧在锁内、发起照旧在锁外，只是发起不再占调用线程；`start-run!` 与 `resume-run!` 共用这条路。
  `dispatch` 自己把同步抛出的异常收进 `finish-run!`，换线程后不会丢。
  ⚠ 没经 `async/vthread`：判据要把它换掉来制造竞态，这里若也走它就一起被换了。
- 判据 `im.ttalk.agent.agui.runtime-test/start-run-returns-off-caller-thread-test`：`with-redefs` 把 `async/vthread`
  （chat-async 第一步 heal 读 store 用它）与 `chat-model/call-async*` / `stream-call-async*` 换成「当场跑完、回已完成的 deferred」，
  第一轮工具卡在闸门上 ⇒ `start-run!` 须 3 s 内返回 `:started`，放行后 `:run/finished`。修前红（start-run! 超时、返回 nil），修后绿。
- 观澜那边的 `chartroom.agent.run.agent/off-caller-filter` 在升级到含此修复的版本后可以删。
- 同类：`run-detached!` 也是在调用线程上调 `chat-async`（返回值本来就是 future，没占槽位 / 锁），这次没动。

## 处理（2026-12-12，只编码未提交）

- 同类账销掉：`run-detached!` 的发起也抽到 `launch-off-caller!`，直接起虚拟线程、带上调用方绑定，⛔ 不经 `async/vthread`。
  `:run/started` 仍在调用线程上发完再发起，避免后续模型事件抢在它前面；跑完后返回的 future 才会完成。
- 判据 `im.ttalk.agent.agui.runtime-test/run-detached-returns-off-caller-thread-test`：竞态钉法与 `start-run!` 相同
  （模型异步入口当场完成、第一轮工具卡闸门）⇒ `run-detached!` 须 3 s 内返回，future 仍未完成；放行后 `:run/finished`。
- 观澜已升 **0.10.471**，自家 `off-caller-filter` 已删；`subagent_test` 同一 JVM 300 遍 0 卡。

