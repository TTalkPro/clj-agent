# resume 续跑不带前端工具 ⇒ 前端工具答完之后，模型手上再没有任何前端工具

报的人：happy（看图闭环 V3 真机，design/agent-visual.md）· 严重度 🔴 不报错，多轮前端工具循环断在第 2 轮

## 症状

前端工具 interrupt 用 `resume[]` 答复后（1.2.0 的 `payload {result content}` 路径），续跑的那一段 LLM 调用里**工具列表只剩服务端工具**。
模型原话（glm-5.3-flash，demo `/agui` live）：

> 本次会话里我可用的工具列表只有 get-weather 和 wipe-database，并没有 inspect_drawing。

于是「检查 → 按报告改 → **再检查**」的第二次检查调不出来：模型要么改调别的工具（实测连调 22 次 `get-weather`，撞 `max-iterations`），
要么放弃并说明工具不可用。全程不报错。

## 位置

`modules/clj-agent-server/src/im/ttalk/agent/server/agui/resume.clj`，`start!`：

- 新 run（`:else`，约 187–190 行）：`(merge ctx-opts {:tools (mapv agui-tools/frontend-tool real-frontend-tools) …})` —— 带前端工具；
- 续跑的五支（约 171 / 175 / 178 / 181 / 184 行）：`(rt/resume-run! runtime conversation-id … ctx-opts)` —— `ctx-opts` 里**没有 `:tools`**。

`rt/resume-run!` 本身是收 `:tools` 的（`runtime.clj` 约 574 行把它交给 `start-or-supersede!` → `:agent-fn`），只是路由没传。

## 怎么撞上的

1. 客户端声明前端工具 `inspect_drawing`，用户让模型「写 DSL → 调 inspect_drawing → 改 → 再调一次」；
2. 第 1 轮：模型调 `inspect_drawing` → `RUN_FINISHED outcome:interrupt`（`metadata.kind "frontend-tool"`）；
3. 客户端执行，下一次 run 带 `resume: [{interruptId, status: resolved, payload: {result, content}}]`，**同时 `tools` 里照常带着 `inspect_drawing`**；
4. 续跑的模型调用里没有 `inspect_drawing`。

happy 侧复现：demo `/agui` 开 live，连 `CLJ_AGENT_PROVIDER=zhipu CLJ_AGENT_MODEL=glm-5.3-flash CLJ_AGENT_VISION=1 CLJ_AGENT_STATE=0` 的 demo_server，
发「画一张 architecture 图……写好后调用 inspect_drawing 检查，按报告修改再检查，直到没有 error」。
抓到的第 2 次 POST /run：`tools` 含 `inspect_drawing`，`resume[0].payload` 有 `result`；服务端日志只有一次 `[pause] 等审批: inspect_drawing`，之后全是 `[tool] get-weather …`。

## 影响面

所有「前端工具要被调不止一次」的场景：看图闭环（检查 → 改 → 再检查）、多步前端操作（选区 → 读 → 改）。
只走单次前端工具、答完就收尾的场景看不出来。**不报错**；弱一点的模型会改调别的工具凑数，强一点的会说明工具不在。

旧路（客户端补 tool 消息再续跑、不走 `resume[]`）不受影响：那条是 `:else` 新 run，带工具。

## 建议

续跑各支与新 run 一样把本次请求声明的前端工具带上：`ctx-opts` 里统一 `assoc :tools (mapv agui-tools/frontend-tool real-frontend-tools)`
（审批类续跑也该带：审批答完之后模型照样可能要调前端工具）。

## 附带观察（不确定，未核实）

模型说它两次调 `inspect_drawing` 拿回来的是天气结果；服务端日志里确有两次 `get-weather`（北京 / 上海）。更可能是模型自己改调了 `get-weather`，
不是名字被错路由——但值得用确定性的假 provider 看一眼「调不存在的工具名」那一支回给模型的是什么。

另：`examples/copilotkit/demo_server.clj` 的 `:max-tokens 1024` 对 glm-5.3-flash 太小（推理吃满 1024、正文 0，`RUN_FINISHED` 空收尾），
RT-06 脚本用的 4096。happy 真机时用 `/tmp` 下的启动脚本在加载后把它改成 8192，没动仓库。

## 处理（2026-12-17，只编码未提交）

✅ 已修，照建议办：

- `agui/resume.clj` `start!`：前端工具（去掉服务端同名声明之后的那批）统一进 `ctx-opts {:tools …}`，新 run 与五支续跑（审批单条 / 多条 decisions /
  前端工具 reply / 旧路 tool 消息推断）全走同一份。新 run 那支原先的 `:tools` 并进来，不再单独 merge。
- 顺带修好的：runtime 的 `fe-names` 也吃这份列表——续跑那一轮里再调前端工具，挂起仍被认成 **frontend-tool**，而不是被报成审批。
  也就是说修前就算模型手上碰巧还有同名工具（如服务端工具同名），第二次挂起的 `metadata.kind` 也是错的。
- 判据 `im.ttalk.agent.server.agui.resume-test/resume-keeps-frontend-tools`：脚本化 provider 连调两次同一把前端工具——
  第 2 次 resume 的那一轮 provider 收到的工具列表含它、挂起 `outcome.type=interrupt` + `metadata.kind=frontend-tool`，第 3 次收尾。
  修前红（6 处）：第 2 轮工具列表为空 ⇒ `confirm` 变成「函数未找到」的 tool 结果，直接 `RUN_FINISHED` 收尾。
- `examples/copilotkit/demo_server.clj` 的 `:max-tokens` 1024 → 8192（附带观察那条：推理型模型思考吃满预算、正文 0）。

**附带观察核实**（确定性假 provider，调一把没声明的 `inspect_drawing`）：模型拿回的是 tool 消息 `错误: 函数未找到: :inspect_drawing`，
**不是**别的工具的结果——名字没被错路由。happy 真机上拿到的天气结果，应是模型看到这串错误后自己改调了 `get-weather`。
这串文案目前不带可用工具名（`invoke-tool` 的 ex-data 里有 `:available`，但没进结果文本），算另一笔小账，这次没动。

happy 侧：升级后不用改客户端——照旧在每次 `/run` 的 `tools` 里声明前端工具即可（本来就是这么发的）。
