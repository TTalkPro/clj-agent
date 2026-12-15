# 工具参数 Schema 设计：单源双投影 + 单一校验引擎（1.0 重构）

> **状态：✅ 已落地（2026-12-12；1.0 破坏性重构，TS-01 ~ TS-04 全部完成）**
>
> 起因：`deftool` 的参数校验有两套（手写的 `tool-args` 与新引入的 Malli），
> 且「发给模型的 schema」与「运行时校验用的 schema」是两个来源。本文把它们收敛成
> **一份声明 → 两个投影 → 一个校验引擎**，并把 wire 方言（OpenAI strict / Gemini）
> 提升为独立一层。
>
> 先读 [`design-principles.md`](design-principles.md)（§1 无真实需求不建 / §2 框架无关）。
> 工具执行引擎见 [`tool-calling-manager-design.md`](tool-calling-manager-design.md)，
> 超时语义见 [`tool-timeout-design.md`](tool-timeout-design.md)。
> `tool-args` 的原始借用记录见 [`../designs/runtime-borrow.md`](../designs/runtime-borrow.md) §8（R-08）。

---

## 0. TL;DR

| 决定 | 内容 | 否决了什么 |
|---|---|---|
| 单源双投影 | 参数声明是唯一事实源 → JSON Schema（wire）+ Malli（运行时） | 「LLM schema 与校验 schema 各写一份」 |
| 单一引擎 | 运行时校验只走 Malli；`tool-args` 在 1.0 整体退役 | 手写 JSON Schema 校验器（200 行）与两套并存的漂移 |
| 边界强转 | 1.0 起，模型给的 `"3"` 在**进入工具体前**转成 `3` | keep-raw（校验宽容、body 拿原始字符串） |
| dialect 分层 | wire schema 走 profile（`:default` / `:openai-strict` / `:gemini`） | 「一份 schema 伺候所有 provider」 |
| 外来 schema fail-open | MCP 工具的 JSON Schema → 加固 → 桥 → 同一引擎；不认识的构造放行 | 自己造一套 schema DSL 去「完整表达」JSON Schema |

**一句话**：把「声明 → 校验」这条链做薄（一个事实源、一个引擎），把「声明 → 模型」这条链做厚
（方言适配 + 加固）。两件事原本被塞进同一个 schema 对象里，于是互相拖累。

---

## 1. 现状与问题

### 1.1 现状

- `deftool` 参数声明 → `params->json-schema` → 手写 `input_schema`（发给模型）；
- 运行时校验走 `tool-args/validate`（手写 JSON Schema 子集校验器，约 200 行）；
- 2026-12 起新增 `:args-schema`（Malli）作为**可选**的作者级强约束，与 `tool-args` **串行**执行。

### 1.2 三个真问题

**P-1 两套校验器并存 = 两份「作者意图」**

`deftool` 声明里的 `:enum` / `:minimum` / 嵌套 `:properties` 只出现在 JSON Schema 里；
作者在 `:args-schema` 里写 Malli 时，这些约束**不会自动出现在 Malli 侧**。
若两者串行且任一失败即报错，则约束集是「两份手写清单的并集」，作者必须手动保持同步——
加了一份 `:args-schema` 反而容易**漏掉**声明里的约束（早期设计正是「有 Malli 就跳过 JSON Schema」，
已改为两者都跑，见 §3.4）。

**P-2 手写校验器是「第二套 JSON Schema 实现」**

`tool-args` 自己实现了 type/enum/pattern/bounds/items/properties/required 的解析与宽容规则，
与 JSON Schema 规范、与各 provider 的实际方言，都是三份互不同步的理解。

**P-3 wire schema 只有一种方言**

我们只出「类 Claude 的宽方言」。OpenAI strict mode 要求 `additionalProperties:false` 铺满 +
全部属性进 `required`；Gemini 用大写 `type` 与 `nullable`。今天用户要自己改 schema，
或干脆不用 strict。

### 1.3 参照物（不是「抄」，是「看成熟实现怎么做同一件事」）

**OpenAI Agents Python（`openai/openai-agents-python`）**：

- `src/agents/function_schema.py` 的 `FuncSchema` 一个 record 同时持有
  `params_pydantic_model`（运行时校验）与 `params_json_schema`（wire）——
  **单源双投影，且不自造 schema DSL**（源是 Python 类型注解，校验器是宿主生态的 Pydantic）；
