(ns im.ttalk.agent.a2a.rest
  "A2A 1.0 HTTP+JSON 路由（规范 §11.3，以 a2a.proto 的 google.api.http 注解为准）：

   | 方法 | 路径 | 操作 |
   |---|---|---|
   | POST | /message:send | :send-message |
   | POST | /message:stream | :send-streaming-message |
   | GET | /tasks/{id} | :get-task |
   | GET | /tasks | :list-tasks |
   | POST | /tasks/{id}:cancel | :cancel-task |
   | POST / GET | /tasks/{id}:subscribe | :subscribe-to-task（正文 POST、proto GET，两种都收） |
   | POST | /tasks/{taskId}/pushNotificationConfigs | :create-push-config |
   | GET | /tasks/{taskId}/pushNotificationConfigs | :list-push-configs |
   | GET | /tasks/{taskId}/pushNotificationConfigs/{id} | :get-push-config |
   | DELETE | /tasks/{taskId}/pushNotificationConfigs/{id} | :delete-push-config |
   | GET | /extendedAgentCard | :get-extended-agent-card |

   都可带 `/{tenant}` 前缀。"
  (:require [clojure.string :as str])
  (:import (java.net URLEncoder)
           (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

(defn- action
  "`task_x:cancel` ⇒ [\"task_x\" \"cancel\"]；没有冒号 ⇒ nil。"
  [^String seg]
  (let [i (.lastIndexOf seg ":")]
    (when (pos? i) [(subs seg 0 i) (subs seg (inc i))])))

(defn- match [method segs]
  (let [[a b c d & more] segs]
    (cond
      (seq more) [:not-found]
      (and (= ["message:send"] segs)) (if (= method "POST") [:ok :send-message {}] [:method-not-allowed])
      (and (= ["message:stream"] segs)) (if (= method "POST") [:ok :send-streaming-message {}] [:method-not-allowed])
      (= ["tasks"] segs) (if (= method "GET") [:ok :list-tasks {}] [:method-not-allowed])
      (= ["extendedAgentCard"] segs) (if (= method "GET") [:ok :get-extended-agent-card {}] [:method-not-allowed])
      (and (= a "tasks") b (nil? c))
      (let [[id act] (action b)]
        (cond
          (and (= act "cancel") (= method "POST")) [:ok :cancel-task {"id" id}]
          (and (= act "subscribe") (#{"POST" "GET"} method)) [:ok :subscribe-to-task {"id" id}]
          (#{"cancel" "subscribe"} act) [:method-not-allowed]
          (= method "GET") [:ok :get-task {"id" b}]
          :else [:method-not-allowed]))
      (and (= a "tasks") (= c "pushNotificationConfigs") (nil? d))
      (case method
        "POST" [:ok :create-push-config {"taskId" b}]
        "GET" [:ok :list-push-configs {"taskId" b}]
        [:method-not-allowed])
      (and (= a "tasks") (= c "pushNotificationConfigs") d)
      (case method
        "GET" [:ok :get-push-config {"taskId" b "id" d}]
        "DELETE" [:ok :delete-push-config {"taskId" b "id" d}]
        [:method-not-allowed])
      (#{"tasks" "message:send" "message:stream" "extendedAgentCard"} a) [:method-not-allowed]
      :else [:not-found])))

(defn route
  "方法（大写）+ 已解码的路径段 ⇒ `[:ok 操作 路径参数]` / `[:method-not-allowed]` / `[:not-found]`。"
  [method segs]
  (let [hit (match method segs)]
    (if (= :ok (first hit))
      hit
      (if-let [[tenant & rest-segs] (seq segs)]
        (let [hit2 (when (seq rest-segs) (match method (vec rest-segs)))]
          (if (= :ok (first hit2))
            (update hit2 2 assoc "tenant" tenant)
            hit))
        hit))))

(defn- enc ^String [s] (str/replace (URLEncoder/encode (str s) StandardCharsets/UTF_8) "+" "%20"))

(defn path-for
  "客户端用：操作 + 参数 ⇒ [方法 相对路径]。"
  [op params]
  (let [prefix (if-let [t (get params "tenant")] (str "/" (enc t)) "")
        id (get params "id") tid (get params "taskId")
        [m p] (case op
                :send-message ["POST" "/message:send"]
                :send-streaming-message ["POST" "/message:stream"]
                :get-task ["GET" (str "/tasks/" (enc id))]
                :list-tasks ["GET" "/tasks"]
                :cancel-task ["POST" (str "/tasks/" (enc id) ":cancel")]
                :subscribe-to-task ["POST" (str "/tasks/" (enc id) ":subscribe")]
                :create-push-config ["POST" (str "/tasks/" (enc tid) "/pushNotificationConfigs")]
                :list-push-configs ["GET" (str "/tasks/" (enc tid) "/pushNotificationConfigs")]
                :get-push-config ["GET" (str "/tasks/" (enc tid) "/pushNotificationConfigs/" (enc id))]
                :delete-push-config ["DELETE" (str "/tasks/" (enc tid) "/pushNotificationConfigs/" (enc id))]
                :get-extended-agent-card ["GET" "/extendedAgentCard"])]
    [m (str prefix p)]))

(defn path-keys
  "这个操作放进路径里的参数键（客户端发请求时从正文 / 查询串里去掉）。"
  [op]
  (case op
    (:get-task :cancel-task :subscribe-to-task) #{"id" "tenant"}
    (:get-push-config :delete-push-config) #{"taskId" "id" "tenant"}
    (:list-push-configs :create-push-config) #{"taskId" "tenant"}
    #{"tenant"}))
