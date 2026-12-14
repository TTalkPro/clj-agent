(ns im.ttalk.agent.subagent.delegate
  "子 Agent 委派工具构建器（对标 beamai_agent_delegate）

   提供三类入口：

   1. **同步单委派** `delegate-tool`：spawn→await→drop，同步拿结果。
   2. **同步并发 fan-out** `fanout-tool`：tasks 列表，并发启动多个子 agent，汇总。
   3. **异步管理工具集** `management-tools`：spawn/list/result/kill/restart，供 LLM 跨轮自管。

   每个函数返回**内联工具 map**（含 :handler），可直接放入 :tools 列表。

   三类入口的 config 都认一个可选的 `:observer`——**协议无关的观察挂点**，
   原样透进 `manager/spawn!` 的 spec（契约见 `manager` 的 ns docstring）。
   AG-UI 那侧用它把委派期间的 token / 工具调用归属到一条 lane
   （docs/subagent-event-attribution-design.md）；不传就是今天的行为，逐字不变。

   使用示例：
   (def research-tool
     (delegate-tool {:name \"deep_research\"
                     :subagent-fn (fn [_ _] {:provider p :model \"gpt-4o\"})
                     :timeout 120000}))
   (create-agent {:tools [#'my-tool research-tool] ...})"
  (:require [im.ttalk.agent.memory :as memory]
            [im.ttalk.agent.model.message :as msg]
            [im.ttalk.agent.parallel :as par]
            [im.ttalk.agent.subagent.manager :as mgr]
            [im.ttalk.agent.tool :as tool]
            [clojure.string]))

(set! *warn-on-reflection* true)

;;; ============================================================
;;; 内部辅助
;;; ============================================================

(declare delegate-run)

(defn- get-arg [args k]
  (or (get args (keyword k)) (get args (name k)) ""))

(defn- compose-prompt
  "拼接 [seed, background, task]，跳过空/nil 串。"
  [seed background task]
  (->> [seed background task]
       (remove #(or (nil? %) (clojure.string/blank? (str %))))
       (clojure.string/join "\n\n")))

(defn- safe-result-str [outcome]
  (cond
    (contains? outcome :ok)    (str (:ok outcome))
    (contains? outcome :error) (str "子 Agent 失败: " (pr-str (:error outcome)))
    :else                      (str "未知结果: " (pr-str outcome))))

(defn- suspended!
  "子 agent 挂起在等人 → **把暂停往上冒**，别当成结果也别当成失败。

   靠 `ex-data` 的 `:error-class`（`model.error/classify-exception` 明写的
   「工具作者标注，最高优先级」那个口子）把它分类成 `:subagent-suspended`，
   react 的屏障据此走 `subagent-pause`——与环境类错误暂停是同一处接缝、不同分支。

   ⛔ **不能借 `:environment` 那条路**：那条的 `:pause-reason` 会写成「环境类
   错误」，而这压根不是错误。那个串会经 `RUN_FINISHED.outcome.interrupts[].reason`
   到用户眼前。"
  [spawn-id outcome]
  (throw (ex-info (or (get-in outcome [:suspended :reason]) "子 agent 等待人工答复")
                  {:error-class :subagent-suspended
                   :spawn-id spawn-id
                   :pending-tool (get-in outcome [:suspended :pending-tool])})))

(defn- run-sync
  "spawn → await → drop，超时则 kill。返回结果字符串。

   **R6: try/finally 保 kill!/drop!**——await! 的底层 deref（CountDownLatch.await）
   被引擎超时 interrupt 时抛 InterruptedException，若无 finally 则 kill!/drop!
   跳过、子 agent 泄漏且继续烧 token。

   **挂起是第三条出路**：既不返回结果也不算失败，而是抛一个分类过的异常让
   父循环在屏障处暂停（见 `suspended!`）。这时**不能 drop**——注册表条目里存着
   等人答复的那个 agent 实例，摘了就没法 resume。"
  [spec timeout-ms]
  (let [spawn-id (:ok (mgr/spawn! spec))
        ;; **凭手里的 outcome 判，不查注册表状态**：`await!` 在 worker `deliver`
        ;; 那一刻就返回，而把状态标成 `:suspended` 的 `finish!` 在它之后一步——
        ;; 查注册表会读到还没更新的 `:running`，于是把条目当场摘掉，resume 再也
        ;; 找不到那个 agent（实测撞到过：第二段变成重开一个新子 agent）。
        suspended? (volatile! false)]
    (try
      (let [outcome (mgr/await! spawn-id timeout-ms)]
        (when (= {:error :timeout} outcome) (mgr/kill! spawn-id))
        (when (:suspended outcome)
          (vreset! suspended? true)
          (suspended! spawn-id outcome))
        (safe-result-str outcome))
      (finally
        ;; **挂起的不摘**：条目里存着等人答复的 agent 实例（`mgr/resume!` 要用）。
        ;; 其余情况照旧摘干净——R6 那条「子 agent 泄漏且继续烧 token」还管着。
        (when-not @suspended? (mgr/drop! spawn-id))))))

(defn- resume-sync
  "对着一个**已挂起**的子 agent 续跑（父那边收到人的答复之后）。

   与 `run-sync` 的分工：那个负责「起一个新的」，这个负责「把停着的那个接上」。
   续跑之后还可能再次挂起（一轮里连着两个敏感工具），所以三条出路与首段一样。"
  [spawn-id {:keys [decision payload observer]}]
  (let [suspended? (volatile! false)]                 ;; 同 `run-sync`：不查注册表
    (try
      (let [outcome (mgr/resume! spawn-id decision payload observer)]
        (when (:suspended outcome)
          (vreset! suspended? true)
          (suspended! spawn-id outcome))
        (safe-result-str outcome))
      (finally
        (when-not @suspended? (mgr/drop! spawn-id))))))

(defn- resume-target
  "本次 tool-call 是不是在续跑一个挂起的子 agent？是就返回那个 spawn-id。

   `:subagent/resume` 由 `react/resume-subagent` 钉进 ToolContext（框架件，
   见 `ctx/framework-keys`），形如
   `{:decision d :payload p :observer o :by-call {tool-call-id spawn-id}}`。
   按 **tool-call id** 对号入座：同一批里几个委派并发挂起时，猜不得。"
  [ctx]
  (when-let [r (get ctx :subagent/resume)]
    (get (:by-call r) (get ctx :tool/call-id))))

(defn- deadline-ms [timeout-ms]
  (when timeout-ms (+ (System/currentTimeMillis) timeout-ms)))

(defn- remaining-ms [deadline]
  (when deadline (max 0 (- deadline (System/currentTimeMillis)))))

;;; ============================================================
;;; 上下文传递（SA-07，对标 Spring AI Agent 的 ISOLATED / FORKED / DELEGATED）
;;; ============================================================

(defn without-dangling
  "去掉父历史里**还没有结果**的 assistant(tool_calls)——那正是发起这次委派的那条，
   子 agent 看到一个悬空调用只会困惑（provider 也会拒）。"
  [msgs]
  (let [paired (into #{} (keep :tool-call-id) msgs)]
    (into [] (remove (fn [m] (and (= :assistant (:role m))
                                  (seq (:tool-calls m))
                                  (some #(not (paired (:id %))) (:tool-calls m)))))
          msgs)))

(defn- parent-history [config ctx]
  (let [store (:parent-memory config)
        cid (get ctx :conversation-id)]
    (if (and store cid) (without-dangling (memory/mem-get store cid)) [])))

(defn- with-context-mode
  "按 `:context-mode` 给子 agent 配记忆：
   - `:isolated`（缺省）：空白开始（manager 的缺省 `:memory false`）；
   - `:forked` / `:delegated`：从父历史的**副本**开始（要 `:parent-memory`），子 agent 的过程不回写父历史。
     clj-agent 里两者等价——委派本来就是父的一次工具调用，「请求」与「最终答案」以
     tool_call / 工具结果的形式进父历史，正是 Spring DELEGATED 回写的那两样；
   - `(fn [parent-msgs args ctx] -> 种子消息)`：自定义（parent-msgs 同 :forked，没配 :parent-memory 时为 []）。"
  [subagent-config config args ctx]
  (let [mode (or (:context-mode config) :isolated)]
    (if (= :isolated mode)
      subagent-config
      (let [parent (parent-history config ctx)
            seed (cond
                   (fn? mode) (vec (mode parent args ctx))
                   (#{:forked :delegated} mode) parent
                   :else (throw (ex-info (str "未知的 :context-mode " mode) {:mode mode})))
            sid (str "sub-" (java.util.UUID/randomUUID))
            store (memory/in-memory-store)]
        (when (seq seed) (memory/mem-add store sid (mapv msg/normalize seed)))
        (assoc subagent-config :memory store :conversation-id sid)))))

;;; ============================================================
;;; 公开 API
;;; ============================================================

(defn delegate-tool
  "构建单委派工具（同步：spawn→await→drop）。

   config 键：
   - :name         工具名（必需）
   - :description  工具描述（可选）
   - :subagent-fn  (fn [args ctx] -> subagent-config)（必需）
   - :seed-fn      (fn [args ctx] -> prompt-prefix)（可选）
   - :result-fn    (fn [chat-result] -> string)（可选，默认取 :text）
   - :timeout      超时毫秒（可选，默认 60000）
   - :observer     观察者工厂（可选，见 ns docstring）
   - :subagent-name 给观察者看的子 agent 名（可选，缺省取工具名）
   - :context-mode  `:isolated`（缺省）| `:forked` | `:delegated` | `(fn [parent-msgs args ctx] -> 种子消息)`，
                    见 `with-context-mode`（SA-07）
   - :parent-memory 父 agent 的 ChatMemory（`:forked` / `:delegated` 要它，按 ToolContext 的
                    `:conversation-id` 读父历史）

   返回内联工具 map，可放入 :tools 列表。"
  [config]
  (let [subagent-fn (:subagent-fn config)
        seed-fn     (or (:seed-fn config) (constantly ""))
        result-fn   (or (:result-fn config) :text)
        timeout     (or (:timeout config) 60000)]
    {:name        (tool/sanitize-name (:name config))  ;; 外来名：清洗（TS-08），原名记在 :original-name
     :original-name (:name config)
     :description (or (:description config)
                      "将子任务委派给独立子 Agent 执行。")
     :timeout     timeout  ;; R6: 写进 inline map → 工具声明恒优先，引擎缺省砍不掉它
     :input_schema {:type       "object"
                    :properties {:task    {:type "string" :description "委派给子 Agent 的任务描述。"}
                                 :context {:type "string" :description "子任务的背景信息（可选）。"}}
                    :required   ["task"]}
     :handler     (fn [args ctx]
                    ;; **续跑优先**：父在屏障处暂停、人答复之后，`react/resume-subagent`
                    ;; 会把 `{tool-call-id → spawn-id}` 与决定放进 ToolContext 再重跑
                    ;; 这一批。认出来就接上停着的那个，而不是重开一个新的
                    ;; ——重开等于把人刚才的答复扔了、token 重烧一遍。
                    (if-let [sid (resume-target ctx)]
                      (resume-sync sid (get ctx :subagent/resume))
                      (delegate-run config subagent-fn seed-fn result-fn timeout args ctx)))}))

(defn- delegate-run
  "首段：拼 prompt、spawn、await（`delegate-tool` 的 handler 抽出来，好让
   续跑那条路读起来是并列的两支）。"
  [config subagent-fn seed-fn result-fn timeout args ctx]
  (let [subagent-config (with-context-mode (subagent-fn args ctx) config args ctx)
        seed       (seed-fn args ctx)
        background (get-arg args :context)
        task       (get-arg args :task)
        prompt     (compose-prompt seed background task)
        spec       {:subagent-config subagent-config
                    :prompt          prompt
                    :result-fn       result-fn
                    :owner           (get ctx :conversation-id)
                    :observer        (or (:observer config)
                                         ;; 嵌套：父 lane 的观察者把子工厂钉在
                                         ;; ToolContext 上（`manager/do-run`）。
                                         ;; 工具声明里显式给的优先
                                         (get ctx :subagent/observer))
                    :subagent-name   (or (:subagent-name config)
                                         (:name config))
                    ;; 给观察者的是**原始 task**，不是拼好的 prompt
                    ;; ——prompt 里还有 seed 与背景，动辄几 KB，
                    ;; 塞进 SUBAGENT_STARTED.description 没人读得下去
                    :task            task
                    ;; 本次委派是哪个 tool-call 发起的。同一批里几个委派工具
                    ;; 并发时，这是唯一能把 lane 挂回正确那张工具卡片的依据
                    :parent-tool-call-id (get ctx :tool/call-id)}]
    (run-sync spec timeout)))

(defn- fanout-select
  "按选取策略收 fan-out（SA-07）：每路一个分支等自己的子 agent；策略收的时候没结束的 kill 掉。
   `:timeout` 作总死线叠在策略上。所有 spawn-id 最后都 drop。"
  [tasks spawn-ids policy timeout]
  (try
    (let [branch (fn [sid]
                   (fn []
                     (let [o (mgr/await! sid timeout)]
                       (if (contains? o :ok)
                         (str (:ok o))
                         (throw (ex-info (safe-result-str o) {:outcome o}))))))
          {:keys [values status errors satisfied?]}
          (par/run-parallel (mapv branch spawn-ids) (par/with-timeout policy timeout)
                            :on-cancel (fn [i] (mgr/kill! (spawn-ids i))))
          entries (map-indexed
                   (fn [i task]
                     (str "任务: " task "\n结果: "
                          (case (status i)
                            :selected (values i)
                            :failed (.getMessage ^Throwable (errors i))
                            :succeeded "（已完成，未采用）"
                            :cancelled "（未采用，已取消）")))
                   tasks)]
      (str (when-not satisfied? "（选取策略的要求没有达到，以下是已有结果）\n\n")
           (clojure.string/join "\n\n---\n\n" entries)))
    (finally
      (doseq [sid spawn-ids] (mgr/drop! sid)))))

(defn fanout-tool
  "构建并发 fan-out 委派工具。

   LLM 传入 tasks 列表，每个任务独立 spawn 子 agent 并发执行，汇总所有结果。
   config 键同 delegate-tool，另加：
   - :select  选取策略（`im.ttalk.agent.parallel` 的 `first-n` / `first-matching` / `at-least` /
              `succeeded-within` / `all`，SA-07）。给了就按策略收：没采用的子 agent 当场 kill，
              结果里标「未采用」；`:timeout` 仍是总死线。不给 = 旧行为（等全部，逐个汇总）。
              `first-matching` 的 pred 收到的是子 agent 的结果字符串。"
  [config]
  (let [subagent-fn (:subagent-fn config)
        seed-fn     (or (:seed-fn config) (constantly ""))
        result-fn   (or (:result-fn config) :text)
        timeout     (or (:timeout config) 60000)]
    {:name        (tool/sanitize-name (:name config))  ;; 外来名：清洗（TS-08），原名记在 :original-name
     :original-name (:name config)
     :description (or (:description config)
                      "将多个子任务并发委派给独立子 Agent，汇总所有结果。")
     :timeout     timeout  ;; R6: 同 delegate-tool
     :input_schema {:type       "object"
                    :properties {:tasks   {:type  "array"
                                           :items {:type "string"}
                                           :description "要并发执行的子任务列表。"}
                                 :context {:type "string" :description "共享背景信息（可选）。"}}
                    :required   ["tasks"]}
     :handler     (fn [args ctx]
                    (let [raw-tasks (or (get args :tasks) (get args "tasks") [])
                          tasks     (if (sequential? raw-tasks) (vec raw-tasks) [])
                          background (get-arg args :context)
                          seed       (seed-fn args ctx)
                          owner      (get ctx :conversation-id)]
                      (if (empty? tasks)
                        "错误：tasks 不能为空"
                         (let [base-name (or (:subagent-name config) (:name config))
                               ;; 并发 spawn 所有子 agent
                               spawn-ids (map-indexed
                                          (fn [idx task]
                                            (let [spec {:subagent-config (with-context-mode (subagent-fn (assoc args :task task) ctx)
                                                                                     config args ctx)
                                                        :prompt          (compose-prompt seed background task)
                                                        :result-fn       result-fn
                                                        :owner           owner
                                                        :observer        (or (:observer config)
                                                          ;; 嵌套：父 lane 的观察者把
                                                          ;; 子工厂钉在 ToolContext 上
                                                          ;; （`manager/do-run`）。工具
                                                          ;; 声明里显式给的优先
                                                          (get ctx :subagent/observer))
                                                        ;; 每路一个名字：N 路并发在前端是 N 条
                                                        ;; lane，同名的话除了 id 谁也认不出谁
                                                        :subagent-name   (str base-name "#" idx)
                                                        :task            task
                                                        ;; N 路共享同一个 tool-call
                                                        ;; ——它们本就是一次调用的扇出
                                                        :parent-tool-call-id (get ctx :tool/call-id)}]
                                              (:ok (mgr/spawn! spec))))
                                          tasks)
                               spawn-ids (vec spawn-ids)]
                           (if-let [policy (:select config)]
                             (fanout-select tasks spawn-ids policy timeout)
                           (let [deadline  (deadline-ms timeout)
                               ;; 共享截止时间，顺序 await（总等待时间 ≤ timeout）
                               ;; R6: try/finally 保 drop! — 与 run-sync 同款，
                               ;; 被引擎超时 interrupt 时 await! 抛 InterruptedException，
                               ;; 无 finally 则当前及后续 spawn-id 泄漏
                               outcomes  (mapv (fn [spawn-id]
                                                (try
                                                  (let [remain (or (remaining-ms deadline) 0)
                                                        o (mgr/await! spawn-id remain)]
                                                    (when (= {:error :timeout} o) (mgr/kill! spawn-id))
                                                    o)
                                                  (finally
                                                    (mgr/drop! spawn-id))))
                                              spawn-ids)
                              entries   (mapv (fn [task outcome]
                                               (str "任务: " task "\n结果: " (safe-result-str outcome)))
                                             tasks outcomes)]
                          (clojure.string/join "\n\n---\n\n" entries)))))))}))

(defn management-tools
  "返回一组异步管理工具（5 个内联工具 map），让 LLM 跨轮自主管理子 agent。

   工具列表：spawn_subagent / list_subagents / subagent_result / kill_subagent / restart_subagent

   config 键同 delegate-tool。

   用法：
   (create-agent {:tools (into [#'my-tool] (delegate/management-tools my-config))})"
  [config]
  (let [subagent-fn (:subagent-fn config)
        seed-fn     (or (:seed-fn config) (constantly ""))
        result-fn   (or (:result-fn config) :text)]
    [{:name        "spawn_subagent"
      :description "异步启动一个子 Agent（立即返回 id，不等待结果）。"
      :input_schema {:type       "object"
                     :properties {:task    {:type "string" :description "子任务描述。"}
                                  :context {:type "string" :description "背景信息（可选）。"}}
                     :required   ["task"]}
      :handler (fn [args ctx]
                 (let [spec {:subagent-config (subagent-fn args ctx)
                             :prompt          (compose-prompt (seed-fn args ctx)
                                                              (get-arg args :context)
                                                              (get-arg args :task))
                             :result-fn       result-fn
                             :owner           (get ctx :conversation-id)
                             :observer        (or (:observer config)
                                                          ;; 嵌套：父 lane 的观察者把
                                                          ;; 子工厂钉在 ToolContext 上
                                                          ;; （`manager/do-run`）。工具
                                                          ;; 声明里显式给的优先
                                                          (get ctx :subagent/observer))
                             :subagent-name   (or (:subagent-name config) "subagent")
                             :task            (get-arg args :task)
                             :parent-tool-call-id (get ctx :tool/call-id)}
                       spawn-id (:ok (mgr/spawn! spec))]
                   (str "子 Agent 已启动，id: " spawn-id)))}

     {:name        "list_subagents"
      :description "列出本会话所有子 Agent 及其状态（running/done/failed/killed）。"
      :input_schema {:type "object" :properties {} :required []}
      :handler (fn [_args ctx]
                 (let [agents (mgr/list-agents (get ctx :conversation-id))]
                   (if (empty? agents)
                     "无子 Agent"
                     (->> agents
                          (mapv #(str "id: " (:id %) "  状态: " (name (:status %))))
                          (clojure.string/join "\n")))))}

     {:name        "subagent_result"
      :description "查询子 Agent 的结果（运行中返回 not_ready，完成返回结果）。"
      :input_schema {:type       "object"
                     :properties {:id {:type "string" :description "子 Agent id。"}}
                     :required   ["id"]}
      :handler (fn [args _ctx]
                 (let [qid (get-arg args :id)
                       ret (mgr/result qid)]
                   (cond
                     (:ok ret)                   (str "结果: " (safe-result-str (:ok ret)))
                     (= (:error ret) :not-ready) "运行中，尚未完成"
                     (= (:error ret) :not-found) "未找到该子 Agent"
                     :else                       (str "查询失败: " (pr-str ret)))))}

     {:name        "kill_subagent"
      :description "Kill 正在运行的子 Agent。"
      :input_schema {:type       "object"
                     :properties {:id {:type "string" :description "子 Agent id。"}}
                     :required   ["id"]}
      :handler (fn [args _ctx]
                 (mgr/kill! (get-arg args :id))
                 "已 Kill")}

     {:name        "restart_subagent"
      :description "用原始 spec 重启子 Agent（同 id，状态回 running）。"
      :input_schema {:type       "object"
                     :properties {:id {:type "string" :description "子 Agent id。"}}
                     :required   ["id"]}
      :handler (fn [args _ctx]
                 (let [ret (mgr/restart! (get-arg args :id))]
                   (if (:ok ret)
                     (str "已重启，id: " (:ok ret))
                     (str "重启失败: " (pr-str ret)))))}]))