- `src/agents/strict_schema.py` 的 `ensure_strict_json_schema` 是纯 **JSON→JSON** 的
  方言转换器（约 450 行）：`additionalProperties:false` 铺满、`required` 全量、
  `oneOf → anyOf`、单项 `allOf` 就地合并、`$ref` unravel + 递归检测、
  **节点预算 `_MAX_SCHEMA_NODES=100_000` 与深度上限 `_MAX_SCHEMA_DEPTH=100`**
  （源码注释点名用途：防御第三方 MCP server 广告的恶意 schema）；
- 运行时是「Pydantic 校验（lax，会 coerce）→ 把**校验后的干净值**传给函数」。

**JSON Schema for Function Calling（jsonic 指南）**：给出三家 provider 的关键字兼容矩阵。
**交集很窄**（`type` / `properties` / `required` / `description` / `enum` / 嵌套对象 / 数组 items），
`minimum`/`maximum`/`pattern` 不在交集里（OpenAI strict 禁用、Gemini 有限支持）。

**Malli 0.18**：Malli 只做 **Malli → JSON Schema**（`malli.json-schema/transform`），
**没有** JSON Schema → Malli 的反向转换——这不是偷懒，是 §5.2 的结论。

---

## 2. 目标架构

```
                    ┌─→ params → json-schema ─→ dialect normalize ─→ 发给模型
参数声明（唯一事实源）┤                              （:default/:openai-strict/:gemini）
   parse-param       └─→ params → malli-schema ─→ coerce ─→ validate ─→ 工具体（干净类型值）

外来 JSON Schema（MCP / 内联工具）
   ─→ 加固（节点预算/深度/open-object/$ref）─→ fail-open 桥 ─→ 同一个 Malli 引擎

:args-schema（作者声明的 Malli）─→ [:and 生成 schema 作者 schema]─→ 同一条 explain 流
```

不变量：

- **I-1**：LLM 看到的 schema 与运行时校验的 schema **来自同一份声明**，不允许手写两份；
- **I-2**：运行时校验只有一个引擎（Malli）；JSON Schema 只出现在 wire 侧；
- **I-3**：wire 方言转换是**纯函数**（JSON → JSON），不参与校验；
- **I-4**：外来 schema 一律 fail-open：宁可漏校验，不可误拒合法调用；
- **I-5**：错误消息**随 schema 走**（`:error/message`），formatter 只负责路径 + 取值 + 排版。

> 2026-12-15（TS-09～TS-13，[`designs/tool-schema-idiomatic.md`](../designs/tool-schema-idiomatic.md)）新增两条：
> **I-7 强转跟着 schema 走**（生成 schema 上的 `:decode/tool`，加载期编译的 decoder 执行，schema 之外没有第二份强转逻辑）；
> **I-8 错误先是数据**（`:problems`，字符串行由它派生、一一对应）。

---

## 3. 运行时层：params → Malli

### 3.1 生成器

`params->malli-schema` 从 `parse-param` 的结果生成 Malli schema，形状与 JSON Schema 投影**逐项对应**：

| 声明 | JSON Schema（现状） | Malli（新增） |
|---|---|---|
| `:string` | `{"type":"string"}` | `:string` |
| `:int` | `{"type":"integer"}` | `:int` |
| `:number` | `{"type":"number"}` | `:double`（强转后校验） |
| `:boolean` | `{"type":"boolean"}` | `:boolean` |
| `:enum [..]` | `enum` | `[:enum ..]`（含数字的枚举按数值比，`1` = `1.0`：`:fn` + `:json-schema/enum`） |
| `:minimum` / `:maximum` | `minimum` / `maximum` | `[:int {:min n :max m}]` / `[:double {:min n :max m}]`（TS-10；外来 schema 用 `[:>= n]` / `[:<= m]`） |
| `:exclusive-minimum` / `:exclusive-maximum` | `exclusiveMinimum` / `exclusiveMaximum` | `[:> n]` / `[:< m]` |
| `:pattern` | `pattern` | `[:re #"..."]` |
| `:min-length` / `:max-length` | `minLength` / `maxLength` | `[:string {:min n :max m}]` |
| `:min-items` / `:max-items` | `minItems` / `maxItems` | `[:sequential {:min n :max m} :item]` |
| `:items` | `items` | item schema |
| `:properties` / `:required` / `:additional-properties` | 嵌套 object | 嵌套 `[:map ...]`（`additionalProperties:false` → `{:closed true}`） |

