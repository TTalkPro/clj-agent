# return-direct 不看工具成败就收尾 —— 结果工具被「打回」时，打回那句话成了最终答案

- 来自：Keelson（替锦书转报；锦书 K-08c `submit_rewrite` 在 C# 版撞过，Keelson 旧反馈 `feedbacks/2026-10-09-return-direct-on-failure.md`），对着 clj-agent **1.1.2**（`721e587`）
- 严重度：🔴 不报错，打回 / 报错原文被当成答案交给调用方
- 日期：2026-12-16

## 症状

声明了 `{:return-direct true}` 的工具，**只要被调到**，这一轮就以 `:completed` + `:return-direct true` 收尾 ——
不管它是成功交卷、抛了异常、参数校验没过，还是回了一句「请重做」。模型没有下一轮可以改：

```
A 抛异常 + :return-direct      status=:completed return-direct=true llm-calls=1
    最终答案="错误: rewritten 只有 1 字，请重新提交完整的整段改写"
D 参数校验不过 + :return-direct  status=:completed return-direct=true llm-calls=1
    最终答案="错误: 参数校验失败（1 处）：\n- 缺少必需参数: rewritten\n请按工具的参数 schema（含 :args-schema）修正后重试。"
B 业务失败 + :return-direct    status=:completed return-direct=true llm-calls=1
    最终答案="{\"error\":\"rewritten 只有 1 字，请重新提交完整的整段改写\"}"
```

D 最刺眼：库自己写的「请……修正后重试」被直接交给了宿主当最终答案，没人能重试。

## 位置

- `modules/clj-agent-client/src/im/ttalk/agent/react.clj:203`–`:209` `return-direct-batch?`：只判
  `(every? #(registry/return-direct-tool? chat-client (:name %)) calls)` —— **看的是工具声明，不是这一批的结果**。
- 同文件 `:1011`–`:1017`：批后 `cond` 里据此直接 `{:status :completed :response (direct-response messages) … :return-direct true}`。
  同一个 `cond` 手里明明有 `errors`（`:979` 解构出来、`:987`/`:991` 也在用），return-direct 这一支没看。
- `invoke-one`（`:127` 起）把异常折成 `{:value "错误: …" :error {…}}`，所以 A、D 两种在 `errors` 里是有记录的；
  B（工具正常返回、内容是业务失败）库无从知道，需要工具或宿主给判据。
- 文档：`docs/advisor-alignment-design.md` §1.1 与 `im.ttalk.agent.tool` 的 ns 文档都只写「结果即最终答案」，没提失败时怎样。

## 怎么撞上的（最小复现，已在 .13 实跑）

假模型：第 1 次交短稿，被打回后第 2 次交全稿。return-direct 时模型只被调了 1 次，第 2 次永远不会发生。

```clojure
;; deps: im.ttalk/clj-agent-client 1.1.2（这里用 {:local/root ".../clj-agent/modules/clj-agent-client"}）
(ns repro
  (:require [im.ttalk.agent.chat-client :as chat-client]
            [im.ttalk.agent.context :as ctx]
            [im.ttalk.agent.memory :as memory]
            [im.ttalk.agent.filter.memory :as ma]
            [im.ttalk.agent.model.response :as response]
            [im.ttalk.agent.react :as react]
            [im.ttalk.agent.tool :refer [deftool]]))

(def selection "原选段——这里假装它有四百多字")

(deftool submit-throw "提交整段改写（失败抛异常）"
  [[rewritten :string "整段改写"]]
  {:return-direct true}
  (if (< (count rewritten) (count selection))
    (throw (ex-info (str "rewritten 只有 " (count rewritten) " 字，请重新提交完整的整段改写") {}))
    rewritten))

(deftool submit-business "提交整段改写（失败回业务错误）"
  [[rewritten :string "整段改写"]]
  {:return-direct true}
  (if (< (count rewritten) (count selection))
    (str "{\"error\":\"rewritten 只有 " (count rewritten) " 字，请重新提交完整的整段改写\"}")
    rewritten))

(defn model [tool-name calls]
  {:chat-fn (fn [_ _]
              (case (int (swap! calls inc))
                1 (response/make-response :text nil :tool-calls [{:id "c1" :name tool-name :args {:rewritten "短"}}])
                2 (response/make-response :text nil :tool-calls [{:id "c2" :name tool-name :args {:rewritten (str selection "（改）")}}])
                (response/make-response :text "（模型又被问了一次）")))})

(defn run [label tool-var]
  (let [calls (atom 0)
        store (memory/in-memory-store)
        k (chat-client/build-chat-client {:chat-model (model (name (:name (meta tool-var))) calls)
                                          :tools [tool-var]
                                          :filters [(ma/memory-filter store)]})
        r (react/invoke k store [{:role :user :content "把选段整段改写"}]
                        {:context (ctx/with-conversation-id (ctx/create) (str "c-" label))})]
    (println label (:status r) (:return-direct r) @calls (pr-str (response/response-text (:response r))))))

(run "A" #'submit-throw)
(run "B" #'submit-business)
```

