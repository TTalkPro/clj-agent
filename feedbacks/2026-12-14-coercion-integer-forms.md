# 参数强转：integer 字段的 "3.0" / "1e3" / 大数

> 报的人：外部用户对 beamai 强转的提问（2026-12-14），同一套强转规则在 clj-agent 复核
> 严重度：🟡 不报错——`"9007199254740993.0"` 悄悄偏 1；`"1e3"` 误拒；`"1d"` / `"0x1p3"` 被当成数字
> 状态：✅ 已修（1.1.0）；beamai 同步修（beamai feedbacks/2026-12-14-coercion-atoms-and-integer-forms.md）

## 症状（修复前）

- `coerce-int`：带 `.` 的串走 `Double/parseDouble` 再转 long ⇒ `"9007199254740993.0"` → 9007199254740992；`"1e3"` 走 `Long/parseLong` 失败 ⇒ 拒绝。
- `coerce-number`：直接 `Double/parseDouble` ⇒ 收 Java 特有写法 `"1d"`（→ 1.0）、`"0x1p3"`（→ 8.0）。
- 整数值的 double（如 1e17）超过 2^53 也照收，值可能已在 JSON 解码时丢精度。
- keyword：Clojure 的 keyword 驻留表是弱引用，未用的 keyword 可回收，不同于 BEAM atom，不构成同类风险。

## 修复（`modules/clj-agent-core/src/im/ttalk/agent/tool_schema.clj`）

- 数字串先过 `number-re`（`[+-]?\d+(\.\d+)?([eE][+-]?\d+)?`，去首尾空白），去空白后 ≤ 400 字符、|指数| ≤ 400；
- `:int`：数字串用 BigDecimal 精确判断（`stripTrailingZeros` 后 scale > 0 ⇒ 拒；位数超 19 ⇒「超出 64 位整数范围」，不去算巨大的数）；
  浮点只收 |x| ≤ 2^53 的整数值；
- `:number`：过 `number-re` 后 `Double/parseDouble`（一次正确舍入），溢出拒绝；
- 错误行：`应为整数` / `超出 64 位整数范围` / `超出可精确表示的整数范围（±2^53），请直接给整数` / `数字过长` / `指数超出范围` / `超出浮点数范围`。
- 测试：`tool-schema-test/int-coercion-exact-decimal`、`number-coercion-exponent`；`coerce-int-overflow-does-not-throw` 里浮点 1e20 改报 2^53 那一条。
