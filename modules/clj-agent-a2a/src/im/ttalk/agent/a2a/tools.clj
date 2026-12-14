(ns im.ttalk.agent.a2a.tools
  "远端 A2A agent ⇒ clj-agent 内联工具（designs/a2a-module.md §7）：产出的是**普通 map**
   `{:name :description :input_schema :handler :timeout}`（clj-agent 的内联工具约定，同 `im.ttalk.agent.mcp.tools`），
   谁要把它接进 agent，谁自己 conj 进 `:tools`。模型因此可以把子任务委派给别的 agent。"
  (:require [clojure.string :as str]
            [im.ttalk.agent.a2a.client :as client]
            [im.ttalk.agent.a2a.convert :as c]
            [im.ttalk.agent.tool :as tool]))

(set! *warn-on-reflection* true)

(defn- result-text
  "SendMessage 的结果 ⇒ 交给模型的文本。"
  [r]
  (if-let [m (get r "message")]
    (c/message-text m)
    (let [t (get r "task")
          state (get-in t ["status" "state"])
          arts (str/join "\n" (map c/message-text (get t "artifacts")))
          status-text (c/message-text (get-in t ["status" "message"]))]
      (case state
        "TASK_STATE_COMPLETED" (if (str/blank? arts) status-text arts)
        ("TASK_STATE_INPUT_REQUIRED" "TASK_STATE_AUTH_REQUIRED")
        (str "The remote agent needs more input (task_id: " (get t "id") ", context_id: " (get t "contextId")
             "): " status-text)
        (str "Remote task ended in " state (when-not (str/blank? status-text) (str ": " status-text)))))))

(defn remote-agent-tool
  "远端 A2A agent ⇒ clj-agent 内联工具 `{:name :description :input_schema :handler :timeout}`。
   参数：message（必需）、context_id / task_id（可选：续接远端会话 / 回答远端的追问）。
   opts：:name（缺省 \"ask_<名片 name>\"）:description（缺省取名片 description）:timeout（缺省 120000）。

   工具名是**外来**的（取自远端名片或宿主给的名字）：发给模型前经 `tool/sanitize-name` 清洗
   （非法字符 → `_`、超 64 截断 + 哈希），`:original-name` 记着清洗前的名字。"
  [cl {:keys [name description timeout]}]
  (let [card (:card cl)
        nm (or name (str "ask_" (str/replace (str/lower-case (str (get card "name" "remote_agent"))) #"[^a-z0-9_]+" "_")))]
    {:name (tool/sanitize-name nm)
     :wire-name (tool/sanitize-name nm)
     :original-name nm
     :description (or description (get card "description") "Send a message to a remote A2A agent and return its reply.")
     :timeout (or timeout 120000)
     :input_schema {:type "object"
                    :properties {:message {:type "string" :description "The message to send to the remote agent."}
                                 :context_id {:type "string" :description "Continue an earlier conversation (optional)."}
                                 :task_id {:type "string" :description "Answer the remote agent's follow-up question for this task (optional)."}}
                    :required ["message"]}
     :handler (fn [args _ctx]
                (let [g (fn [k] (or (get args (keyword k)) (get args k)))
                      r (try (client/send-message cl (client/text-message (str (g "message")))
                                                  (cond-> {}
                                                    (g "context_id") (assoc :context-id (g "context_id"))
                                                    (g "task_id") (assoc :task-id (g "task_id"))))
                             (catch clojure.lang.ExceptionInfo ex
                               {::error (or (some-> (client/remote-error ex) :message) (ex-message ex))}))]
                  (if-let [e (::error r)]
                    (str "Remote agent error: " e)
                    (result-text r))))}))
