# 工具参数校验：回到 Clojure / Malli 自身的机制（TS-09～TS-13）

> 前序：[docs/tool-schema-design.md](../docs/tool-schema-design.md)（1.0）、[designs/tool-schema-wire.md](tool-schema-wire.md)（TS-05～08）、
> [feedbacks/2026-12-14-coercion-integer-forms.md](../feedbacks/2026-12-14-coercion-integer-forms.md)（数字强转规则表）
> 状态：✅ 已落地（2026-12-15，TS-09～TS-13 全部完成；已随 1.1.0 定版提交）。设计已定于同日（用户定按建议五项全做、嵌套也强转）。
> 落地时的偏差：强转用 `m/decoder` + validator + explainer（不是 `m/coercer`——补默认值夹在 decode 与校验之间）；
> 外来 schema 的 integer / number 节点仍是谓词（要收 BigInteger / `3.0`），边界用 `[:>=]` / `[:<=]`；
> 同一路径有类型错时不再报该路径上的约束（原来只有数值边界如此，现在 pattern / 枚举 / 长度一致）。

## 0. 起因

1.0 用了 Malli，但不少地方是按 Java / Erlang 的思路写的：强转是 schema 之外手写的一层、返回 `[:ok x]` / `[:err r]` 元组、
只转顶层（R-4）；约束全是不透明的 `:fn` 闭包；错误只有中文字符串；数值靠 `Long/parseLong` / `Double/parseDouble` /
`(BigDecimal. s)` interop，不认 Clojure 自己的数值塔。本轮把这些换成 Clojure / Malli 本身的机制，**行为规则表不变**
（数字串正则闸、精确十进制、2^53、400 字符 / 指数上限），唯一有意的行为变化是**嵌套也强转**。

## 1. 不变量（新增 / 收紧）

- **I-7 强转跟着 schema 走**：强转规则挂在生成的 Malli schema 上（`:decode/tool`），由 `m/coercer`（或等价的
  `m/decoder` + validator + explainer，加载期编译一次）执行；schema 之外不再有第二份强转逻辑。
- **I-8 错误先是数据**：校验 / 强转失败产出 `:problems`（数据），字符串行由它派生，二者一一对应。
- 原 I-1～I-6 照旧；规则表（feedbacks/2026-12-14-coercion-integer-forms.md）照旧。

## 2. TS-09 强转改成 Malli transformer（嵌套也强转）

- 新的命名 transformer：`(mt/transformer {:name :tool})`；生成器给每个类型节点挂 `:decode/tool`：
  - `:int` 节点：字符串 → 精确十进制整数（规则表）；浮点 → |x| ≤ 2^53 的整数值；Clojure BigInt 在 long 内 → long；
    Ratio 整数值 → long；BigDecimal 精确判断；**解析不了就原样返回**（Malli 惯例），交给 schema 报类型错。
  - `:number` 节点：过正则闸的字符串 → double；其余数字 → double。
  - `:boolean` 节点：`"true"` / `"false"`（不分大小写、去空白）。
  - `:string` / `:array` / `:object`：不转（嵌套由 `:map` / `:sequential` 自然递归）。
- 顶层与**嵌套**都强转（R-4 消失）：`{:items {:type "integer"}}` 里的 `"3"` 转成 3。外来 JSON Schema（MCP / 内联）
  **仍只校验不强转**（I-4 fail-open，`json-schema->malli` 生成的 schema 不挂 decoder）。
- nil：可选属性给 nil ≙ 没给（顶层丢掉再补 default，嵌套保持 1.0 已有的 `strip-optional-nils` 语义）——做成 transformer
  的一部分或保留现有步骤，择清晰者。
- 作者 `:args-schema` 可自带 `:decode/tool`（与生成 schema `[:and]` 合成时一并生效）；文档写明。
- 失败原因（超长、指数越界、超过 2^53、超出 64 位、浮点溢出）：用 schema 上的 `:error/fn`（按值判断）给出与现在
  **逐字相同**的中文文案；`(m/explain …)` 的 `:type` 用命名空间关键字区分（见 §4）。
- `coerce-args` 公开函数保留（签名与返回形状不变），内部改为调用新路径；`[:ok x]` / `[:err r]` 元组删除。

## 3. TS-10 约束用 Malli 内建带属性的 schema