生成器与 `params->json-schema` 共用同一份 `parsed-params`，因此 **I-1 由构造保证**，
不靠作者同步两份清单。

### 3.2 边界强转（1.0 契约升级）

模型给 `"3"` 是常态。0.x 的处理是「校验宽容、body 拿原始字符串」；1.0 改为**边界强转**：

| 声明类型 | 接受 | 转换 | 拒绝 |
|---|---|---|---|
| `:int` | 整数、\|x\| ≤ 2^53 的整数值浮点、`"3"`、`"3.0"`、`"1e3"`（数字串按 BigDecimal 精确算，2026-12-14 起） | → long | `"3.5"`、`"abc"`、`3.5`、超过 2^53 的浮点、超长 / 指数越界的串 |
| `:number` | 数字、`"3.5"`、`"1e3"` | → double | `"abc"`、`"1d"` / `"0x1p3"`（数字串先过 `[+-]?\d+(\.\d+)?([eE][+-]?\d+)?`）、溢出 |
| `:boolean` | `true/false`、`"true"/"false"` | → boolean | `"maybe"`、`1` |
| `:string` | 字符串 | 不转 | 数字**不转**（声明是 string 就是 string） |
| `:array` / `:object` | 结构正确者 | 本身不转；元素 / 属性按各自声明强转（2026-12-15 起嵌套也转，TS-09） | — |

三条边界规则：

- **nil 视同未给**（可选参数给 `null` → 取默认值 / 缺省），与 0.x 的宽容一致；
- **未知键保留**（不报错，也不丢），与 0.x 一致；
- ~~**只转顶层参数**~~：1.0 只转顶层（§7 风险 R-4）。**2026-12-15（TS-09）起嵌套也强转**：强转挂在生成的
  Malli schema 上（类型节点的 `:decode/tool`，命名 transformer `tool-schema/tool-transformer`，加载期编译成
  `:tool/args-decoder`），`:map` / `:sequential` 自然递归——`:items {:type "integer"}` 里的 `"3"`、嵌套对象里的 `"true"`
  都转。解析不了就原样返回（Malli 惯例），交给 schema 报类型错；失败原因由类型节点的 `:error/fn` 按值重算，文案不变。
  有强转失败（任一层）时只报强转失败。外来 JSON Schema（MCP / 内联）**仍只校验不强转**（I-4）。
  按类型的强转是多方法 `tool-schema/decode-tool-value`，宿主可为自定义声明类型注册（TS-13）；数值认 Clojure 数值塔
  （BigInt / Ratio / BigDecimal，TS-12）。

为什么改：`:int` 参数在函数体里**永远应该是整数**。0.x 的宽容让函数体拿到 `"3"`，
于是每个工具体都要自己 `parse-long`——**类型声明成了谎言**。OpenAI Agents Python 走的是
同一条路（Pydantic lax 校验后把干净值传给函数）。

破坏面（如实记录）：现有工具体里对已声明 `:int` / `:number` 参数做防御性解析的代码
（`(parse-long x)`、`(Integer/parseInt x)`）会收到 `Long` 而抛异常——**这是 1.0 的破坏性变更**，
迁移指南须逐条点名（§6.4）。

### 3.3 错误消息约定

- **消息随 schema 走**：生成器在构造 Malli schema 时把中文 `:error/message` 挂上去
  （`[:> {:error/message "应 > 0"} 0]`；类型节点 `[:int {:min 1}]` 用 `:error/fn` 按值给出「应为整数」/「应 ≥ 1」/强转失败原因），
  Malli 的 `me/error-message` 直接读出；
- **错误先是数据**（2026-12-15，TS-11）：explain 先变成 `:problems`
  `[{:path :in-str :type :value :message}]`（`:type` 见 `tool-schema/problem-types`），字符串行由它派生；
  同一路径有类型错时不再报该路径上的约束；
