(ns im.ttalk.agent.a2a.types
  "A2A 1.0 基础类型：任务状态 / 角色枚举（proto 名 ⇄ 关键字）、时间戳、协议常量。

   内部约定：任务状态是关键字（:submitted :working :input-required :auth-required :completed :failed :canceled :rejected），
   线上一律经本 ns 转成 `TASK_STATE_*`；Message / Part / Artifact 在内部就是线上 JSON（串键 map）；
   时间戳内部是毫秒 long，出线时写 ISO 8601 UTC 毫秒（`2026-12-03T10:30:00.000Z`）。
   串 ⇒ 关键字只认白名单，未知值回 nil。"
  (:require [clojure.set :as set])
  (:import (java.time Instant OffsetDateTime ZoneOffset)
           (java.time.format DateTimeFormatter DateTimeParseException)))

(set! *warn-on-reflection* true)

(def protocol-version
  "本实现支持的协议版本（Major.Minor）。"
  "1.0")

(def a2a-domain
  "google.rpc.ErrorInfo 的 domain。"
  "a2a-protocol.org")

(def task-states
  "全部任务状态（有序）。"
  [:submitted :working :input-required :auth-required :completed :failed :canceled :rejected])

(def ^:private state->wire
  {:submitted "TASK_STATE_SUBMITTED"
   :working "TASK_STATE_WORKING"
   :input-required "TASK_STATE_INPUT_REQUIRED"
   :auth-required "TASK_STATE_AUTH_REQUIRED"
   :completed "TASK_STATE_COMPLETED"
   :failed "TASK_STATE_FAILED"
   :canceled "TASK_STATE_CANCELED"
   :rejected "TASK_STATE_REJECTED"})

(def ^:private wire->state (set/map-invert state->wire))

(defn state->str
  "任务状态关键字 ⇒ proto 枚举名。"
  ^String [state]
  (or (state->wire state) (throw (IllegalArgumentException. (str "unknown task state: " state)))))

(defn str->state
  "proto 枚举名 ⇒ 任务状态关键字；`TASK_STATE_UNSPECIFIED` 与未知值 ⇒ nil。"
  [s]
  (wire->state s))

(defn terminal?
  "终态（不再接受消息）。"
  [state]
  (contains? #{:completed :failed :canceled :rejected} state))

(defn interrupted?
  "中断态（等客户端补输入 / 授权）。"
  [state]
  (contains? #{:input-required :auth-required} state))

(defn role->str
  "角色关键字（:user / :agent）⇒ proto 枚举名。"
  ^String [role]
  (case role :user "ROLE_USER" :agent "ROLE_AGENT"))

(defn str->role
  "proto 枚举名 ⇒ 角色关键字；未知 ⇒ nil。"
  [s]
  (case s "ROLE_USER" :user "ROLE_AGENT" :agent nil))

(defn now-ms
  "当前毫秒时间。"
  ^long []
  (System/currentTimeMillis))

(def ^:private ^DateTimeFormatter iso-format
  (.withZone (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'") ZoneOffset/UTC))

(defn ms->iso
  "毫秒 ⇒ `YYYY-MM-DDTHH:mm:ss.sssZ`。"
  ^String [ms]
  (.format iso-format (Instant/ofEpochMilli (long ms))))

(defn iso->ms
  "ISO 8601 / RFC 3339 串 ⇒ 毫秒；解析不了 ⇒ nil。发送方按规范只写 Z，这里接收时也认带偏移的写法。"
  [s]
  (when (string? s)
    (try (.toEpochMilli (Instant/parse s))
         (catch DateTimeParseException _
           (try (.toEpochMilli (.toInstant (OffsetDateTime/parse s)))
                (catch DateTimeParseException _ nil))))))
