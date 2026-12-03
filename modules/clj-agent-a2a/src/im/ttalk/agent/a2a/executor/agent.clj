(ns im.ttalk.agent.a2a.executor.agent
  "执行器 adapter：clj-agent 的工具循环（`im.ttalk.agent.react/invoke`）当 A2A 执行器——对外暴露一个 clj-agent agent
   （designs/a2a-module.md §5）。

      ```clojure
      (def cc (chat-client/build-chat-client {:chat-model cm :tools [...] :filters [(mf/memory-filter store)]}))
      (a2a.server/server {:card {...} :executor (a2a.executor.agent/executor cc {:memory-store store})})
      ```
      - 会话 ID = A2A contextId：同一 contextId 的多轮天然接上（挂了 memory filter 时）；
      - A2A Message ⇒ 一条用户消息（text Part 拼接；data Part 以 JSON 文本附上；文件 Part 写成占位说明）；
      - 结果：:completed ⇒ `[:ok 文本]`（`:reply :message` ⇒ `[:message 文本]`，适合纯问答 agent）；
        :paused ⇒ `[:input-required 说明]`，客户端带 taskId 回 approve / reject（或 data Part
        `{\"approve\": true}`）后 `react/resume` 续跑；:cancelled ⇒ `[:error …]`；
      - `:stream? true`：模型 token 按块进产物（第一块新建、之后 append），结束时以完整文本整体替换（lastChunk）。

   **跨进程续跑**：挂起快照（`im.ttalk.agent.pause/snapshot`）存进 `:pause-store`（clj-agent 的 PauseStore，
   key = `a2a-task:<taskId>`）。配 `(pause/sqlite-pause-store path)` + A2A 的 SQLite 任务存储
   （`im.ttalk.agent.a2a.store.sqlite`），进程重启后续接同一个任务照样 resume。快照缺省带对话历史
   （`:pause-transcript? true`），ChatMemory 不持久时也能接上。两种挂起都认：审批（回 approve ⇒ :approved、
   否则 :rejected）与环境类失败 `:env-retry`（approve ⇒ :retry 重跑失败调用、否则 :proceed 把错误交给模型）。"
  (:require [clojure.string :as str]
            [im.ttalk.agent.a2a.convert :as c]
            [im.ttalk.agent.a2a.task :as task]
            [im.ttalk.agent.context :as ctx]
            [im.ttalk.agent.model.response :as response]
            [im.ttalk.agent.pause :as pause]
            [im.ttalk.agent.react :as react]
            [cheshire.core :as json]))

(set! *warn-on-reflection* true)

;; ── A2A Message ⇒ clj-agent 用户消息 ─────────────────

(defn message->text
  "A2A Message ⇒ 文本：text Part 原样，data Part 写成 JSON，文件 Part（raw / url）写成一行说明。"
  [m]
  (str/join "\n"
            (keep (fn [p]
                    (cond (string? (get p "text")) (get p "text")
                          (contains? p "data") (json/generate-string (get p "data"))
                          (contains? p "url") (str "[file: " (get p "url") "]")
                          (contains? p "raw") (str "[file: " (or (get p "filename") (get p "mediaType") "attachment") "]")))
                  (get m "parts"))))

(def ^:private approve-words #{"approve" "approved" "yes" "y" "ok" "同意" "批准" "可以"})

(defn default-decision
  "审批续跑的决定：data Part `{\"approve\" true|false}` 优先；否则文本是 approve / yes / 同意 … ⇒ :approved，其余 ⇒ :rejected。"
  [m]
  (let [data (some #(when (map? (get % "data")) (get % "data")) (get m "parts"))]
    (if (contains? data "approve")
      (if (true? (get data "approve")) :approved :rejected)
      (if (approve-words (str/lower-case (str/trim (c/message-text m)))) :approved :rejected))))

(defn default-pause-text
  "工具要审批时交给客户端的说明。"
  [{:keys [pending-tool]}]
  (let [{:keys [name args]} pending-tool]
    (str "Approval required to run tool \"" name "\" with arguments " (json/generate-string (or args {}))
         ". Reply \"approve\" or \"reject\".")))

;; ── 执行器 ────────────────────────────────────────────

(defn pause-key
  "PauseStore 里这个 A2A 任务的 key（与 SimpleAgent 按 conversation-id 存的快照不撞）。"
  [task-id]
  (str "a2a-task:" task-id))

(defn executor
  "clj-agent 工具循环 ⇒ A2A 执行器。opts：
   - :memory-store   与 chat-client 上 memory filter 同一个 store（react/invoke 用它自愈悬空工具调用；可为 nil）
   - :reply          :artifact（缺省，结果作产物）| :message（只回 Message，不建任务）
   - :invoke-opts    原样交给 react/invoke / resume（:system-prompts :max-iterations :chat-options …）
   - :stream?        token 按块追加到产物
   - :pause-store    clj-agent PauseStore（缺省进程内 `pause/in-memory-pause-store`；跨进程续跑用 `pause/sqlite-pause-store`）
   - :decision       (fn [a2a-message] :approved|:rejected)，缺省 default-decision；:env-retry 挂起时
                     :approved ⇒ :retry、:rejected ⇒ :proceed
   - :pause-text     (fn [paused-result] 文本)，缺省 default-pause-text"
  [chat-client {:keys [memory-store reply invoke-opts stream? decision pause-text pause-store]}]
  (let [ps (or pause-store (pause/in-memory-pause-store))
        decision (or decision default-decision)
        pause-text (or pause-text default-pause-text)
        invoke-opts (merge {:pause-transcript? true} invoke-opts)]
    (fn [{:keys [message context-id task-id] t :task}]
      (let [pkey (pause-key task-id)
            snap (when task-id (pause/pause-load ps pkey))
            aid (c/gen-id "artifact")
            buf (StringBuilder.)
            ;; 续跑时恢复快照里的累积 context（同 SimpleAgent 的 resume-context）
            opts (cond-> (assoc invoke-opts :context (ctx/with-conversation-id (or (:tool-context snap) (ctx/create))
                                                                              context-id))
                   (and stream? t)
                   (assoc :on-token (fn [{:keys [token]}]
                                      (when (and (string? token) (not= "" token))
                                        ;; 第一块新建产物（append = false），之后的块接在后面
                                        (let [append? (pos? (.length buf))]
                                          (.append buf ^String token)
                                          (task/append-artifact! t {"artifactId" aid "parts" [(c/text-part token)]}
                                                                 append? false))))))
            result (if snap
                     (let [ls (:loop-state snap)
                           d (decision message)
                           d (if (= :env-retry (:phase ls)) (if (= :approved d) :retry :proceed) d)
                           r (react/resume chat-client ls d opts)]
                       ;; 再次挂起时下面会覆盖；不再挂起就清掉
                       (when-not (= :paused (:status r)) (pause/pause-clear! ps pkey))
                       r)
                     (react/invoke chat-client memory-store [{:role :user :content (message->text message)}] opts))]
        (case (:status result)
          :completed
          (let [text (or (response/response-text (:response result)) "")]
            (cond
              (= reply :message) [:message text]
              (and stream? t (pos? (.length buf)))
              ;; 流过分块：以完整文本整体替换并收尾
              (do (task/append-artifact! t {"artifactId" aid "parts" [(c/text-part text)]} false true)
                  (task/complete! t nil)
                  nil)
              :else [:ok text]))
          :paused (do (pause/pause-save! ps pkey (pause/snapshot context-id result))
                      [:input-required (pause-text result)])
          :cancelled [:error "cancelled"]
          [:error (str "unexpected agent status: " (:status result))])))))
