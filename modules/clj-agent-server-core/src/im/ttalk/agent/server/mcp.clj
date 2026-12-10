(ns im.ttalk.agent.server.mcp
  "MCP 的 Streamable HTTP 端点——**Ring 处理器**（designs/server-module.md §4、designs/mcp-push-and-server-core.md §3）。
   协议在 clj-agent-mcp：`im.ttalk.agent.mcp.server/handle-message`（纯函数，一条进一条出）与 `check-headers`（HTTP 头与信封
   一致性）；这里只做 HTTP 那一层。模块 clj-agent-server-core（只依赖 clj-agent-mcp + ring-core，不拉 AG-UI / A2A）。

   ```clojure
   (require '[im.ttalk.agent.mcp.notifier :as notifier]
            '[im.ttalk.agent.mcp.server :as srv]
            '[im.ttalk.agent.server.mcp :as mcp-http])
   (def hub (notifier/notifier))
   (def s (srv/server {:name \"demo\" :version \"1.0\" :tools [...] :notifier hub}))
   (mcp-http/handler s {:origin-allowed nil})        ;; 一个 Ring 处理器，交给任何 Ring 服务端
   (mcp-http/routes \"/mcp\" s opts)                   ;; 或 im.ttalk.agent.server.routing 的路由表
   (notifier/tools-changed! hub)                     ;; 推给所有开着的监听流
   ```

   `server` 可以是 server 值，也可以是 `(fn [req] server)`——每条请求现组（工具表随权限变的宿主）；推送靠的是 server 里的
   `:notifier`，现组的每个 server 值挂同一个 hub 即可。

   - `POST`：读体（受 `:max-body-bytes`，超了 413）→ 解析 JSON（坏 ⇒ 400 `-32700`；JSON 数组 ⇒ 400 `-32600`，批量自
     2025-06-18 起已从协议删除）→ `check-headers`（头与信封不一致 ⇒ 400 `-32020`）→ `handle-message` → 有响应 ⇒ JSON，
     校验类错误（`-32602 -32020 -32021 -32022`）400、其余 200（客户端的双时代探测看状态码）；通知 ⇒ 202 空体（协议禁止给
     通知回响应）。`handle-message` 意外抛出 ⇒ 500 `-32603`（不把异常文本吐给客户端）。
   - `POST subscriptions/listen`（modern）⇒ 200 `text/event-stream`：ack → 事件（来一条推一条，`event: message`）→
     graceful close（`notifier/close-all!` 时）。闲够 `:heartbeat-ms` 写一行 SSE 注释（防代理掐空闲连接，也是发现对端
     已断的那一次写）；对端断开 / 服务端停机 ⇒ 流结束、监听者注销。
   - `GET`（legacy 2025-11-25 及更早的推送流）：server 配了 `:notifier`、`Accept` 含 `text/event-stream`、请求头的
     `MCP-Protocol-Version` 不是 modern ⇒ 200 SSE，推 hub 的全部通知（不带 subscription id）；不接受 SSE ⇒ 406；
     没配 `:notifier` 或 modern ⇒ 405。没有会话（legacy 规范里会话是可选的）。
   - `DELETE` / 其他 ⇒ 405 带 `Allow`。
   - `OPTIONS` ⇒ 预检 204。
   - **Origin 缺省拒**：带 Origin 且不在 `:origin-allowed` 里 ⇒ 403（规范要求服务端校验 Origin 防 DNS rebinding）；
     不带 Origin（非浏览器客户端）放行。谓词见 `im.ttalk.agent.server.origin`（`origin-allow` / `origin-loopback`）。
   - token / Host 校验不在这里：用访问守卫 `im.ttalk.agent.server.guard`（Jetty 宿主的 `:guard` 选项）。

   选项：`:origin-allowed`（Origin 谓词；缺省 nil = 拒所有带 Origin 的）`:credentials?`（回 Allow-Credentials）
   `:allow-headers`（预检额外放行的请求头）`:max-body-bytes`（缺省 4 MiB）`:heartbeat-ms`（推送流的心跳间隔，缺省 15000；
   nil / 0 = 不发）。"
  (:require [clojure.string :as str]
            [im.ttalk.agent.mcp.protocol :as p]
            [im.ttalk.agent.mcp.server :as srv]
            [im.ttalk.agent.server.http :as http]
            [im.ttalk.agent.server.origin :as origin]
            [im.ttalk.agent.server.sse :as sse]
            [im.ttalk.agent.server.strings :as strings]))

(set! *warn-on-reflection* true)

(def default-max-body-bytes (* 4 1024 1024))

(def default-heartbeat-ms
  "推送流的缺省心跳间隔。客户端的空闲上限常见 30s（clj-agent-mcp 的 `listen!` 缺省也是 30s），取它的一半。"
  15000)

