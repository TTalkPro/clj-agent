# 工具结果带图（多模态 tool result）—— 让前端工具把渲染图交给模型

> 状态：RT-01～RT-06 已完成（2026-12-17；实现见 CHANGELOG [Unreleased]，RT-06 真机记录见 §九）。用户定：clj-agent 这部分**只开发不提交**。
> 起因：happy 的「看图闭环」（happy `design/agent-visual.md` §3.5）要让浏览器里的前端工具 `inspect_drawing`
> 把渲染出的 PNG 交给模型看。现状下这条路不通，原因见 §一。

---

## 一、现状

| 环节 | 现状 | 结果 |
|---|---|---|
| 用户消息多模态 | `codec/agui-content->neutral` 已把 AG-UI `InputContent` 翻成中立部件（8977df4） | ✅ 通（happy `agui/attachments` 的 docstring 还写着「没翻」，已过时，happy 侧顺手改） |
| 前端工具结果回传 | 前端工具 = interrupt（`metadata.kind "frontend-tool"`），客户端在下一次 run 的 `resume[].payload.result` 里带结果 | 只有 `result` 一格 |
| 中立 tool 消息 | `msg/tool-result`：内容**非字符串一律 `pr-str`** | 部件向量会被压成一串 EDN 文本 |
| wire：OpenAI Chat | `{:role "tool" :content (msg/content m)}` | Chat Completions 的 tool 消息**只收文本** |
| wire：OpenAI Responses | `function_call_output.output`：非字符串 `pr-str` | 同上 |
| wire：Anthropic | `tool_result.content` = 原样 | Anthropic 原生支持 tool_result 里放 image 块，但现在没经 `content->wire` 翻译 |

所以要改四处：入站（resume payload）、中立层（tool 消息可承载部件）、三个 wire、以及历史里图片的成本控制。

---

## 二、协议约定（客户端 → 服务端）

前端工具的 resume payload 增加一个**可选**的同级字段 `content`，形状就是 AG-UI 的 `InputContent` 数组（与用户消息附件完全相同）：

```json
{"interruptId": "…", "status": "resolved",
 "payload": {
   "result": "### Findings\n- error text-overflow [astro] …",
   "content": [
     {"type": "image", "source": {"type": "data", "value": "<base64>", "mimeType": "image/png"},
      "metadata": {"filename": "inspect-round-2.png"}}
   ]}}
```

- 不用「`result` 是数组就当部件」这种猜测：工具正常返回一个 JSON 数组时会被误读。显式的 `content` 字段，**没有它行为一字不变**。
- `content` 里也可以放 `text` 部件；拼装顺序 = `result`（转成文本部件，非字符串 JSON 编码）在前，`content` 各部件在后。
- `frontend-tool-response-schema` 补上 `content` 的描述（`{type: array, items: {type: object}}`），通用客户端据此知道可以带。

---

## 三、中立层

- `msg/tool-result`：`content` 是**中立部件向量**（`content/parts?`：向量、元素是 `:type` 为 keyword 的 map）时原样保存；其余仍走 `pr-str`。不影响现有调用方（它们传字符串或普通数据）。
- 新增 `content/parts?` 与 `content/split-media`（部件 → `{:text "合并后的文本" :media [文件部件…]}`），给 wire 层用。
- 历史存储：部件里的二进制本来就是 base64 字符串（`model.content` 的约束），EDN / SQLite 往返无需改。

---

## 四、wire 层