- **formatter 只做三件事**：把 Malli 的值路径（`:in`）渲染成 `opts.tags[1]`、
  带上出错值（`（实为 1）`）、一次报全并排序；
- **格式**：`path: 消息（实为 值）`，缺参固定为 `缺少必需参数: path`；
- 作者自写的 `:args-schema` 错误回落 Malli 英文原文（作者可以用 `:error/message` 自己写中文）——
  **声明权归作者**，框架不替作者翻译；
- 宽容与边界由**同一份生成器**成对产出：不要让作者手写「宽容类型 + `[:>= 1]`」的组合
  （数值字符串过类型校验却挂在数值比较上——已在实现中踩到，见 §9 教训 L-1）。

### 3.4 `:args-schema` 的合成

作者声明的 `:args-schema` 与生成 schema 用 `[:and ...]` 合成，**一条 explain 流**：

- 生成 schema 覆盖「声明里写了的约束」，作者 schema 覆盖「声明表达不了的约束」（谓词、跨字段）；
- 交集语义：作者 schema 不能放宽生成 schema 的约束（与 0.x 的 AND 行为一致）；
- 作者 schema 非法 → **加载期**抛（fail fast），不等到第一次调用。

---

## 4. wire 层：dialect profiles

### 4.1 profile 表

| profile | 目标 | 变换 |
|---|---|---|
| `:default` | 类 Claude 宽方言（现状） | 不变 |
| `:openai-strict` | OpenAI strict mode | `additionalProperties:false` 铺满；`required` = 全部键，**原来可选的属性改可空**（`type` 并 `"null"`、`enum` 加 `null`、`const`/`anyOf` 加 null 分支，TS-05）；`oneOf → anyOf`；`allOf` 就地合并；`$ref` unravel；不支持的关键字进 description；**open object 直接报错**（不能静默改语义） |
| `:anthropic-strict` | Anthropic strict tool use（TS-06） | `additionalProperties:false` 铺满、required 不动；不支持的约束（数值边界 / 长度 / `format` / 复杂 `pattern` …）删掉、写进 description（`约束：{…}`），**运行时仍按原 schema 校验** |
| `:gemini` | Gemini functionDeclarations | `type` 大写；`nullable: true` 取代 `type:[x,null]` |

> 2026-12-14（TS-05～TS-08）：方言由 **provider 的 wire 层**选（OpenAI ⇒ `:openai-strict`、Anthropic ⇒ `:anthropic-strict`，
> 工具 / 宿主声明 `:strict` / `:strict-tools`），变换失败或超上限 ⇒ 该工具按非 strict 发 + warning（I-6）。
> 详见 [`designs/tool-schema-wire.md`](../designs/tool-schema-wire.md)。

### 4.2 加固清单（照抄 OpenAI 的 `ensure_strict_json_schema`）

- **节点预算 `_MAX_SCHEMA_NODES = 100_000`** 与 **深度上限 `_MAX_SCHEMA_DEPTH = 100`**：
  防 `$ref` 扇出指数膨胀（DoS）。**MCP 的 schema 是不可信输入，这两条是必选项，不是可选项**；
- `additionalProperties: {}`（空 schema，OpenAPI/MCP 常见，意为「允许任意」）**必须用
  `is not false` 严格比较**——falsy 判断会静默留下非 strict schema；
- `$ref` 与约束 sibling 并存 → unravel 或报错，不能「假装没看见」；
- 根节点不得是 `anyOf`、不得是可空对象 → 报错。

### 4.3 不做的事

- 不做「所有 provider 的交集子集」输出——交集会丢掉 `minimum`/`pattern`
  （OpenAI strict 禁用、Gemini 有限支持，但 Claude 全支持），得不偿失；
- 不把 dialect 变换混进校验层——**I-3**：它是纯函数，且要在**发给模型之前**跑完。

---

## 5. 外来 schema：MCP 与内联工具

### 5.1 现状缺口

内联工具（MCP 等）**在框架里完全不校验**（设计上推给 server 自己校验）。
结果是：MCP server 的 schema 再离谱，框架也不拦——错误只在工具体内部以异常形式暴露。

### 5.2 桥（fail-open）

JSON Schema → Malli 的桥**只做编译，不做校验**：

- 认识的键编译进 Malli（`type` / `enum` / `const` / `pattern` / 数值与长度边界 /
  `items` / `properties` / `required` / `additionalProperties`）；