(def ^:private validation-codes
  "这些错误码回 400：客户端的双时代探测靠状态码分辨「请求被拒」与「业务结果」。"
  #{-32602 -32020 -32021 -32022})

(def ^:private allow-headers
  ["Content-Type" "Accept" "Authorization" "MCP-Protocol-Version" "Mcp-Method" "Mcp-Name" "Mcp-Session-Id" "Last-Event-ID"])

(defn- origin-of [req] (let [o (http/header req "Origin")] (when (seq o) o)))

(defn- cors-headers [req opts]
  (let [o (origin-of req)]
    (when (and o (origin/origin-ok? opts o))
      (cond-> {"Access-Control-Allow-Origin" o "Vary" "Origin"}
        (:credentials? opts) (assoc "Access-Control-Allow-Credentials" "true")))))

(defn- rpc-response [status headers msg]
  (http/response status (merge {"Content-Type" "application/json; charset=utf-8"} headers) (p/encode msg)))

(defn- dedup-headers [hs]
  (->> hs
       (reduce (fn [[seen out] h] (let [k (str/lower-case h)] (if (seen k) [seen out] [(conj seen k) (conj out h)])))
               [#{} []])
       second
       (str/join ", ")))

(defn- heartbeat-ms [opts]
  (if (contains? opts :heartbeat-ms) (:heartbeat-ms opts) default-heartbeat-ms))

(defn- write-message!
  "一条 JSON-RPC 消息 ⇒ 一个 SSE 事件（`event: message`，同 TypeScript SDK）。回 false = 对端走了。"
  [s msg]
  (sse/write-event! s (p/encode msg) {:event "message"}))

(defn- subscription-response
  "`subscriptions/listen` ⇒ SSE 长流：`serve-subscription!` 边取边写；流的结束信号就是 SSE 流的 `aborted`
   （对端断开 / 停机 / 心跳写失败时完成）——hub 据此注销、阻塞的事件序列随之结束。"
  [req opts cors subscription]
  (sse/response req {:heartbeat-ms (heartbeat-ms opts) :headers cors}
                (fn [s]
                  (try
                    (srv/serve-subscription! subscription #(write-message! s %) {:closed (sse/aborted s)})
                    (catch Throwable _ nil)))))

(defn- handle-post [server req opts cors]
  (let [body (try (http/read-body-string req (or (:max-body-bytes opts) default-max-body-bytes))
                  (catch clojure.lang.ExceptionInfo e
                    (if (= "server/body-too-large" (strings/code e)) ::too-large (throw e))))]
    (if (= ::too-large body)
      (http/response 413 cors nil)
      (let [msg (p/parse body)]
        (cond
          (nil? msg)
          (rpc-response 400 cors (p/error-response nil :parse-error "请求体不是合法的 JSON"))

          (not (map? msg))
          (rpc-response 400 cors (p/error-response nil :invalid-request "要一条 JSON-RPC 消息（对象）；批量请求已从协议删除"))

          :else
          (if-let [mismatch (srv/check-headers server msg (:headers req))]
            (rpc-response 400 cors mismatch)
            (let [resp (try (srv/handle-message server msg)
                            (catch Throwable _
                              (p/error-response (get msg "id") :internal-error "服务端内部错误")))]
              (cond
                (nil? resp) (http/response 202 cors nil)
                (instance? im.ttalk.agent.mcp.server.Subscription resp) (subscription-response req opts cors resp)
                :else (rpc-response (if (validation-codes (get-in resp ["error" "code"])) 400 200) cors resp)))))))))

(defn- accepts-sse? [req]
  (str/includes? (str/lower-case (or (http/header req "Accept") "")) "text/event-stream"))

(defn- handle-get
  "legacy 推送流（见 ns 文档）。"
  [server req opts cors]
  (let [pv (http/header req "MCP-Protocol-Version")]
    (cond
      (or (nil? (:notifier server)) (and (seq pv) (p/modern? pv)))
      (http/response 405 (merge cors {"Allow" "POST, OPTIONS"}) nil)

      (not (accepts-sse? req))
      (http/response 406 cors nil)

      :else
      (sse/response req {:heartbeat-ms (heartbeat-ms opts) :headers cors}
                    (fn [s]
                      ;; 登记在头冲出去之后、第一次取事件之前：客户端看到 200 时已经在听
                      (let [evs (srv/legacy-events server (sse/aborted s))]
                        (loop [xs evs]
                          (when-not (sse/gone? s)
                            (when-let [xs (seq xs)]
                              (when (write-message! s (first xs))
                                (recur (rest xs))))))))))))

(defn handler
  "MCP Streamable HTTP 的 Ring 处理器（见 ns 文档）。同步与 Ring 异步（3 元）两种元数都有。
   `server` 是 server 值或 `(fn [req] server)`。"
  ([server] (handler server nil))
  ([server opts]
   (let [server-of (if (fn? server) server (constantly server))
         f (fn [req]
             (let [cors (cors-headers req opts)
                   method (:request-method req)]
               (cond
                 (= :options method)
                 (http/response 204 (merge cors {"Access-Control-Allow-Methods" "GET, POST, OPTIONS"
                                                 "Access-Control-Allow-Headers" (dedup-headers (concat allow-headers (:allow-headers opts)))
                                                 "Access-Control-Max-Age" "600"})
                                nil)

                 (not (origin/origin-ok? opts (origin-of req)))
                 (rpc-response 403 nil (p/error-response nil :invalid-request (str "Origin 不被允许：" (origin-of req))))

                 (= :post method) (handle-post (server-of req) req opts cors)

                 (= :get method) (handle-get (server-of req) req opts cors)

                 :else
                 (http/response 405 (merge cors {"Allow" (if (:notifier (server-of req)) "GET, POST, OPTIONS" "POST, OPTIONS")}) nil))))]
     (fn
       ([req] (f req))
       ([req respond raise] (try (respond (f req)) (catch Throwable t (raise t))))))))

(defn routes
  "挂在 `path` 下的路由表（im.ttalk.agent.server.routing 的格式）：任何方法都交给 `handler`（它自己回 405 / 预检）。"
  ([path server] (routes path server nil))
  ([path server opts]
   [[:any path (handler server opts)]]))