| provider | 做法 |
|---|---|
| **Anthropic** | `tool_result.content` 走现有 `content->wire`：文本 → `{type "text"}`，image/* → `{type "image" source {type "base64" …}}`；pdf 照现有 document 规则；音视频 → `:validation-error`（不静默丢） |
| **OpenAI Chat** | tool 消息只放 `split-media` 的文本；同一组连续 tool 消息**之后**补一条合成 user 消息：`[{type text "Attached by tool <name> (<call-id>):"} {type image_url …}…]`。不能插在 tool 消息中间（API 要求 tool 消息紧跟 assistant 的 tool_calls） |
| **OpenAI Responses** | 原生：`function_call_output.output` = `[{type input_text …} {type input_image image_url "data:…"}]`（RT-00 已按官方 API 参考确认），**不拆** |

- 合成 user 消息只在 **wire 层**生成，不进中立历史（历史里仍是一条带部件的 tool 消息），换 provider 重放时各自重新拆。
- 模型不支持图片（如纯文本模型）时由 provider 返回错误，照常走 `:validation-error`；客户端本来就按 `input-modalities` 决定要不要附图，正常情况下不会发生。
- `tokens.clj` 的图片估算对 tool 消息里的部件同样生效（核对一下它是否只扫 user 消息）。

---

## 五、图片在历史里的成本

看图闭环每轮会产生一张检查图；不处理的话，第 N 轮请求会把前 N−1 张旧图全部重发。

- clj-agent 只提供一个**可选 filter**：`image-retention-filter {:keep-last 1 :tools #{"inspect_drawing"}}`——在发给模型前，把较早的 tool 消息里的图片部件替换成一句文本占位（`"[image from round k omitted]"`）。**只改发送视图，不改历史存储**（与 compaction 缺省不改写的原则一致）。
- 缺省**不挂**；挂不挂、保留几张是宿主策略（Keelson / beamai_extra / 观澜 / 锦书各自决定），符合「clj-agent 只做底层、策略走 filter」的分层。

---

## 六、能力声明

客户端的 `:image :auto` 需要知道「这台运行时的前端工具结果能不能带图」。
`/info` 的 agent capabilities 里加 `custom.toolResultModalities`（RT-00：AG-UI 标准类目里没有这一格，按协议放进 `custom` 扩展），值 = 前端工具结果可承载的模态集合，如 `["image"]`。happy 侧读不到这一格就按「不能带图」处理（只回文字）。

---

## 七、分批（任务编号 RT，开工时再登记 TASK.md / tasks/）

| # | 内容 | 判据 |
|---|---|---|
| RT-00 ✅ | V0 核实：OpenAI Responses 的 `function_call_output` 能否带 `input_image`；Anthropic 格式 tool_result 带图真机一次；AG-UI capabilities 有无可用字段 | 结论见 §八 |
| RT-01 ✅ | 中立层：`content/parts?` / `split-media`；`msg/tool-result` 保留部件 | 单测：部件原样、普通数据仍 pr-str、EDN 往返 |
| RT-02 ✅ | 入站：resume payload 的 `content` → `agui-content->neutral` → 带部件的 tool 结果；response schema 补字段 | codec / runtime 单测：有 / 无 `content` 两条路径 |
| RT-03 ✅ | 三个 wire 的 tool 部件翻译（含 Chat 的合成 user 消息位置规则） | 每个 wire 的 neutral→wire 单测；多工具并行调用时合成消息只在整组之后出现一次 |
| RT-04 ✅ | `image-retention-filter`（可选，缺省不挂） | 单测：只改发送视图、存储不变 |
| RT-05 ✅ | 能力位 + `/info` | server 单测 |
| RT-06 ✅ | 真机：前端工具结果带图交给模型看并据此改 DSL（智谱 GLM） | 记录见 §九 |

门禁：`bb test` + `bb check-docs` + `clojure -M:test:copilotkit --focus :examples`；CHANGELOG [Unreleased]；docs/en 同步。**不提交**（用户定）。

---

## 八、RT-00 结论（2026-12-16）

真机验证只用智谱和 MiniMax（用户定）。用一张 96×64 的测试 PNG（左红 / 右蓝 / 底部绿条），模拟「模型调工具 → 工具结果带图 → 模型描述图」：

| 路径 | 结果 |
|---|---|
| Anthropic 格式：MiniMax `/anthropic/v1/messages`（clj-agent minimax provider 的端点），MiniMax-M3 / MiniMax-M3.1-Flash，`tool_result.content = [text, image(base64)]` | ✅ 真机：答出三块颜色 |
| OpenAI Chat 兼容：智谱 glm-4v-flash、MiniMax `/v1` 的 MiniMax-M3 / M3.1-Flash，tool 文本 + 紧跟合成 user 消息 `[text, image_url(data URI)]` | ✅ 真机：均答出三块颜色 |
| OpenAI Responses | 官方 API 参考：`FunctionCallOutput.output` 是 `string` 或 `input_text / input_image / input_file` 数组，`input_image.image_url` 收 data URL（≤20 MB）→ 原生支持。本机无 OpenAI key，未真机 |
| AG-UI capabilities | 标准类目无「工具结果模态」，用 `custom.toolResultModalities` |

结论：§四的三条 wire 方案都成立；Responses 改为原生放图，不拆。

---

## 九、RT-06 记录（2026-12-17）

模型：**智谱 glm-5.3-flash**（`GLM_API_KEY`）。测试 PNG：96×64，左半红 / 右半蓝 / 底部绿条。
工具结果文本带一份 `{"panelA":{"color":"?"},"panelB":{"color":"?"},"statusBar":{"color":"?"}}` 的 DSL，
任务 = 先调 `inspect_drawing` 工具看图，再 ①描述三块颜色 ②按图把 `?` 改成 red / blue / green。

脚本：`examples/agui_rich_tool_result_live_test.clj`
（需 `GLM_API_KEY`；`clojure -M -e '(load-file "examples/agui_rich_tool_result_live_test.clj")'`）

| 路径 | 结果 |
|---|---|
| OpenAI Chat 兼容（wire 合成 user 消息带 `image_url`） | ✅ 「左半是红色、右半是蓝色、底部是绿色」，DSL 改为 red / blue / green |
| Anthropic 兼容（`tool_result.content` = [text, image]） | ✅ 同上 |
| AG-UI 前端工具闭环（runtime resume `payload.content` → 中立部件 → wire） | ✅ 同上；`:tool/result` 事件的 content 是**部件向量**（不是 pr-str 文本） |

附带验证（设计 §四预期行为）：agent 忘传 `:model` 时落到 provider 缺省模型 glm-4.7（纯文本），带图请求被 GLM 拒
（`messages.content.type 参数非法，取值范围 ['text']`）→ 照常走 `:validation-error`，**不静默丢图**。

OpenAI Responses 仍未真机（本机无 OpenAI key，RT-00 已按官方 API 参考确认原生支持）。