- **不认识的构造（`$ref` / `anyOf` / `oneOf` / `allOf` / `format` / `patternProperties` …）
  降级为 `:any`**，绝不近似猜测——对第三方 schema，**假阳性（拒掉合法调用）远比假阴性严重**；
- 编译失败 → 该工具**不校验**，不抛（外来的怪 schema 不该炸 `build-chat-client`）；
- 键名 string / keyword 都认（MCP 形状）；args 归一化后再校验。
  **落地口径（2026-12-13 补）**：schema 的属性名一律编成 **keyword 键**，校验前参数经
  `tool-schema/normalize-args`（各层 map 字符串键 → keyword、`java.util.List` → vector）；handler 收到的仍是原参数。
  1.0 首版漏了参数这一侧、又把 schema 键形「保持原样」：MCP 的 `inputSchema` 是字符串键，provider 解析的参数是
  keyword 键（`parse-string … true`）⇒ 每个带必需参数的 MCP 工具都报「缺少必需参数」、handler 从不被调用。
- 同样按 fail-open 收紧的几处：draft-4 布尔 `exclusiveMinimum` / `exclusiveMaximum` 修饰同侧边界（原来当数字比、全拒）；
  可选属性给 `null` ≙ 没给（`[:maybe …]`）；`integer` 收任何整数值（BigInteger、`3.0`）；数字枚举按数值比（`1` = `1.0`）；
  数组收任何序列；约束值本身畸形（`"minimum": "5"`、非串 `pattern`、非数组 `enum`）⇒ 忽略那一条。

### 5.3 与 `tool-args` 的关系

`tool-args` 对 `$ref`/`anyOf` 的处理也是「不深入」——桥延续同一哲学，但把它**显式化**、
并把覆盖面从「我们自己生成的 schema」扩展到「任意第三方 schema」。

---

## 6. 迁移（1.0 破坏性变更）

### 6.1 删什么

- `im.ttalk.agent.tool-args` 整体退役（其 `validate` / `error-lines` / `format-errors` 公共 API 一并删）。
  参数校验的唯一入口一直是 `tool/invoke`，外部没有必须依赖的理由；
- 0.x 的「有 `:args-schema` 就跳过 JSON Schema 校验」的双轨逻辑消失（**Malli 单引擎**）。

### 6.2 兼容层与墓碑

- 公共 API 删除走 1.0 的破坏性变更公告 + `docs/README.md` 墓碑条目；
- `tool-args` 若有存量调用方，1.0 首发提供**一个版本**的兼容 shim
  （内部转调新引擎），1.1 移除——取决于 1.0 发布时的存量反馈。

### 6.3 `tool-args` 的 JSON Schema 输入面

`tool-args/validate` 接受**任意** JSON Schema（含字符串键的 MCP 形状），
而 `params→Malli` 只服务我们自己的声明。两者输入面不同，**不能简单替换**——
这正是 §5.2 那座桥存在的原因（外来 JSON Schema 的编译入口 = 桥）。

### 6.4 迁移指南必须点名

1. 工具体里对已声明 `:int` / `:number` 参数的**防御性解析**（`parse-long` / `Integer/parseInt`）
   ——边界强转后参数已是数值，这些代码会抛异常；
2. 依赖「模型可以传字符串」的工具（参数声明为 `:string` 但实际期望数字）——需改声明；
3. 直接调用 `im.ttalk.agent.tool-args` 的外部代码——改用 `tool/invoke` 的校验结果或迁移到桥。

---

## 7. 风险登记

| # | 风险 | 后果 | 缓解 |
|---|---|---|---|
| R-1 | 强转改变工具体收到的值 | 防御性解析的工具体抛异常 | §6.4 迁移指南 + 差分测试矩阵 |
| R-2 | 强转规则歧义（`"3.0"`→`:int`？`:number` 统一 double？） | 行为不可预期 | coercion 表写死 + 差分测试逐条钉住 |
| R-3 | 生成器与 JSON Schema 投影漂移 | 两套约束不一致 | 同一 `parsed-params` 双投影 + 往返测试 |
| R-4 | 嵌套不做深转 | 嵌套里的 `"3"` 仍会让工具体炸 | ✅ 已解决（2026-12-15，TS-09：强转挂在 schema 上，嵌套也转） |
| R-5 | dialect 变换静默改语义 | 模型收到的约束与作者意图不符 | open object 等情况**报错**而非尽量转 |
| R-6 | MCP schema 恶意/畸形 | DoS 或误拒 | 节点预算 + 深度上限 + fail-open |
| R-7 | 旧校验器删除引入回归 | 工具行为变化 | 差分测试（旧 vs 新 verdict 矩阵）后再删 |