结果见上「症状」（另加了一例 D：`:args {}`，必填参数缺失，同样 1 次就收尾）。

**对照（现有能用的路）**：不标 `:return-direct`，成功时经 `:writes` 写 `:loop/stop`（`react.clj:1004` 那一支，`stop-result` 拿 `:reason` 当答案）：

```clojure
(deftool submit-stop "提交整段改写（成功才停回合）"
  [[rewritten :string "整段改写"]]
  (if (< (count rewritten) (count selection))
    (throw (ex-info "……请重新提交完整的整段改写" {}))
    {:result rewritten :writes {:loop/stop {:reason rewritten :by :submit}}}))
;; ⇒ C status=:completed stopped-by=:submit llm-calls=2，最终答案 = 第 2 次交的全稿
```

失败的调用没有 `:writes`（「失败/超时/拒绝的调用 writes 不生效」），所以这条路天然「交卷被打回不算交卷」。
但 `:loop/stop` 在 `context/framework-keys` 里登记为框架自己的键，工具文档里没说工具可以写它 —— 宿主不会想到走这条路，
而 `:return-direct` 的名字会把人引向那条不看成败的路。

## 影响面

- 谁会撞：所有「交卷即结束 + 交卷前自校验」的结果工具（锦书的 `submit_rewrite`、各种 `submit_*` / `final_answer` 类工具）。
  锦书 C# 版的事故形态：选区改写把那段错误 JSON 当改写结果推给前端，作者点「应用」就把选段换成了一段 JSON；
  而那个自校验正是防「整段被一句话顶掉」的唯一硬闸。JVM 版锦书若有同类工具会原样重现。
- 参数校验不过（D）也会这样收尾：模型拼错一次参数，这一轮就交出一段「请修正后重试」。
- `filter.tool-guard` 的「同一失败重复 N 次才停回合」在这里也没机会生效 —— 第一次失败就结束了。
- 按代码推断（未实测）：gate 拒绝（`:rejected?`）的 return-direct 调用也会把拒绝文案当答案收尾。
- **报不报错**：不报。`:status :completed`，调用方只能自己去嗅最终文本像不像错误（锦书 C# 时代的绕法正是这样：看到
  `ReturnDirect` 且文本是带 `error` 的 JSON ⇒ 拿历史再跑一趟，至多 3 轮）。

## 建议（下游不替仓主拍板）

1. **缺省改成「出错的不算交卷」**：`return-direct-batch?` 再要求本批 `errors` 为空（或至少：出错的那几件不计入 allMatch）——
   有任何一件 `:error` / `:rejected?` ⇒ 照常回灌，让模型看到报错再来一轮。A、D 两类由此修好，不需要宿主做任何事。
   这与「`env-pause` 优先于 return-direct」是同一个方向：失败先于交卷。
2. **给业务失败一个判据**（B 类）：Keelson C# 时代的做法（A-15，`ReturnDirectWhen`）是加一个 `(fn [call result] …)` 钩子。
   放在 clj-agent 里可以是 deftool 选项 `{:return-direct (fn [value] …)}`（真值才收尾），或 chat-client 设置
   `:return-direct-when (fn [tc value error] …)`，缺省 `(nil? error)` 即第 1 条。
3. **文档点名另一条路**：deftool 的 ns 文档与 `docs/advisor-alignment-design.md` §1.1 写清「return-direct 不看成败（或修后：只看有没有出错）；
   要按业务成败决定收不收尾 ⇒ 别标 `:return-direct`，成功时写 `:loop/stop`」，最好给个具名帮手（如 `(tool/end-turn r)` ⇒
   `{:result r :writes {:loop/stop {:reason r :by :tool}}}`），免得宿主去碰登记为框架内部的键。
