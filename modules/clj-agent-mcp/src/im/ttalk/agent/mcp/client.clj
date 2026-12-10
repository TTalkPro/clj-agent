(ns im.ttalk.agent.mcp.client
  "MCP 客户端：**双时代**。

   ```clojure
   (def c (client {:url \"https://example.com/mcp\"}))     ;; 或 {:command [\"npx\" …]}
   (connect! c)                                            ;; 幂等；自动判时代
   (list-tools c)
   (call-tool c \"get_weather\" {:city \"北京\"})
   (close! c)
   ```

   ## 判时代的算法（照规范 PR #2844 与官方 SDK 的实现写）

   先按 **modern** 发一条 `server/discover`，然后看回来的是什么：

   | 回来的 | 判定 | 为什么 |
   |---|---|---|
   | `DiscoverResult`，`supportedVersions` 含我们这版 | **modern**，结束 | 对面是新 server |
   | `DiscoverResult`，但不含我们这版 | 挑一个双方都支持的：还有 modern 版就换版重试，只剩 legacy 就退回 `initialize` | 它懂 discover，只是版本对不上 |
   | `-32022` UnsupportedProtocolVersion | 同上（按 `data.supported` 重挑） | 这是**新 server 的信号**，不是老 server |
   | `-32021` / `-32020` | **原样抛，不回退** | 能力不够 / 信封头不匹配——退回 `initialize` 也治不好，只会把真正的错误藏起来 |
   | 其他任何 JSON-RPC 错误 | 回退 `initialize` | `-32601`（没这方法）、`-32602`（被 `_meta` 搞晕）、`-32700`…… 都说明对面是老 server。**判据不能只认一个码**，这是规范明写的 |
   | HTTP 400 / 404 且响应体里没有可识别的 modern 错误 | 回退 | 老 server 在 HTTP 层就把无会话的 POST 拒了（404 = 它要 `Mcp-Session-Id`） |
   | 超时没回 | 回退 | stdio 上老 server 见到陌生方法可能干脆不吭声 |

   **时代是 server 的属性，不是单条请求的**：判一次，记在 client 上，后续请求
   都按那个时代走。

   ## 一处**没做**、且要说清楚的

   **server → client 的请求（elicitation / MRTR 的补充输入）只在 stdio 上到得了**：
   stdio 的读线程会把它交给 `:on-notification`；而 HTTP 那侧，这类请求是从
   POST 响应的 SSE 流里回来的，本模块的 HTTP 传输只取流里第一条 `data:`
   （见 `mcp.transport`），所以 HTTP 上收不到。
   `input_required` 的结果**原样返回**（`protocol/input-required?` 可判），
   调用方要接就自己接——不替想象中的用户把 MRTR 的整套状态机写出来。"
  (:require [im.ttalk.agent.mcp.protocol :as p]
            [im.ttalk.agent.mcp.skills :as skills]
            [im.ttalk.agent.mcp.transport :as t]
            [im.ttalk.agent.mcp.server :as srv]
            [taoensso.timbre :as log]))

(set! *warn-on-reflection* true)

;;; ============================================================
;;; 错误
;;; ============================================================

(defn mcp-error
  "server 回了 JSON-RPC 错误。`ex-data` 带 `:code` / `:message` / `:data`。"
  [{:keys [code message data]} method]
  (ex-info (str "MCP 错误 " code ": " message)
           {::error true :code code :message message :data data :method method}))

(defn mcp-error?
  [t] (boolean (some-> t ex-data ::error)))

(defn error-code
  "从异常里取 MCP 错误码（不是 MCP 错误就 nil）。"
  [t] (when (mcp-error? t) (:code (ex-data t))))

;;; ============================================================
;;; 构造
;;; ============================================================