---

## 8. 否决记录

- **V-1 自造 Malli-like（DSL + validator + parser + emitter）**：约 1000 行自研，替换 200 行
  + 一个 95KB、零传递依赖的库；OpenAI Agents Python 自己都不自造（用宿主生态 Pydantic）。
  **否决**。
- **V-2 JSON Schema → 自造 DSL 的双向转换**：JSON Schema 的方言是无底洞，转换必有损；
  Malli 十年都不做这个方向。**否决**，改为「JSON→JSON 方言归一化」+「JSON→Malli 的 fail-open 桥」。
- **V-3 keep-raw 宽容（0.x 现状）**：让 `:int` 参数在 body 里可能是字符串，类型声明成了谎言；
  且需要为每个类型手写「宽容类型 + 边界」两份定义（边界与宽容的复合会出真 bug，见 L-1）。
  1.0 改为边界强转。**否决**（0.x 保留，1.0 改）。
- **V-4 按 provider 交集子集出 schema**：交集窄到只剩基本形状，丢掉 `minimum`/`pattern` 等
  高价值约束。**否决**，改为 dialect profile。
- **V-5 用 Malli 生成的 JSON Schema 做 wire schema**：`:and` → `allOf` 嵌套、子约束类型被
  推断成 `number`、description 退化成属性——与 LLM 工具调用习惯相悖（description 是最大杠杆）。
  **否决**，wire 投影继续手写（已是保序扁平形状）。

---

## 9. 教训

- **L-1**：宽容类型与数值边界不能分开表达。`[:orn :int 数字字符串]` 能过，
  但 `[:>= 1]` 会拿字符串比数字而误判——**边界必须作用在「解析后的值」上**，
  两者必须由同一个生成器成对产出。
- **L-2**：schema 是 wire 契约，**描述文字是模型唯一的使用说明**（jsonic 指南：50~200 字符是甜区，
  是最大的准确率杠杆）。任何「让描述退化成属性」的方案都是在削弱 LLM 侧的效果。
- **L-3**：第三方 schema 不可信。OpenAI 的 strict 转换器用节点预算 + 深度上限专门防它，
  我们的桥要照抄——**这不是过度设计，是外部输入的基本卫生**。

---

## 10. 里程碑与任务

| 任务 | 内容 | 状态 |
|---|---|---|
| [`TS-01`](../tasks/TS-01.md) | params→Malli 生成器 + coercion 表 + 统一 formatter + `:args-schema` 合成 | ✅ 已完成 |
| [`TS-02`](../tasks/TS-02.md) | 默认路径切到 Malli 单引擎 + 差分测试 + `tool-args` 退役 | ✅ 已完成 |
| [`TS-03`](../tasks/TS-03.md) | dialect 模块（`:default`/`:openai-strict`/`:gemini`）+ 加固清单 | ✅ 已完成 |
| [`TS-04`](../tasks/TS-04.md) | fail-open 桥 + 内联/MCP 工具校验挂点 | ✅ 已完成 |
| [`TS-05`](../tasks/TS-05.md)～[`TS-08`](../tasks/TS-08.md) | 对齐 provider 文档：provider 感知的 strict、`:anthropic-strict`、`:openai-strict` 补全、工具名（见 [`designs/tool-schema-wire.md`](../designs/tool-schema-wire.md)） | ✅ 已完成 |
| [`TS-09`](../tasks/TS-09.md)～[`TS-13`](../tasks/TS-13.md) | 回到 Clojure / Malli 自身的机制：强转挂在 schema 上（嵌套也转，R-4 解决）、约束用 Malli 内建 schema、`:problems`、数值塔、按类型可扩展的强转（见 [`designs/tool-schema-idiomatic.md`](../designs/tool-schema-idiomatic.md)） | ✅ 已完成 |
