(ns im.ttalk.agent.server.a2a
  "A2A 1.0 的 HTTP 端点——**Ring 处理器**（designs/a2a-module.md §6）。协议在 clj-agent-a2a：
   `im.ttalk.agent.a2a.endpoint` 的三个纯函数（`handle-jsonrpc` / `handle-rest` / `agent-card`）；这里只做 Ring 那一层
   （读体、头、SSE），同 `im.ttalk.agent.server.mcp` 之于 MCP。跑在任何 Ring 服务端上：Jetty（clj-agent-server-jetty）、
   http-kit / Undertow（见 `im.ttalk.agent.server.adapter.*` 的流式垫片）。

   ```clojure
   (require '[im.ttalk.agent.a2a.server :as a2a]
            '[im.ttalk.agent.server.a2a :as a2a-http]
            '[im.ttalk.agent.server.jetty :as jetty])
   (def srv (a2a/server {:card {...} :executor (fn [ctx] [:ok \"hi\"])}))
   (jetty/start (a2a-http/routes srv {}) {:port 8080})
   ;; GET  /.well-known/agent-card.json   名片（ETag / 304）
   ;; POST /a2a                           JSON-RPC（含批量；流式方法回 SSE）
   ;; *    /a2a/rest/...                  HTTP+JSON
   ```
   名片里的接口 URL 要与挂载路径一致：`[{:url \"https://host/a2a\" :binding :jsonrpc} {:url \"https://host/a2a/rest\" :binding :http-json}]`。

   选项：`:jsonrpc-path`（缺省 \"/a2a\"，nil 关闭）`:rest-path`（缺省 \"/a2a/rest\"，nil 关闭）
   `:card-path`（缺省 \"/.well-known/agent-card.json\"）`:heartbeat-ms`（SSE 心跳，缺省 15000）
   `:max-body-bytes`（缺省 10 MiB，超了 413）`:origin-allowed`（Origin 谓词；缺省 nil = 拒所有带 Origin 的请求，
   不带 Origin 的服务端到服务端调用放行——同 MCP 端点）`:credentials?` `:allow-headers`。"
  (:require [clojure.string :as str]
            [im.ttalk.agent.a2a.endpoint :as endpoint]
            [im.ttalk.agent.a2a.ops :as ops]
            [im.ttalk.agent.server.agui.http :as ahttp]
            [im.ttalk.agent.server.http :as http]
            [im.ttalk.agent.server.routing :as routing]
            [im.ttalk.agent.server.sse :as sse]
            [im.ttalk.agent.server.strings :as strings]))

(set! *warn-on-reflection* true)

(def default-max-body-bytes (* 10 1024 1024))

(def ^:private allow-headers
  ["Content-Type" "Accept" "Authorization" "A2A-Version" "A2A-Extensions" "If-None-Match"])

;; ── CORS / Origin（同 server.mcp）─────────────────────

(defn- origin [req] (let [o (http/header req "Origin")] (when (seq o) o)))

(defn- cors-headers [req opts]
  (let [o (origin req)]
    (when (and o (ahttp/origin-ok? opts o))
      (cond-> {"Access-Control-Allow-Origin" o "Vary" "Origin"
               "Access-Control-Expose-Headers" "A2A-Extensions, ETag"}
        (:credentials? opts) (assoc "Access-Control-Allow-Credentials" "true")))))

(defn- preflight-response [req opts methods]
  (http/response 204 (merge (cors-headers req opts)
                            {"Access-Control-Allow-Methods" methods
                             "Access-Control-Allow-Headers" (str/join ", " (distinct (concat allow-headers (:allow-headers opts))))
                             "Access-Control-Max-Age" "600"})
                 nil))

;; ── Ring ⇄ 中立请求 / 响应 ────────────────────────────