(defn client
  "构造客户端（**不连接**——连接在 `connect!`，因为判时代要发请求）。

   传输三选一：
   - `:transport`  直接给一个 `Transport`（或**任意 `(fn [msg] resp)`**）
   - `:url`        Streamable HTTP
   - `:command`    stdio 子进程

   其余：
   - `:client-info`      自报家门，缺省 `clj-agent-mcp`
   - `:capabilities`     声明的客户端能力，缺省 `protocol/default-client-capabilities`
   - `:protocol-version` **钉死**版本（给了就不做时代探测，直接按它走）
   - `:server-id`        本地标识，日志与工具归属用
   - `:headers` / `:timeout-ms` / `:env` / `:dir` / `:on-notification` 透传给传输
   - `:response-cache-store` 可选的共享 cache atom；不传时每个 client 一个内存 atom"
  [{:keys [transport url command] :as opts}]
  (let [tp (cond
             transport transport
             url (t/http-transport opts)
             command (t/stdio-transport opts)
             :else (throw (ex-info "client 需要 :transport / :url / :command 之一" {})))]
    {:opts (assoc opts :cache-partition (or (:cache-partition opts)
                                            (str (gensym "mcp-cache-"))))
     :transport tp
     :next-id (let [n (atom 0)] #(swap! n inc))
     :cache (or (:response-cache-store opts) (atom {}))
     ;; SEP-2243：保存 tools/list 里的原定义，call-tool 才能提取 Mcp-Param-*。
     :tools (atom {})
     ;; 一个 client 一个状态：时代、协商出来的版本、server 自述
     :state (atom {:era nil
                   :protocol-version (:protocol-version opts)
                   :capabilities nil
                   :server-info nil
                   :instructions nil})}))

(defn- envelope-opts
  "组信封要的那几个键。legacy 时代 `:protocol-version` 传 nil ——
   `protocol/request` 据此决定写不写 `_meta`。"
  [c]
  (let [{:keys [era protocol-version]} @(:state c)
        o (:opts c)]
    (cond-> {:protocol-version (when (= :modern era) protocol-version)
             :client-info (or (:client-info o) (p/client-info))
             :client-capabilities (or (:capabilities o) p/default-client-capabilities)}
      ;; W3C Trace Context（SEP-414）：`:trace-context` 是 map 或零参函数（每条请求现取当前 span）。
      ;; 只放行三个标准键，别的东西不从这条路混进 `_meta`。
      (:trace-context o)
      (assoc :extra-meta (let [tc (:trace-context o)
                               m (if (fn? tc) (tc) tc)]
                           (into {} (keep (fn [k] (when-let [v (or (get m k) (get m (keyword k)))] [k (str v)])))
                                 p/trace-meta-keys))))))

(defn- send-request!
  "发一条请求并**把错误抛出来**。`version` 显式传（探测阶段还没有 era）。

   `:headers` 是 transport per-request 头；`:tool-schema` 只给 HTTP transport
   提取 `Mcp-Param-*`；非 HTTP transport 的 `send!` 会忽略这两个选项。"
  [c method-name params {:keys [protocol-version headers tool-schema] :as env}]
  (let [msg (p/request method-name params
                       (assoc env :id ((:next-id c))
                              :protocol-version protocol-version))
        resp (t/send! (:transport c) msg
                      (cond-> {}
                        (seq headers) (assoc :headers headers)
                        tool-schema (assoc :tool-schema tool-schema)))]
    (if-let [err (p/response-error resp)]
      (throw (mcp-error err method-name))
      (p/response-result resp))))

;;; ============================================================
;;; 连接：判时代
;;; ============================================================

(defn- probe-modern
  "发一条 modern 的 `server/discover`。

   返回 `[:ok result]` / `[:retry version]` / `[:legacy supported]` / `[:throw ex]`。
   **判据集中在这一个函数里**——散开写的话，「哪些错该回退」这条规则会在三处
   各长一份，然后慢慢长歪。"
  [c version]
  (let [env {:protocol-version version
             :client-info (or (get-in c [:opts :client-info]) (p/client-info))
             :client-capabilities (or (get-in c [:opts :capabilities])
                                      p/default-client-capabilities)}]
    (try
      (let [r (send-request! c (p/method :discover) {} env)
            supported (or (get r "supportedVersions") (:supportedVersions r) [])]
        (cond
          (some #{version} supported) [:ok r]
          ;; 它懂 discover，只是不支持我们这版：还有别的 modern 版就换一版再来
          (some p/modern? supported) [:retry (first (filter p/modern? supported))]
          :else [:legacy supported]))

      (catch clojure.lang.ExceptionInfo e
        (let [d (ex-data e)
              ;; 错误可能来自两处：JSON-RPC 信封里的 error，或 HTTP 非 2xx 的响应体
              code (or (:code d) (get-in d [:jsonrpc-error "error" "code"]))
              data (or (:data d) (get-in d [:jsonrpc-error "error" "data"]))
              supported (or (get data "supported") (:supported data))]
          (cond
            (= code (:unsupported-protocol-version p/error-codes))
            (if-let [v (first (filter p/modern? (or supported [])))]
              [:retry v]
              [:legacy (or supported [])])

            ;; **不回退**：这两个说明对面就是 modern，只是我们发的东西它不收
            (p/sep-2575-error? code) [:throw e]

            ;; 其余一律当 legacy：JSON-RPC 错误、HTTP 400/404、超时、连不上
            :else [:legacy nil]))))))

(defn- initialize!
  "legacy 握手：`initialize` + `notifications/initialized`。

   **那条通知不能省**：讲究的 server 在收到它之前会拒掉后续所有请求。"
  [c version]
  (let [o (:opts c)
        r (send-request! c (p/method :initialize)
                         {"protocolVersion" version
                          "capabilities" (or (:capabilities o) p/default-client-capabilities)
                          "clientInfo" (or (:client-info o) (p/client-info))}
                         {:protocol-version nil})]
    (t/send! (:transport c) (p/notification (p/method :initialized)))
    ;; server 回的版本才算数（它可能降级到一个我们也支持的旧版）
    (let [negotiated (or (get r "protocolVersion") version)]
      (swap! (:state c) assoc
             :era :legacy
             :protocol-version negotiated
             :capabilities (get r "capabilities")
             :server-info (get r "serverInfo")
             :instructions (get r "instructions"))
      @(:state c))))

(defn connect!
  "连接并判时代。**幂等**——连过了直接返回状态。

   返回 `{:era :modern|:legacy :protocol-version :capabilities :server-info :instructions}`。"
  [c]
  (let [st @(:state c)]
    (if (:era st)
      st
      (let [pinned (get-in c [:opts :protocol-version])]
        (if (and pinned (not (p/modern? pinned)))
          ;; 钉死了一个 legacy 版本 = 明说「走握手」，不必探测
          (initialize! c pinned)
          (loop [version (or pinned p/latest-version)
                 tries 0]
            (let [[tag v] (probe-modern c version)]
              (case tag
                :ok (do (swap! (:state c) assoc
                               :era :modern
                               :protocol-version version
                               :capabilities (or (get v "capabilities") {})
                               :server-info (get-in v ["_meta" p/meta-server-info])
                               :instructions (get v "instructions"))
                        @(:state c))
                ;; 换一版再试。**次数封顶**：server 反复推荐一个我们不认的版本时，
                ;; 没有上限就是一个礼貌的死循环
                :retry (if (< tries 2)
                         (recur v (inc tries))
                         (initialize! c (p/best-legacy-version nil)))
                :legacy (initialize! c (p/best-legacy-version v))
                :throw (throw v)))))))))

(defn ensure-connected!
  "没连就连。所有特性方法的第一句。"
  [c] (connect! c) c)

(defn era [c] (:era @(:state c)))
(defn protocol-version [c] (:protocol-version @(:state c)))
(defn server-capabilities [c] (:capabilities @(:state c)))
(defn server-info [c] (:server-info @(:state c)))
(defn instructions
  "server 自述的用法说明——**适合塞进 system prompt**，规范就是这么建议的。"
  [c] (:instructions @(:state c)))

(defn close! [c] (t/close! (:transport c)))

;;; ============================================================
;;; 请求
;;; ============================================================

(defn request!
  "发一条请求（自动补时代与信封）。`method-key` 是 `protocol/method-names` 的键。"
  ([c method-key] (request! c method-key {}))
  ([c method-key params]
   (ensure-connected! c)
   (send-request! c (p/method method-key) params (envelope-opts c))))

(def ^:private mrtr-methods
  #{(p/method :tools-call)
    (p/method :resources-read)
    (p/method :prompts-get)})

;; cache helpers 定义在下节；这里先声明，让 MRTR 入口保持与普通调用相邻。
(declare cached-request!)

(defn- fulfill-input-required!
  "MRTR 客户端循环：原始请求终止后，用**新 JSON-RPC id**重试。

   handler 只看到应用层形状（`inputRequests` + opaque `requestState`）。
   responses 不做 schema 校验——和用户/模型交互的一方才最了解各请求的语义。"
  [c method-key original-params request-opts first-result
   {:keys [auto-fulfill max-rounds handler] :or {max-rounds 3}}]
  (if (and (p/input-required? first-result)
           (contains? mrtr-methods (p/method method-key))
           (true? auto-fulfill)
           (fn? handler))
    (loop [result first-result round 1]
      (if (and (p/input-required? result) (<= round max-rounds))
        (let [responses (try
                          (handler {:requests (get result "inputRequests")
                                    :state (get result "requestState")
                                    :round round})
                          (catch Throwable t
                            (log/warn "MCP MRTR handler 抛异常:" (.getMessage t))
                            ::handler-error))]
          (if (map? responses)
            (let [retry-params (cond-> (assoc original-params "inputResponses" responses)
                                 (contains? result "requestState")
                                 (assoc "requestState" (get result "requestState")))
                  next-result (send-request! c (p/method method-key)
                                             retry-params
                                             (merge (envelope-opts c)
                                                    (select-keys request-opts
                                                                 [:headers :tool-schema])))]
              (recur next-result (inc round)))
            result))
        result))
    first-result))

(defn- request-mrtr!
  "三个规范允许 MRTR 的方法都走这里；其他方法保持普通 request!。"
  ([c method-key params] (request-mrtr! c method-key params {}))
  ([c method-key params {:keys [cache-mode cache-partition tool-schema]}]
   (let [cfg (get-in c [:opts :input-required])
         r (cached-request! c method-key params
                            {:cache-mode cache-mode
                             :cache-partition cache-partition
                             :tool-schema tool-schema})]
     (fulfill-input-required! c method-key params
                              {:tool-schema tool-schema} r cfg))))

;;; ============================================================
;;; cache
;;; ============================================================

(def ^:private cacheable-verbs
  "规范允许缓存的六个操作，加上 Skills 扩展的三个。工具调用与 prompt get 不在其中。"
  #{(p/method :discover)
    (p/method :tools-list)
    (p/method :resources-list)
    (p/method :resources-templates)
    (p/method :resources-read)
    (p/method :prompts-list)
    ;; Skills 扩展的三个结果同样带 ttlMs / cacheScope
    (p/method :skills-list)
    (p/method :skills-get)
    (p/method :resources-directory-read)})

