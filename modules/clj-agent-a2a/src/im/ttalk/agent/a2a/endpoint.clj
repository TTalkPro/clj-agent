(ns im.ttalk.agent.a2a.endpoint
  "A2A 1.0 的 HTTP 端点——**与框架无关的纯函数**（designs/a2a-module.md §6），同 MCP 的 `server/handle-message`：
   这里只认一个中立的请求 map、回一个中立的响应，把它接到哪个 web 框架上是调用方的事。
   Ring 接线在 clj-agent-server 的 `im.ttalk.agent.server.a2a`（可跑在 Jetty / http-kit / Undertow 上）。

   请求 map：
   ```clojure
   {:method \"POST\"                 ; 大写
    :path \"/tasks/t1:cancel\"        ; REST 端点：挂载点之后的路径；JSON-RPC / 名片端点不看它
    :query {\"A2A-Version\" [\"1.0\"]}  ; 名 ⇒ 值向量
    :headers {\"a2a-version\" \"1.0\"}  ; 小写名 ⇒ 串
    :body \"{…}\"}                     ; 串或 nil
   ```

   响应：
   - `{:status :headers :body 串}`；
   - 流：`{:status 200 :headers … :stream s :frame (fn [stream-response] 串)}`——调用方开 SSE，反复调
     `(ops/stream-next s 超时)` 取事件，每个事件写一帧 `data: (frame 事件)`；对端断开时调 `(ops/stream-close! s)`。

   预检次序：版本（`A2A-Version` 头或 `?A2A-Version=`；只实现 1.0，缺头 / 空值按 1.0）→ 扩展（`A2A-Extensions`；
   名片里必需的扩展客户端没声明 ⇒ -32008；生效的扩展在响应头回显）→ 认证（server 的 :authenticate；回 nil ⇒ 401 / -32010）。"
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [im.ttalk.agent.a2a.errors :as e]
            [im.ttalk.agent.a2a.jsonrpc :as jsonrpc]
            [im.ttalk.agent.a2a.ops :as ops]
            [im.ttalk.agent.a2a.rest :as rest]
            [im.ttalk.agent.a2a.server :as server]
            [im.ttalk.agent.a2a.types :as types])
  (:import (java.net URLDecoder)
           (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

(def ^:private a2a-json "application/a2a+json")

;; ── 小助手 ────────────────────────────────────────────

(defn- header [req name] (get (:headers req) name))
(defn- query-param [req name] (first (get (:query req) name)))

(defn- reply [status content-type extra body]
  {:status status :headers (merge {"Content-Type" content-type} extra) :body (json/generate-string body)})

(defn- rpc-reply [status extra body] (reply status "application/json" extra body))
(defn- rest-reply [status extra body] (reply status a2a-json extra body))
(defn- rest-error [extra err] (rest-reply (e/http-status (:type err)) extra (e/http-body err)))

(defn- parse-json
  "⇒ [:ok 值] / [:error 错误值]；空正文 ⇒ [:ok nil]。"
  [body]
  (if (str/blank? body)
    [:ok nil]
    (try [:ok (json/parse-string body)]
         (catch Exception _ [:error (e/error :parse-error "Parse error")]))))

;; ── 预检 ──────────────────────────────────────────────

(defn- negotiate-version [req config]
  (let [v (or (header req "a2a-version") (query-param req "A2A-Version"))
        v (if (str/blank? v) types/protocol-version (str/trim v))
        supported (:supported-versions config)]
    (if (some #{v} supported)
      [:ok v]
      [:error (e/error :version-not-supported (str "A2A protocol version " v " is not supported")
                       {:requestedVersion v :supportedVersions supported})])))

(defn- negotiate-extensions [req config]
  (let [requested (into [] (comp (map str/trim) (remove str/blank?))
                        (str/split (or (header req "a2a-extensions") "") #","))
        missing (remove (set requested) (:required-extensions config))]
    (if (seq missing)
      [:error (e/error :extension-support-required "the agent requires extensions the client did not declare"
                       {:requiredExtensions (vec missing)})]
      [:ok (filterv (set (:declared-extensions config)) requested)])))

(defn- preflight
  "⇒ [:ok ctx 额外响应头] / [:error 错误值 额外响应头]。"
  [srv req]
  (let [config (server/config srv)
        [vt v] (negotiate-version req config)]
    (if (= vt :error)
      [:error v {}]
      (let [[et exts] (negotiate-extensions req config)]
        (if (= et :error)
          [:error exts {}]
          (let [extra (if (seq exts) {"A2A-Extensions" (str/join ", " exts)} {})
                auth (:authenticate config)
                principal (if auth (auth req) {:owner "anonymous" :authenticated? false})]
            (if (nil? principal)
              [:error (e/error :unauthenticated "Authentication required") extra]
              [:ok {:owner (or (:owner principal) "anonymous")
                    :authenticated? (boolean (:authenticated? principal))
                    :extensions exts
                    :version v
                    :principal principal}
               extra])))))))

(defn- stream-response [extra s frame]
  {:status 200 :headers extra :stream s :frame frame})

;; ── JSON-RPC ──────────────────────────────────────────

(defn- rpc-call
  "一条 JSON-RPC 请求 ⇒ 响应 map 或 [:stream s]。"
  [srv ctx m]
  (let [id (when (map? m) (get m "id"))]
    (if-not (and (map? m) (string? (get m "method")))
      (e/jsonrpc-response id (e/error :invalid-request "Invalid Request"))
      (if-let [op (jsonrpc/method->op (get m "method"))]
        (let [r (ops/handle srv op (or (get m "params") {}) ctx)]
          (cond
            (:stream r) [:stream (:stream r)]
            (contains? r :ok) {"jsonrpc" "2.0" "id" id "result" (:ok r)}
            :else (e/jsonrpc-response id (:error r))))
        (e/jsonrpc-response id (e/error :method-not-found "Method not found" {:method (get m "method")}))))))

(defn- preflight-status [{:keys [type]}]
  (if (#{:unauthenticated :permission-denied :rate-limited} type) (e/http-status type) 200))

(defn handle-jsonrpc
  "JSON-RPC 端点（POST；含批量，批量里不许流式方法）。"
  [srv req]
  (let [[pt body] (parse-json (:body req))]
    (if (= pt :error)
      (rpc-reply 200 {} (e/jsonrpc-response nil body))
      (let [[tag ctx extra] (preflight srv req)]
        (cond
          (= tag :error)
          (rpc-reply (preflight-status ctx) extra (e/jsonrpc-response (when (map? body) (get body "id")) ctx))

          (sequential? body)
          (if (empty? body)
            (rpc-reply 200 extra (e/jsonrpc-response nil (e/error :invalid-request "empty batch")))
            (rpc-reply 200 extra
                       (mapv (fn [m]
                               (let [r (rpc-call srv ctx m)]
                                 (if (vector? r)
                                   (do (ops/stream-close! (second r))
                                       (e/jsonrpc-response (when (map? m) (get m "id"))
                                                           (e/error :invalid-request
                                                                    "streaming methods are not allowed in a batch")))
                                   r)))
                             body)))

          :else
          (let [r (rpc-call srv ctx body)]
            (if (vector? r)
              (let [id (get body "id")]
                (stream-response extra (second r)
                                 (fn [sr] (json/generate-string {"jsonrpc" "2.0" "id" id "result" sr}))))
              (rpc-reply 200 extra r))))))))

;; ── HTTP+JSON ─────────────────────────────────────────

(defn- split-path [^String path]
  (into [] (comp (remove str/blank?) (map #(URLDecoder/decode (str/replace % "+" "%2B") StandardCharsets/UTF_8)))
        (str/split (or path "") #"/")))

(defn- rest-params [req path-params body]
  (if (#{"GET" "DELETE"} (:method req))
    (merge (into {} (keep (fn [[k vs]] (when (not= k "A2A-Version") [k (last vs)]))) (:query req))
           path-params)
    (merge (if (map? body) body {}) path-params)))

(defn handle-rest
  "HTTP+JSON 端点：`:path` 是挂载点之后的路径（如 \"/tasks/t1\"）。"
  [srv req]
  (let [method (:method req)
        [tag op path-params] (rest/route method (split-path (:path req)))]
    (case tag
      :not-found (rest-error {} (e/error :method-not-found "Not found"))
      :method-not-allowed {:status 405 :headers {"Content-Type" a2a-json} :body ""}
      :ok
      (let [[bt body] (if (#{"GET" "DELETE"} method) [:ok nil] (parse-json (:body req)))]
        (cond
          (= bt :error) (rest-error {} body)
          (and (some? body) (not (map? body)))
          (rest-error {} (e/error :invalid-params "request body must be a JSON object"))
          :else
          (let [[pt ctx extra] (preflight srv req)]
            (if (= pt :error)
              (rest-error extra ctx)
              (let [r (ops/handle srv op (rest-params req path-params body) ctx)]
                (cond
                  (:stream r) (stream-response extra (:stream r) json/generate-string)
                  (contains? r :ok) (rest-reply 200 extra (:ok r))
                  :else (rest-error extra (:error r)))))))))))

;; ── 名片 ──────────────────────────────────────────────

(defn agent-card
  "名片端点（GET；ETag / If-None-Match ⇒ 304）。"
  [srv req]
  (let [{:keys [card card-etag]} (server/config srv)
        headers {"Content-Type" "application/json" "Cache-Control" "public, max-age=300" "ETag" card-etag}]
    (if (= card-etag (header req "if-none-match"))
      {:status 304 :headers (dissoc headers "Content-Type") :body ""}
      {:status 200 :headers headers :body (json/generate-string card)})))