(defn- ->request
  "Ring 请求 ⇒ endpoint 的中立请求；体超限 ⇒ ::too-large。"
  [req path opts]
  (let [method (http/method req)
        body (when-not (#{"GET" "DELETE" "HEAD"} method)
               (try (http/read-body-string req (or (:max-body-bytes opts) default-max-body-bytes))
                    (catch clojure.lang.ExceptionInfo e
                      (if (= "server/body-too-large" (strings/code e)) ::too-large (throw e)))))]
    (if (= ::too-large body)
      ::too-large
      {:method method :path path :query (http/query req) :headers (:headers req) :body body})))

(defn- sse-producer [stream frame]
  (fn [s]
    (try
      (loop []
        (if (sse/gone? s)
          (ops/stream-close! stream)            ; 对端走了：临时任务视为等待方离开
          (let [r (ops/stream-next stream 1000)]
            (cond
              (= :done r) nil
              (= :timeout r) (recur)
              :else (when (sse/write-event! s (frame (second r)))
                      (recur))))))
      (finally (ops/stream-close! stream)))))

(defn- ->ring [req resp opts cors]
  (if-let [stream (:stream resp)]
    (sse/response req {:heartbeat-ms (get opts :heartbeat-ms 15000)
                       :headers (merge cors (dissoc (:headers resp) "Content-Type"))}
                  (sse-producer stream (:frame resp)))
    (http/response (:status resp) (merge cors (:headers resp)) (:body resp))))

(defn- wrap-endpoint
  "Ring 处理器（同步与 Ring 异步两种元数）：Origin 闸 → 预检 → 方法闸 → 中立请求 → endpoint 函数 → Ring 响应。"
  [allowed-methods path-of f opts]
  (let [methods (str (str/join ", " allowed-methods) ", OPTIONS")
        g (fn [req]
            (let [cors (cors-headers req opts)
                  method (http/method req)]
              (cond
                (= "OPTIONS" method) (preflight-response req opts methods)
                (not (ahttp/origin-ok? opts (origin req))) (http/response 403 nil nil)
                (not (some #{method} allowed-methods)) (http/response 405 (merge cors {"Allow" methods}) nil)
                :else (let [r (->request req (path-of req) opts)]
                        (if (= ::too-large r)
                          (http/response 413 cors nil)
                          (->ring req (f r) opts cors))))))]
    (fn
      ([req] (g req))
      ([req respond raise] (try (respond (g req)) (catch Throwable t (raise t)))))))

;; ── 处理器 / 路由 ─────────────────────────────────────

(defn card-handler
  "名片端点（GET）。"
  ([srv] (card-handler srv nil))
  ([srv opts] (wrap-endpoint ["GET"] (constantly "/") #(endpoint/agent-card srv %) opts)))

(defn jsonrpc-handler
  "JSON-RPC 端点（POST）。"
  ([srv] (jsonrpc-handler srv nil))
  ([srv opts] (wrap-endpoint ["POST"] (constantly "/") #(endpoint/handle-jsonrpc srv %) opts)))

(defn rest-handler
  "HTTP+JSON 端点：挂在 `<rest-path>/*rest` 上（路径参数 :rest 是余下的路径）。"
  ([srv] (rest-handler srv nil))
  ([srv opts] (wrap-endpoint ["GET" "POST" "DELETE"] #(str "/" (http/param % :rest))
                             #(endpoint/handle-rest srv %) opts)))

(defn routes
  "路由表（im.ttalk.agent.server.routing 的格式；可直接交给 jetty/start）。"
  ([srv] (routes srv nil))
  ([srv opts]
   (let [card-path (get opts :card-path "/.well-known/agent-card.json")
         rpc-path (get opts :jsonrpc-path "/a2a")
         rest-path (get opts :rest-path "/a2a/rest")]
     (cond-> [[:any card-path (card-handler srv opts)]]
       rpc-path (conj [:any rpc-path (jsonrpc-handler srv opts)])
       rest-path (conj [:any (routing/join-path rest-path "*rest") (rest-handler srv opts)])))))

(defn handler
  "单个 Ring 处理器（routes 套 routing/router）。"
  ([srv] (handler srv nil))
  ([srv opts] (routing/router (routes srv opts))))