(defn- normalize-cache-params
  "缓存 key 的轻量规范化：nil → {}，keyword key → wire string key。"
  [params]
  (cond
    (nil? params) {}
    (map? params) (into {}
                        (map (fn [[k v]]
                               [(if (keyword? k) (name k) (str k))
                                (normalize-cache-params v)]))
                        params)
    (sequential? params) (mapv normalize-cache-params params)
    (keyword? params) (name params)
    :else params))

(defn- cache-partition-for
  "private entry 的 partition。public entry 写入 :public 分区，读取时做第二探针。"
  [c {:keys [cache-partition]}]
  (let [global (get-in c [:opts :cache-partition])]
    (or cache-partition global)))

(defn- cache-key
  [c method params {:keys [cache-mode] :as opts}]
  (let [st @(:state c)]
    [(or (:server-info st) {})
     [(:era st) (:protocol-version st)]
     method
     (normalize-cache-params params)
     (cache-partition-for c opts)]))

(defn- cache-scope-and-ttl
  [result]
  (let [scope (get result "cacheScope")
        ttl (get result "ttlMs")]
    (when (and (contains? #{"public" "private"} scope)
               (int? ttl) (pos? ttl))
      [scope ttl])))

(def default-cache-max-entries
  "result cache 的条数上限（client 的 `:cache-max-entries` 可改）。
   TTL 由对面给，没有上限的话一个爱发长 TTL 的 server 就能让这张表一直长。"
  512)

(defn- trim-cache
  "超过上限：先扔过期的，还超就按到期时间从早到晚扔。"
  [m ^long limit now]
  (if (<= (count m) limit)
    m
    (let [live (into {} (filter (fn [[_ e]] (> (long (:expires-at e)) (long now)))) m)]
      (if (<= (count live) limit)
        live
        (into {} (take limit (sort-by (fn [[_ e]] (- (long (:expires-at e)))) live)))))))

(defn- cache-write!
  "按 server 声明的 scope 落到 private/public 分区；另一个分区同 key 移除，避免 scope 翻转后旧条目遮住新条目。"
  [c private-key public-key result]
  (when-let [[scope ttl] (cache-scope-and-ttl result)]
    (let [now (System/currentTimeMillis)
          entry {:result result
                 :expires-at (+ now ttl)
                 :scope scope}
          limit (long (or (get-in c [:opts :cache-max-entries]) default-cache-max-entries))
          [drop-key put-key] (if (= "public" scope) [private-key public-key] [public-key private-key])]
      (swap! (:cache c) (fn [m] (trim-cache (-> m (dissoc drop-key) (assoc put-key entry)) limit now))))))

(defn- cache-read!
  "fresh 命中才返回；过期条目当场移除。"
  [c key]
  (let [now (System/currentTimeMillis)
        {:keys [expires-at result]} (get @(:cache c) key)]
    (if (and result (> expires-at now))
      result
      (do (swap! (:cache c) dissoc key) nil))))

(defn- cached-request!
  "六个可缓存方法的请求读/写。`:refresh` 强制网络但可写；`:bypass` 两边都跳过；
   MRTR retry params 直接视为 bypass——interim 生命周期不是 result cache 语义。"
  [c method-key params opts]
  (ensure-connected! c)
  (let [{:keys [cache-mode]} opts
        cache-mode (or cache-mode :use)
        method (p/method method-key)
        cache? (contains? cacheable-verbs method)
        bypass? (or (not cache?)
                    (= :bypass cache-mode)
                    (contains? params "inputResponses")
                    (contains? params "requestState"))
        key (cache-key c method params opts)
        public-key (cache-key c method params
                              (assoc opts :cache-partition :public))]
    (if bypass?
      (let [r (send-request! c method params
                             (merge (envelope-opts c)
                                    (select-keys opts [:headers :tool-schema])))]
        r)
      (or (when (= :use cache-mode)
            (or (cache-read! c key)
                (cache-read! c public-key)))
          (let [r (send-request! c method params
                                 (merge (envelope-opts c)
                                        (select-keys opts [:headers :tool-schema])))]
            (cache-write! c key public-key r)
            r)))))

(defn invalidate-cache!
  "清空这个 client 的内存 result cache。server 变更源可按需调用更细的两个 helper。"
  [c] (reset! (:cache c) {}) nil)

(defn invalidate-list!
  "一个 list 变更后移除该方法的所有缓存页。"
  [c method-key]
  (let [method (p/method method-key)]
    (swap! (:cache c)
           (fn [m] (into {} (remove #(= method (nth (key %) 2)) m))))
    nil))

(defn invalidate-resource!
  "资源变更后只移除该 URI 的 read cache。"
  [c uri]
  (swap! (:cache c)
         (fn [m]
           (into {}
                 (remove (fn [entry]
                           (let [[_ _ method params _] (key entry)]
                             (and (= (p/method :resources-read) method)
                                  (= (normalize-cache-params {"uri" uri})
                                     params))))
                         m))))
  nil)

(def ^:private max-pages
  "分页上限。**不是防御性机器**：`nextCursor` 由对面给，server 有 bug 就是无限循环，
   而循环里每一圈都是一次网络往返。撞上了记一条 warn，不静默截断。"
  100)

(defn- list-all
  "翻页取全部。`k` 是结果里装数组的键（`\"tools\"` / `\"resources\"` / `\"prompts\"`）。"
  ([c method-key k] (list-all c method-key k {}))
  ([c method-key k cache-opts]
   (loop [cursor nil acc [] page 0]
    (let [r (cached-request! c method-key
                             (cond-> {} cursor (assoc "cursor" cursor))
                             cache-opts)
          items (into acc (or (get r k) []))
          next-cursor (get r "nextCursor")]
      (cond
        (nil? next-cursor) items
        (>= (inc page) max-pages)
        (do (log/warn "MCP" (name method-key) "分页超过" max-pages "页，已停止翻页")
            items)
        :else (recur next-cursor items (inc page)))))))

(defn list-tools
  "`tools/list` → 工具数组（**原样**，含 `_meta` / `outputSchema` / `annotations`）。

   modern 客户端 MUST 剔除 `x-mcp-header` 非法定义；有效的原定义记下来供
   `call-tool` 生成参数镜像头。"
  ([c] (list-tools c {}))
  ([c cache-opts]
   (let [tools (list-all c :tools-list "tools" cache-opts)]
     (let [valid (if (= :modern (era c))
                   (into []
                         (keep (fn [tool]
                                 (let [schema (get tool "inputSchema")]
                                   (if (p/valid-header-schema? schema)
                                     tool
                                     (do (log/warn "MCP 剔除非法 x-mcp-header tool:"
                                                   (get tool "name")
                                                   (:reason (p/header-declarations-result schema)))
                                         nil)))))
                         tools)
                   ;; stdio / loopback 可以忽略 x-mcp-header；但 call-tool
                   ;; 仍要拿得到原定义，保证既有调用路径不变。
                   tools)]
       (reset! (:tools c) (into {} (map (juxt #(get % "name") identity)) valid))
       valid))))

(defn call-tool
  "`tools/call` → 结果原样：`{content, structuredContent?, isError?}`。

   **不替调用方解释 `isError`**：那是「工具自己失败了」，与「协议出错」是两回事
   （后者会抛）。要文本用 `mcp.tools/result-text`。"
  ([c tool-name args] (call-tool c tool-name args {}))
  ([c tool-name args cache-opts]
   (let [schema (or (:tool-schema cache-opts)
                    (get @(:tools c) tool-name))]
     (request-mrtr! c :tools-call {"name" tool-name "arguments" (or args {})}
                    (cond-> cache-opts
                      schema (assoc :tool-schema schema))))))

(defn list-resources
  ([c] (list-resources c {}))
  ([c cache-opts] (list-all c :resources-list "resources" cache-opts)))

(defn list-resource-templates
  ([c] (list-resource-templates c {}))
  ([c cache-opts] (list-all c :resources-templates "resourceTemplates" cache-opts)))

(defn read-resource
  "`resources/read` → `{contents [...]}`。"
  ([c uri] (read-resource c uri {}))
  ([c uri cache-opts] (request-mrtr! c :resources-read {"uri" uri} cache-opts)))

(defn list-prompts
  ([c] (list-prompts c {}))
  ([c cache-opts] (list-all c :prompts-list "prompts" cache-opts)))

(defn get-prompt
  "`prompts/get` → `{description?, messages [...]}`。"
  ([c prompt-name] (get-prompt c prompt-name nil))
  ([c prompt-name args] (get-prompt c prompt-name args {}))
  ([c prompt-name args cache-opts]
   (request-mrtr! c :prompts-get (cond-> {"name" prompt-name}
                              (seq args) (assoc "arguments" args))
                  cache-opts)))

(defn ping
  "legacy `ping`。modern 已移除该方法：本地先拦下，避免发已知不合法请求。"
  [c]
  (when (= :modern (era c))
    (throw (ex-info "ping 在 MCP 2026-07-28 已移除" {:era :modern})))
  (request! c :ping {}))

(defn- accepted-filters?
  "ack 的 filter 必须是请求 filter 的子集：boolean 不得凭空变 true，resource URI 不得扩大。"
  [requested accepted]
  (and (or (not (get requested "toolsListChanged")) (true? (get accepted "toolsListChanged")))
       (or (not (get requested "promptsListChanged")) (true? (get accepted "promptsListChanged")))
       (or (not (get requested "resourcesListChanged")) (true? (get accepted "resourcesListChanged")))
       (every? (set (get accepted "resourceSubscriptions"))
               (get requested "resourceSubscriptions"))))

(defn listen!
  "打开 `subscriptions/listen`。**不自动重连**——2026 已删除 resume，静默重连只会
   把事件断点藏起来。返回 `{:id :requested :accepted :stream :close!}`。

   HTTP 首帧必须是 ack；loopback 可直接拿到 server `Subscription` record，
   由本函数先构造并校验同一条 ack。`:stream` 带 `:future`，可等待 graceful close。"
  ([c filters] (listen! c filters nil))
  ([c filters {:keys [on-message on-close timeout-ms] :or {timeout-ms 30000}}]
   (ensure-connected! c)
   (let [requested (or (p/normalize-filters filters)
                       (throw (ex-info "subscriptions/listen 至少要 opt-in 一个 filter" {})))
         id ((:next-id c))
         req (p/request (p/method :subscriptions-listen)
                        {"notifications" requested}
                        (assoc (envelope-opts c) :id id))
         state (atom {:era (era c) :id id :requested requested :closed? false})
         handle (atom nil)
         close-fn (fn []
                    (swap! state assoc :closed? true)
                    (when-let [{:keys [cancel]} @handle] (cancel)))]
     (swap! state assoc :close! close-fn)
     (if (instance? im.ttalk.agent.mcp.transport.HttpTransport (:transport c))
       (let [ack (promise)
             result (promise)
             first-message? (atom true)
             h (t/stream-listen! (:transport c)
                                 {:request req
                                  :first-byte-ms timeout-ms
                                  :idle-ms timeout-ms
                                  :on-message
                                  (fn [msg]
                                    (cond
                                      (and @first-message?
                                           (not= (p/method :subscriptions-acknowledged)
                                                 (get msg "method")))
                                      (do (deliver ack ::not-ack)
                                          (when on-message (on-message msg)))

                                      @first-message?
                                      (let [accepted (get-in msg ["params" "notifications"])
                                            sid (p/subscription-id-of msg)]
                                        (if (and (= id sid) (accepted-filters? requested accepted))
                                          (do (swap! state assoc :accepted accepted)
                                              (deliver ack {:id sid :accepted accepted})
                                              (reset! first-message? false)
                                              (when on-message (on-message msg)))
                                          (deliver ack ::bad-ack)))

                                      (and (contains? msg "result") (= id (get msg "id")))
                                      (do (when on-message (on-message msg))
                                          (swap! state assoc :close-result (p/response-result msg))
                                          (deliver result ::closed)
                                          (when on-close (on-close (:close-result @state))))

                                      :else
                                      (do (reset! first-message? false)
                                          (when on-message (on-message msg)))))})]
         (reset! handle h)
         (swap! state assoc :stream (select-keys h [:future :cancel]))
         ;; 流在 ack 之前就结束了（非 2xx、连接失败、回调抛异常）⇒ 立刻报，别干等 ack 超时
         (.whenComplete ^java.util.concurrent.CompletableFuture (:future h)
                        (reify java.util.function.BiConsumer
                          (accept [_ v t] (deliver ack (if t [::failed t] [::ended v])))))
         (let [first-ack (deref ack timeout-ms ::timeout)]
           (cond
             (map? first-ack) (assoc @state :ack first-ack)
             (= ::not-ack first-ack)
             (do (close-fn) (throw (ex-info "subscriptions/listen 首帧不是 ack" {:id id})))
             (= ::bad-ack first-ack)
             (do (close-fn) (throw (ex-info "subscriptions/listen ack 与请求不匹配" {:id id})))
             (and (vector? first-ack) (= ::failed (first first-ack)))
             (let [^Throwable t (second first-ack)
                   t (if (instance? java.util.concurrent.CompletionException t) (or (.getCause t) t) t)]
               (throw (ex-info (str "subscriptions/listen 流在 ack 之前失败: " (.getMessage ^Throwable t))
                               {:id id} t)))
             (vector? first-ack)
             (let [{:keys [status body]} (second first-ack)]
               (throw (t/transport-error (str "subscriptions/listen 流在 ack 之前结束"
                                              (when status (str "（HTTP " status "）")))
                                         {:id id :status status
                                          :body (some-> body str (subs 0 (min 500 (count (str body)))))})))
             :else
             (do (close-fn)
                 (throw (ex-info "subscriptions/listen ack 超时" {:id id :timeout-ms timeout-ms}))))))
       ;; 非 HTTP transport：server handle-message 返回 Subscription seam（loopback）。
       (let [r (t/send! (:transport c) req)]
         (if-let [err (p/response-error r)]
           (throw (mcp-error err (p/method :subscriptions-listen)))
           (if-not (instance? im.ttalk.agent.mcp.server.Subscription r)
             (throw (ex-info "transport 不支持 subscriptions/listen 长流" {:response r}))
             (let [{:keys [id filter events close-result]} r
                   accepted filter
                   ack {:id id :accepted accepted}
                   ;; 流结束信号：关流时完成它 ⇒ server 侧的阻塞事件源（notifier hub）随之结束
                   closed (java.util.concurrent.CompletableFuture.)
                   cancel (fn []
                            (swap! state assoc :closed? true)
                            (.complete closed true))]
                 (when-not (accepted-filters? requested accepted)
                   (throw (ex-info "subscriptions/listen ack 与请求不匹配" {:requested requested :accepted accepted})))
               (let [evs (events {:closed closed})          ; 先登记，再交 ack
                     h {:future (future
                                  (when on-message (on-message (p/subscription-acknowledged id accepted)))
                                  (run! (fn [event]
                                          (when-not (:closed? @state)
                                            (when on-message (on-message event))))
                                        evs)
                                  (when-not (.isDone closed)
                                    (when on-message (on-message close-result))
                                    (swap! state assoc :close-result (p/response-result close-result))
                                    (when on-close (on-close (:close-result @state))))
                                  (.complete closed true)
                                  @state)
                         :cancel cancel}]
                 (reset! handle h)
                 (swap! state assoc :accepted accepted :close! cancel :stream (select-keys h [:future :cancel]))
                 (assoc @state :ack ack))))))))))

;;; ============================================================
;;; 扩展
;;; ============================================================

(defn server-extension
  "server 在 `capabilities.extensions` 里对这个扩展 id 声明的设置；没声明 ⇒ nil。
   （能力可能是 wire 上来的字符串键，也可能是 loopback 传输直接给的关键字键，两种都认。）"
  [c extension-id]
  (ensure-connected! c)
  (let [caps (server-capabilities c)
        exts (or (get caps "extensions") (:extensions caps))]
    (when (map? exts)
      (let [v (get exts extension-id ::none)
            v (if (= ::none v) (get exts (keyword extension-id) ::none) v)]
        (when-not (= ::none v) (or v {}))))))

(defn request-method!
  "按**方法名字符串**发一条请求（扩展方法 / 厂商方法用；标准方法请走各自的函数）。
   信封、时代、错误抛出与标准方法一致；不走 result cache。"
  ([c method-name] (request-method! c method-name {}))
  ([c method-name params]
   (ensure-connected! c)
   (send-request! c (str method-name) (or params {}) (envelope-opts c))))

;;; ============================================================
;;; completion
;;; ============================================================

(defn complete
  "`completion/complete` → `{values […] total? hasMore?}`。
   `ref` 是 `{\"type\" \"ref/prompt\" \"name\" …}` 或 `{\"type\" \"ref/resource\" \"uri\" …}`；
   `argument` 是 `{\"name\" … \"value\" …}`；`context` 可选（`{\"arguments\" {…}}`，已经填好的别的参数）。"
  ([c ref argument] (complete c ref argument nil))
  ([c ref argument context]
   (get (request! c :completion-complete
                  (cond-> {"ref" ref "argument" argument}
                    context (assoc "context" context)))
        "completion")))

;;; ============================================================
;;; Skills 扩展（io.modelcontextprotocol/skills，SEP-2640）
;;; ============================================================

(defn skills-extension
  "server 声明的 Skills 扩展设置（`{\"directoryRead\" …}`）；没声明 ⇒ nil。"
  [c]
  (server-extension c skills/extension-id))

(defn- ensure-skills!
  "规范：客户端**只在看到 server 的声明之后**才发 `skills/*`。没声明 ⇒ 本地抛，不碰网络。"
  [c]
  (or (skills-extension c)
      (throw (ex-info "这个 MCP server 没有声明 Skills 扩展" {:type ::extension-not-declared
                                                              :extension skills/extension-id}))))

(defn list-skills
  "`skills/list` → 清单项数组（翻页取全，逐项做形状校验；坏的项**丢掉并记一条 warn**，不让一项坏的毁掉整份清单）。
   ⚠ 空的或不全的清单**不能**当作「这个 server 没有 skill」：按 URI 加载（`load-skill`）始终可用。"
  ([c] (list-skills c {}))
  ([c cache-opts]
   (ensure-skills! c)
   (into []
         (keep (fn [e]
                 (try (skills/validate-entry e)
                      (catch clojure.lang.ExceptionInfo ex
                        (if (skills/verification-failed? ex)
                          (do (log/warn "MCP 丢弃不合规的 skill 清单项:" (get e "uri") (ex-message ex)) nil)
                          (throw ex))))))
         (list-all c :skills-list "skills" cache-opts))))

(defn get-skill
  "`skills/get` → 一个清单项（当前快照）；形状不合规 ⇒ 抛校验失败。不认识的 URI 是协议错误（`-32602`，照常抛）。"
  ([c uri] (get-skill c uri {}))
  ([c uri cache-opts]
   (ensure-skills! c)
   (skills/validate-entry (get (cached-request! c :skills-get {"uri" uri} cache-opts) "skill"))))

(defn read-skill-file
  "读 skill 的一个文件并核对：URI 必须在清单项的 `resources` 里，字节数与 SHA-256 都要对上
   （`\"dynamic\"` 的项无从核对，只确认在 skill 目录之内）。→ `{:uri :bytes :text :mimeType}`（`:text` 只在文本内容时有）。
   核对不过 ⇒ 抛（`skills/verification-failed?`）：这份内容**不能用**；恢复办法是 `get-skill` 取当前清单项再来。
   读走 `:bypass` 不进 result cache —— 要缓存 skill 文件请缓存**核对过**的字节。"
  [c entry uri]
  (ensure-skills! c)
  (when-not (or (skills/dynamic? entry)
                (some #(= uri (get % "uri")) (get entry "resources")))
    ;; 清单外的文件：先在本地拒掉，不为它发请求
    (throw (skills/verification-failure :unlisted-file "这个文件不在清单里" {:uri uri})))
  (let [r (read-resource c uri {:cache-mode :bypass})
        content (or (first (filter #(= uri (get % "uri")) (get r "contents")))
                    (first (get r "contents")))
        b (skills/verify-file entry uri (skills/content-bytes content))]
    (cond-> {:uri uri :bytes b :mimeType (get content "mimeType")}
      (string? (get content "text")) (assoc :text (get content "text")))))

(defn load-skill
  "加载一个 skill：给 `SKILL.md` 的 URI（先 `skills/get` 取清单项）或一个已经拿到的清单项。
   做完规范要求宿主做的几件事：上限（512 文件 / 16 MiB）、`SKILL.md` 的 digest / size、frontmatter 逐字段相等。
   → `{:entry :uri :skill-md :frontmatter}`。**只取 `SKILL.md`**：附属文件用到再 `read-skill-file`，不预取。

   opts：`:max-files` / `:max-bytes`（放宽上限）、`:parse-yaml`（换完整的 YAML 解析器）、
   `:allow-dynamic?`（缺省 false：`\"dynamic\"` 的 skill 没有内容完整性，要显式同意才加载）。

   ⚠ 这里只管**取回与核对**。规范留给宿主的策略不在本模块里：把内容标上来源 server、
   按 (server, uri) 而不是 uri 记身份、审批与清单绑定、忽略 `allowed-tools` 这类放宽权限的 frontmatter。"
  ([c uri-or-entry] (load-skill c uri-or-entry nil))
  ([c uri-or-entry opts]
   (let [entry (if (map? uri-or-entry) (skills/validate-entry uri-or-entry) (get-skill c uri-or-entry))
         uri (get entry "uri")]
     (when (and (skills/dynamic? entry) (not (:allow-dynamic? opts)))
       (throw (skills/verification-failure :dynamic-not-allowed
                                           "这个 skill 的 resources 是 \"dynamic\"（没有内容完整性），需要 :allow-dynamic? 才加载"
                                           {:uri uri})))
     (skills/check-limits entry opts)
     (let [f (read-skill-file c entry uri)
           md (or (:text f) (String. ^bytes (:bytes f) java.nio.charset.StandardCharsets/UTF_8))]
       {:entry entry :uri uri :skill-md md
        :frontmatter (skills/verify-frontmatter entry md opts)}))))

(defn read-resource-directory
  "`resources/directory/read` → 直接子项数组（文件与子目录；翻页取全）。
   规范：server 没声明 `directoryRead: true` 时客户端 MUST NOT 调它 ⇒ 本地抛。
   ⚠ 目录里列出的文件**不扩充**手上的清单：清单里没有的文件不能读，要先 `get-skill` 刷新。"
  ([c uri] (read-resource-directory c uri {}))
  ([c uri cache-opts]
   (let [ext (ensure-skills! c)]
     (when-not (true? (or (get ext "directoryRead") (:directoryRead ext)))
       (throw (ex-info "这个 MCP server 没有声明 directoryRead" {:type ::directory-read-not-declared})))
     (loop [cursor nil acc [] page 0]
       (let [r (cached-request! c :resources-directory-read
                                (cond-> {"uri" uri} cursor (assoc "cursor" cursor))
                                cache-opts)
             items (into acc (or (get r "resources") []))
             nxt (get r "nextCursor")]
         (if (or (nil? nxt) (>= (inc page) max-pages)) items (recur nxt items (inc page))))))))