- `minimum` / `maximum` ⇒ `[:int {:min :max}]` / `[:double {:min :max}]`；`exclusiveMinimum` / `exclusiveMaximum` ⇒ `[:> n]` / `[:< n]`
  （在类型 schema 之后 `[:and type …]`，类型错时不再触发比较——确认 Malli 0.18 `:and` 的行为，必要时用带类型守卫的形式）；
  `minLength` / `maxLength` ⇒ `[:string {:min :max}]`；`minItems` / `maxItems` ⇒ `[:sequential {:min :max} …]`；
  `pattern` ⇒ `[:re …]`；字符串 / 布尔 `enum` ⇒ `[:enum …]`。
- 只有 Malli 表达不了的才留 `:fn`：数值等价枚举（`1` = `1.0`）、draft-4 布尔 exclusive（转换成上面形式即可的就不留）、
  畸形约束值的 fail-open 忽略（在生成期就丢掉，不生成 schema）。
- 错误文案：生成器给这些 schema 挂 `:error/message`（或 `:error/fn`），保持与现在**逐字相同**（「应 ≥ 1」「长度应 ≤ 20」…）。
- 收益：schema 可内省、`malli.json-schema/transform` 可导出（加一个往返测试：生成 schema → JSON Schema 关键字与声明一致）。

## 4. TS-11 错误先是数据

- 校验结果（`tool/invoke` 失败结果、`malli-args-check`、`chat-client` 内联工具校验）新增 `:problems`：
  `[{:path [:opts :tags 0] :in-str "opts.tags[0]" :type <kw> :value <原值，截断规则同现在> :message "…"}]`，
  `:errors`（字符串行）由 `:problems` 派生——**形状与文案不变**，只增不减。
- `:type` 用命名空间关键字：`:im.ttalk.agent.tool/missing-key`、`…/extra-key`、`…/type`、`…/too-long`、`…/exp-range`、
  `…/unsafe-float`、`…/overflow`、`…/out-of-range`、`…/constraint`（Malli 内建约束）、`…/author`（作者 schema）。
- 需要抛出的地方（如有）用 `ex-info`，ex-data `{:type :im.ttalk.agent/invalid-tool-args :tool <name> :problems […]}`。
- 文档：README / docs/en/api/core.md 写明 `:problems` 的形状。

## 5. TS-12 数值用 Clojure 自己的函数与数值塔

- interop 换 Clojure 函数：`parse-long`、`parse-double`（过正则闸之后）、`bigdec`、`abs`、`NaN?`、`infinite?`、`int?` /
  `integer?` / `ratio?` / `decimal?`（项目 Clojure 1.12.6）。
- 认 Clojure 数值塔（EDN / REPL / 宿主直接调用会出现）：BigInt（`N`）在 long 内转 long、超出报「超出 64 位整数范围」；
  Ratio 只收整数值（`4/2` → 2，`1/2` 拒）；BigDecimal（`M`）精确判断（`3.0M` → 3，`2.5M` 拒）；`:number` 收它们并转 double。
- 规则表其余不变（2^53、400 字符、|指数| ≤ 400、正则闸）。

## 6. TS-13 强转按类型可扩展

- `(defmulti decode-tool-value (fn [kind _value] kind))`（或公开的 transformer 表 + 注册函数，择简单者），内置
  `:int` / `:number` / `:boolean`；宿主可为自定义声明类型注册（例：`:uuid` → `parse-uuid`、`:inst` → `parse` ISO 8601）。
- deftool 声明里出现未知类型时：wire 投影与校验的现有行为不变（不猜）；有注册的 decoder 才强转。
- 测试：在测试里注册 `:uuid`，声明参数 `[id :uuid "…"]`，字符串被转成 `java.util.UUID`（wire 侧类型按现有映射，不在本轮扩展）。

## 7. 验收

- 规则表全部旧测试**原样通过**（文案逐字相同）；`single-engine-verdict-matrix` 等 1.0 的契约测试通过；
- 嵌套强转：`{:items {:type "integer"}}` 里的 `"3"`、嵌套对象里的 `"true"` 被转；外来 schema 仍不转；
- `:problems` 与 `:errors` 一一对应；各 `:type` 至少一条测试；
- 数值塔：`3N` `(bigint 1e30)` `4/2` `1/2` `3.0M` `2.5M` 各一条；
- `malli.json-schema` 往返测试；自定义 decoder 测试；
- 门禁：`bb test`（13 模块）、`bb check-docs`、`clojure -M:test:copilotkit --focus :examples`。
