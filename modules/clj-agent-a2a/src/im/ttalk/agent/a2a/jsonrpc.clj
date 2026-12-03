(ns im.ttalk.agent.a2a.jsonrpc
  "A2A 1.0 的 JSON-RPC 方法名（PascalCase）⇄ 操作关键字。"
  (:require [clojure.set :as set]))

(set! *warn-on-reflection* true)

(def method->op
  "JSON-RPC 方法名 ⇒ 操作。"
  {"SendMessage" :send-message
   "SendStreamingMessage" :send-streaming-message
   "GetTask" :get-task
   "ListTasks" :list-tasks
   "CancelTask" :cancel-task
   "SubscribeToTask" :subscribe-to-task
   "CreateTaskPushNotificationConfig" :create-push-config
   "GetTaskPushNotificationConfig" :get-push-config
   "ListTaskPushNotificationConfigs" :list-push-configs
   "DeleteTaskPushNotificationConfig" :delete-push-config
   "GetExtendedAgentCard" :get-extended-agent-card})

(def op->method
  "操作 ⇒ JSON-RPC 方法名。"
  (set/map-invert method->op))
