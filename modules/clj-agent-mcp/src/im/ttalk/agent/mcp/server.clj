(ns im.ttalk.agent.mcp.server
  "MCP 服务端：把一组**内联工具**（以及资源、提示词）暴露成 MCP server。

   ```clojure
   (def s (server {:name \"clj-agent\" :version \"0.3\"
                   :instructions \"这台机器上的天气与文件工具。\"
                   :tools [{:name \"get_weather\"
                            :description \"查天气\"
                            :parameters {:type \"object\"
                                         :properties {:city {:type \"string\"}}
                                         :required [\"city\"]}
                            :handler (fn [args _ctx] (str \"晴，\" (get args \"city\")))}]}))

   (stdio-server! s)        ;; 阻塞：把 stdin/stdout 当传输
   (handle-message s msg)   ;; 或者自己接到别的传输上——这是个**纯函数**
   ```

   ## 分层：本 ns **不碰 web**

   核心是 `handle-message`：一条进、一条出（通知返回 nil），没有 I/O、没有会话。
   把它接到 Ring / http-kit / 别的什么上，是调用方几行的事，也是 `design-principles`
   §2 划的那条线（HTTP 服务端依赖不进库）。stdio 循环留在模块里——它不碰 web。

   ## 双时代

   同一个 `handle-message` 同时服务两种客户端，靠**请求自己的形状**分流：

   | 请求 | 判定 | 依据 |
   |---|---|---|
   | `params._meta` 里有 `protocolVersion` | **modern**，无状态服务 | 规范的兼容矩阵：带 modern `_meta` 的请求按本版语义处理 |
   | `method = initialize` | **legacy**，回一份 `InitializeResult` | 同上：`initialize` 选择 legacy 语义 |
   | 两者都不是 | 当 legacy 请求处理 | 我们是无状态的，本来也不靠会话记东西 |

   modern 侧的三条校验（错一条就静默少一半功能，所以都做实）：

   1. `_meta.protocolVersion` 与 `_meta.clientCapabilities` **必填**，缺 → `-32602`；
   2. 版本不认识 → `-32022`，且 `data.supported` 必须**列出我们支持的版本**，
      客户端要靠它重挑；
   3. HTTP 的 `MCP-Protocol-Version` / `Mcp-Method` / `Mcp-Name` 头要与信封一致，
      不一致 → `-32020`。头只有传输层看得见，所以这条由 `check-headers`
      提供，web 层在调 `handle-message` 之前先过一遍。"
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [im.ttalk.agent.mcp.notifier :as notifier]
            [im.ttalk.agent.mcp.protocol :as p]
            [im.ttalk.agent.mcp.skills :as skills]
            [taoensso.timbre :as log])
  (:import (java.io IOException)
           (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.util Base64)
           (java.util.concurrent CompletableFuture)
           (javax.crypto Mac)
           (javax.crypto.spec SecretKeySpec)))

(set! *warn-on-reflection* true)

;; subscriptions/listen 的长流 seam 用 record，让 web 层可以用 `instance?` 区分
;; “这条请求不是一次响应，而是一个可流式事件源”。
(defrecord Subscription [subscription id filter events close-result])

(def supported-versions
  "我们**同时**支持的版本，从新到旧。modern 一个、legacy 两个。
   `server/discover` 与 `-32022` 的 `data.supported` 都报这一份，不能各报各的。"
  [p/version-2026-07 p/version-2025-11 p/version-2025-06])

;;; ============================================================
;;; 构造
;;; ============================================================

;; cache hint helpers 定义在 capabilities 之后；先声明便于 `server` 装配期校验。
(declare normalize-cache-hints)

;;; ============================================================
;;; MRTR：handler 请求补充输入
;;; ============================================================

(def ^:private mrtr-methods
  #{(p/method :elicitation-create)
    (p/method :sampling-create)
    (p/method :roots-list)})

(defn elicitation-request
  "`InputRequiredResult.inputRequests` 里的一项：请求客户端做 elicitation。"
  [params]
  (when-not (map? params)
    (throw (ex-info "elicitation params 必须是 map" {:params params})))
  {"method" (p/method :elicitation-create) "params" params})

(defn url-elicitation-request
  "URL 模式的 elicitation：把用户引到一个地址做带外交互（登录、授权、填密钥）。
   规范：密钥与凭据 **MUST** 走 URL 模式，不许用 form 模式收。`accept` 只表示用户同意前往，
   不表示办完了——结果在重试时由 server 自己核对。"
  [{:keys [url message]}]
  (when-not (and (string? url) (not (str/blank? url)))
    (throw (ex-info "URL 模式的 elicitation 需要 :url" {:url url})))
  (elicitation-request (cond-> {"mode" "url" "url" url}
                         message (assoc "message" message))))

(defn sampling-request
  "`InputRequiredResult.inputRequests` 里的一项：请求客户端做 model sampling。"
  [params]
  (when-not (map? params)
    (throw (ex-info "sampling params 必须是 map" {:params params})))
  {"method" (p/method :sampling-create) "params" params})

(defn roots-request
  "`InputRequiredResult.inputRequests` 里的一项：请求客户端列 roots。"
  [params]
  (when-not (map? params)
    (throw (ex-info "roots params 必须是 map" {:params params})))
  {"method" (p/method :roots-list) "params" params})

(defn input-required
  "工具 / 资源 / prompt handler 用这个值表示“还差补充输入”。

   `:requests` 的 key 是 server 指定的 string id；`:state` 是调用方提供的 opaque
   string——本模块**不做签名**，会把重试里的 requestState 当 attacker-controlled。
   返回的是普通 wire map；dispatcher 靠 `resultType` 识别。"
  [{:keys [requests state]}]
  (when-not (or (seq requests) (string? state))
    (throw (ex-info "input-required 需要 :requests 或 :state" {})))
  (when (and requests (not (map? requests)))
    (throw (ex-info ":requests 必须是 map" {:requests requests})))
  (doseq [[id request] requests]
    (when-not (string? id)
      (throw (ex-info "input request 的 id 必须是 string" {:id id})))
    (when-not (and (map? request)
                   (contains? mrtr-methods (get request "method"))
                   (map? (get request "params")))
      (throw (ex-info "input request 必须是 elicitation / sampling / roots 请求"
                      {:id id :request request}))))
  (when (and (some? state) (not (string? state)))
    (throw (ex-info ":state 必须是 string" {:state state})))
  (cond-> {"resultType" "input_required"}
    (seq requests) (assoc "inputRequests" requests)
    (some? state) (assoc "requestState" state)))

(defn- required-capabilities
  "一份 `input_required` 结果要求客户端具备哪些能力（按 `inputRequests` 里的方法算）。
   → 缺的能力路径（字符串）列表；都有 ⇒ []。"
  [result client-caps]
  (let [;; wire 上来的是字符串键；loopback 传输直接给 Clojure 值时可能是关键字键 —— 两种都认
        strs (fn strs [v] (if (map? v) (into {} (map (fn [[k x]] [(if (keyword? k) (name k) (str k)) (strs x)])) v) v))
        client-caps (strs client-caps)
        cap (fn [& path] (get-in client-caps (vec path)))
        has? (fn [& path] (some? (apply cap path)))]
    (->> (vals (get result "inputRequests"))
         (keep (fn [req]
                 (condp = (get req "method")
                   (p/method :elicitation-create)
                   (cond (not (has? "elicitation")) "elicitation"
                         ;; 空对象 = 只支持 form；URL 模式要显式声明
                         (and (= "url" (get-in req ["params" "mode"])) (not (has? "elicitation" "url"))) "elicitation.url"
                         (and (not= "url" (get-in req ["params" "mode"]))
                              (seq (cap "elicitation")) (not (has? "elicitation" "form"))) "elicitation.form")
                   (p/method :sampling-create) (when-not (has? "sampling") "sampling")
                   (p/method :roots-list) (when-not (has? "roots") "roots")
                   nil)))
         distinct vec)))

;;; ============================================================
;;; requestState 的完整性
;;; ============================================================

(defn request-state-codec
  "`requestState` 的签名编解码（HMAC-SHA256）。

   规范：`requestState` 对客户端不透明，**它影响授权或业务逻辑时 MUST 做完整性保护** ——
   重试里带回来的那一份是客户端可改的。本模块仍不替 handler 决定状态里放什么，只提供这对函数：

   - `(:encode codec) data`  → 字符串（`<base64url JSON>.<base64url 签名>`）
   - `(:decode codec) s`     → data；签名不对 / 形状不对 / 不是字符串 ⇒ nil（**不抛**：当作没带状态处理）

   `secret` 是字符串或 byte[]，至少 16 字节；多实例部署要共用同一把。"
  [secret]
  (let [^bytes key-bytes (if (string? secret) (.getBytes ^String secret StandardCharsets/UTF_8) secret)
        _ (when (or (nil? key-bytes) (< (alength key-bytes) 16))
            (throw (ex-info "request-state-codec 的 secret 至少 16 字节" {})))
        b64 (.withoutPadding (Base64/getUrlEncoder))
        sign (fn ^bytes [^bytes payload]
               (let [mac (Mac/getInstance "HmacSHA256")]
                 (.init mac (SecretKeySpec. key-bytes "HmacSHA256"))
                 (.doFinal mac payload)))]
    {:encode (fn [data]
               (let [payload (.getBytes ^String (json/generate-string data) StandardCharsets/UTF_8)]
                 (str (.encodeToString b64 payload) "." (.encodeToString b64 (sign payload)))))
     :decode (fn [s]
               (when (string? s)
                 (let [[p* sig* & more] (str/split s #"\.")]
                   (when (and p* sig* (empty? more))
                     (try
                       (let [payload (.decode (Base64/getUrlDecoder) ^String p*)
                             sig (.decode (Base64/getUrlDecoder) ^String sig*)]
                         ;; 定长比较：别让比较时间泄露签名的前缀
                         (when (MessageDigest/isEqual ^bytes (sign payload) ^bytes sig)
                           (json/parse-string (String. payload StandardCharsets/UTF_8))))
                       (catch IllegalArgumentException _ nil)
                       (catch com.fasterxml.jackson.core.JsonProcessingException _ nil))))))}))

(defn server
  "构造一个 server（**纯值**，没有连接、没有线程）。

   - `:name` / `:version`  自报家门（`Implementation`）；另可给 `:title` / `:description` /
                           `:website-url` / `:icons`（都只用于显示）
   - `:skills`             Skills 扩展（SEP-2640）：skill 定义的数组，或**零参函数**（每次请求现取，
                           给目录会变的宿主）。定义形状见 `mcp.skills/skill`。给了就自动声明扩展与 `resources`
   - `:complete`           `completion/complete` 的 handler：`(fn [{:keys [ref argument context]}] {:values […]})`
   - `:methods`            扩展方法：`{\"vendor/op\" (fn [params server] result)}`。内建方法优先；
                           handler 返回结果 map，或 `(method-error code message)` 表示协议错误
   - `:instructions`       用法说明，客户端可能塞进 system prompt
   - `:tools`              内联工具数组 `{:name :description :parameters :handler}`，
                           `:handler` 是 `(fn [args ctx] result)`——**与 clj-agent 的
                           内联工具同形**，所以现成的工具直接放进来就能暴露出去
   - `:resources`          `[{:uri :name :description :mimeType :read (fn [uri] contents)}]`
   - `:prompts`            `[{:name :description :arguments :get (fn [args] messages)}]`
   - `:ctx`                传给工具 handler 的第二个参数（缺省 `{}`）
   - `:subscriptions`      变更源声明：四个 filter key + `:events` 函数；没有就拒绝 listen。
                           `:events` 收 `{:id :filter :closed}`（`:closed` 是流结束信号 `CompletableFuture`，可能为 nil）
   - `:notifier`           `mcp.notifier/notifier` 建的广播 hub：给了就由它当 `:events`（没写 `:subscriptions` 时
                           缺省接受 toolsListChanged，有提示词 / 资源时再加对应的那几类），legacy 客户端也能收到推送
                           （HTTP GET 推送流、stdio）。宿主调 `notifier/tools-changed!` 通知所有监听者
   - `:expose-error-messages?` 工具抛异常时，把**异常消息**也回给客户端（缺省 `false`）
   - `:on-tool-error`      `(fn [{:keys [tool args exception ctx]}] …)`：工具抛异常时由宿主决定回什么——回字符串 ⇒
                           一块 text 的 `isError` 结果；回 map ⇒ 当 `CallToolResult` 原样回（没写 `isError` 就补 true）；
                           回 nil ⇒ 缺省行为。钩子自己抛 ⇒ 缺省行为
   - `:log`                日志去向：缺省 nil = timbre；`false` = 不打；`(fn [level message data])` = 交给宿主
                           （宿主是 TUI 时 timbre 往终端打会花屏）。`level` 是 `:warn` / `:error` / `:info`

   ## 为什么异常消息默认不外泄

   server 的对面是**外部客户端**，而异常消息里常有路径、内部结构、上游 URL 与
   request-id。缺省只回**异常类名**（够模型判断「该不该换个说法重试」），完整消息
   记进 server 日志。本地开发要看细节，把 `:expose-error-messages?` 打开——
   这是一次**显式**的取舍，不是偷偷做的决定。"
  [{:keys [name version tools resources prompts instructions ctx subscriptions
           resource-templates cache-hints extensions expose-error-messages?
           title description website-url icons methods complete
           on-tool-error log] hub :notifier
    :or {name "clj-agent-mcp" version "0.3"}
    skill-defs :skills}]
  (when (and hub (not (notifier/notifier? hub)))
    (throw (ex-info ":notifier 要用 mcp.notifier/notifier 建" {:notifier hub})))
  (when (and on-tool-error (not (fn? on-tool-error)))
    (throw (ex-info ":on-tool-error 必须是函数" {})))
  (when-not (or (nil? log) (false? log) (fn? log))
    (throw (ex-info ":log 只能是 nil / false / 函数" {:log log})))
  {:info (cond-> {:name name :version version}
           title (assoc :title title)
           description (assoc :description description)
           website-url (assoc :websiteUrl website-url)
           (seq icons) (assoc :icons (vec icons)))
   ;; 数组在装配期就规范化（定义有错当场抛）；函数留到请求时现取
   :skills (cond (nil? skill-defs) nil
                 (fn? skill-defs) skill-defs
                 :else (skills/catalog skill-defs))
   :complete complete
   :methods (when methods
              (into {} (map (fn [[k f]]
                              (when-not (fn? f) (throw (ex-info ":methods 的值必须是函数" {:method k})))
                              [(if (keyword? k) (subs (str k) 1) (str k)) f]))
                    methods))
   :instructions instructions
   ;; 扩展是**声明**，不是运行时钩子。keyword id 统一转成 wire 里的字符串 id。
   :extensions (when extensions
                 (into {} (map (fn [[id settings]]
                                 [(if (keyword? id) (subs (str id) 1) (str id))
                                  (or settings {})]))
                       extensions))
   :expose-error-messages? (boolean expose-error-messages?)
   :ctx (or ctx {})
   :notifier hub
   :on-tool-error on-tool-error
   :log log
   :subscriptions (cond
                    (nil? hub) subscriptions
                    ;; 有 hub：没给 :events 就由 hub 供事件；没给 filter 就按手上有什么来接受
                    :else (cond-> (or subscriptions
                                      {:tools-list-changed true
                                       :prompts-list-changed (boolean (seq prompts))
                                       :resources-list-changed (boolean (or (seq resources) skill-defs))
                                       :resource-subscriptions (vec (keep :uri resources))})
                            (not (:events subscriptions))
                            (assoc :events (fn [{:keys [filter closed]}]
                                             (notifier/subscribe hub filter closed)))))
   :tools (vec tools)
   :resources (vec resources)
   :resource-templates (vec resource-templates)
   :prompts (vec prompts)
   :cache-hints (normalize-cache-hints cache-hints)
   :tools-by-name (into {} (map (fn [t] [(some-> (:name t) clojure.core/name) t])) tools)
   :resources-by-uri (into {} (map (juxt :uri identity)) resources)
   :prompts-by-name (into {} (map (fn [t] [(clojure.core/name (:name t)) t])) prompts)})

(defn capabilities
  "只报**真有东西**的那几位。空的工具表还报 `tools` 是谎报能力位——客户端会照着
   去 `tools/list`，拿回一个空数组，然后不知道该怪谁。

   `listChanged`：只在真推得出去时报。modern（`server/discover`，缺省 arity）看 `:subscriptions` 接受哪几类；
   legacy（`initialize`）只认 `:notifier`——legacy 的推送走 GET 推送流 / stdio，那条路只有 hub 供得上事件。

   键一律是**关键字**（cheshire 编出来就是 wire 名）。宿主要改这份 map，就用关键字键改——再 assoc 一个同名的
   字符串键，JSON 里会出现两个 `\"tools\"`。"
  ([s] (capabilities s :modern))
  ([s era]
  (let [skills? (some? (:skills s))
        ;; 给了 :skills 就替调用方把扩展声明好（声明了扩展却不答 skills/* 才是坑）；显式写的设置优先
        extensions (cond-> (:extensions s)
                     (and skills? (not (contains? (:extensions s) skills/extension-id)))
                     (assoc skills/extension-id (skills/extension-settings)))
        subs (:subscriptions s)
        push? (if (= :legacy era) (some? (:notifier s)) (some? subs))
        changed (fn [k] (if (and push? (true? (get subs k))) {:listChanged true} {}))]
    (cond-> {}
      (seq (:tools s)) (assoc :tools (changed :tools-list-changed))
      ;; Skills 扩展要求同时声明 resources（skill 文件就是资源）
      (or (seq (:resources s)) skills?) (assoc :resources (changed :resources-list-changed))
      (seq (:prompts s)) (assoc :prompts (changed :prompts-list-changed))
      (:complete s) (assoc :completions {})
      ;; 空设置也必须发 `{}`：声明“我认识这个扩展”和声明设置是两件事
      (some? extensions) (assoc :extensions extensions)))))

;;; ============================================================
;;; cache hints
;;; ============================================================

(def ^:private cache-scopes #{:public :private})

(defn- validate-cache-hint
  "装配期校验：错误的 TTL / scope 当场抛，而不是等第一条请求静默变成不可缓存。"
  [hint where]
  (when-not (map? hint)
    (throw (ex-info "cache hint 必须是 map" {:where where :hint hint})))
  (let [ttl (:ttl-ms hint)
        scope (:cache-scope hint)]
    (when-not (and (int? ttl) (not (neg? ttl)))
      (throw (ex-info "cache hint 的 :ttl-ms 必须是非负整数"
                      {:where where :ttl-ms ttl})))
    (when-not (contains? cache-scopes scope)
      (throw (ex-info "cache hint 的 :cache-scope 必须是 :public / :private"
                      {:where where :cache-scope scope}))))
  hint)

(defn- normalize-cache-hints
  [cfg]
  (when cfg
    (when-not (map? cfg)
      (throw (ex-info ":cache-hints 必须是 map" {:cache-hints cfg})))
    (let [{:keys [default ops resources]} cfg
          op-key (fn [k]
                   (if (keyword? k) (p/method k) (str k)))
          validate (fn [m kind]
                     (when m
                       (when-not (map? m)
                         (throw (ex-info (str ":cache-hints/" kind " 必须是 map")
                                         {:kind kind :value m})))
                       (into {}
                             (map (fn [[k v]]
                                    [(cond
                                       (= :ops kind) (op-key k)
                                       (= :resources kind) (if (string? k)
                                                             k
                                                             (throw (ex-info
                                                                     "resource cache hint key 必须是 URI string"
                                                                     {:kind kind :key k})))
                                       :else k)
                                     (validate-cache-hint v [kind k])]))
                             m)))]
      {:default (validate-cache-hint (or default {:ttl-ms 0 :cache-scope :private})
                                     :default)
       :ops (or (validate ops :ops) {})
       :resources (or (validate resources :resources) {})})))

(defn- cache-hint-for
  "最具体优先：resource URI > operation > default > conservative zero/private。"
  [s method params]
  (let [hints (or (:cache-hints s) {:default {:ttl-ms 0 :cache-scope :private}
                                    :ops {} :resources {}})]
    (or (when (= method (p/method :resources-read))
          (get (:resources hints) (get params "uri")))
        (get (:ops hints) method)
        (:default hints)
        {:ttl-ms 0 :cache-scope :private})))

(defn- with-cache-hint
  "把解析好的 hint 变成 wire 字段。仅 modern 入口调用，legacy 结果永远不加。"
  [s method params result]
  (if (p/input-required? result)
    result
    (let [{:keys [ttl-ms cache-scope]} (cache-hint-for s method params)]
      (assoc result "ttlMs" ttl-ms "cacheScope" (name cache-scope)))))

;;; ============================================================
;;; 结果构造
;;; ============================================================

(defn- text-content [s] [{"type" "text" "text" (str s)}])

(defn- tool-result
  "工具返回值 → `CallToolResult`。

   字符串 → 一块 text；map / 向量 → 既给 `structuredContent` 也给一块 text
   （老客户端只认 content，新客户端优先读 structured——两个都给才两边都对）。"
  [v]
  (cond
    (string? v) {"content" (text-content v)}
    (nil? v) {"content" (text-content "")}
    (or (map? v) (sequential? v))
    (cond-> {"content" (text-content (p/encode v)) "structuredContent" v}
      ;; handler 可以带 per-result `_meta`；server identity 的覆盖在 result-response
      (and (map? v) (contains? v "_meta")) (assoc "_meta" (get v "_meta")))
    :else {"content" (text-content v)}))

(defn- tool-error-result
  "工具**自己失败了** → `isError: true`，**不是** JSON-RPC 错误。

   这条区分是协议要求的，也确实有用：协议错误是「我们之间说话出了问题」，
   工具错误是「活没干成」——后者要回给模型让它换个说法再试，前者不该到模型那儿。"
  [msg] {"content" (text-content msg) "isError" true})

;;; ============================================================
;;; 派发
;;; ============================================================

(defn- tool->wire
  [t]
  (cond-> {"name" (name (:name t))
           "description" (or (:description t) "")
           "inputSchema" (or (:parameters t) (:input_schema t)
                             {"type" "object" "properties" {}})}
    (:output-schema t) (assoc "outputSchema" (:output-schema t))
    ;; 显示名的取用顺序是 title → annotations.title → name；annotations 只是提示，客户端不该当真
    (:title t) (assoc "title" (:title t))
    (:annotations t) (assoc "annotations" (:annotations t))
    (seq (:icons t)) (assoc "icons" (vec (:icons t)))
    (:_meta t) (assoc "_meta" (:_meta t))))

(defn- resource->wire
  [r]
  (cond-> {"uri" (:uri r) "name" (or (:name r) (:uri r))}
    (:title r) (assoc "title" (:title r))
    (:description r) (assoc "description" (:description r))
    (:mimeType r) (assoc "mimeType" (:mimeType r))
    (:annotations r) (assoc "annotations" (:annotations r))
    (some? (:size r)) (assoc "size" (:size r))
    (seq (:icons r)) (assoc "icons" (vec (:icons r)))
    (:_meta r) (assoc "_meta" (:_meta r))))

(defn- prompt->wire
  [p*]
  (cond-> {"name" (name (:name p*))}
    (:title p*) (assoc "title" (:title p*))
    (:description p*) (assoc "description" (:description p*))
    (:arguments p*) (assoc "arguments" (:arguments p*))
    (seq (:icons p*)) (assoc "icons" (vec (:icons p*)))
    (:_meta p*) (assoc "_meta" (:_meta p*))))

(defn- resource-template->wire
  [r]
  (cond-> {"uriTemplate" (:uri-template r) "name" (or (:name r) (:uri-template r))}
    (:title r) (assoc "title" (:title r))
    (:description r) (assoc "description" (:description r))
    (:mimeType r) (assoc "mimeType" (:mimeType r))
    (:annotations r) (assoc "annotations" (:annotations r))
    (seq (:icons r)) (assoc "icons" (vec (:icons r)))
    (:_meta r) (assoc "_meta" (:_meta r))))

(defn method-error
  "扩展方法（`:methods`）的 handler 用它表示**协议错误**：`code` 是 `protocol/error-codes` 的键或整数。"
  [code message]
  {::error [code message]})

(defn- skill-catalog
  "这次请求用的 skill 目录：数组是装配期规范化好的；函数现取现规范化（定义有错在这里抛，按内部错误回）。"
  [s]
  (let [src (:skills s)]
    (cond (nil? src) nil
          (fn? src) (skills/catalog (src))
          :else src)))

(defn- discover-result
  "`server/discover`：**服务端 MUST 实现**。客户端靠它一次问清「你支持哪些版本、
   有什么能力」，从而不需要握手。

   `ttlMs` 与 `cacheScope` 是必填字段；缺省给「立刻过期 + 私有」——**不缓存**是
   安全的默认，声明可缓存却变了才是坑。"
  [s]
  (cond-> {"supportedVersions" supported-versions
           "capabilities" (capabilities s)
           "ttlMs" 0
           "cacheScope" "private"}
    (:instructions s) (assoc "instructions" (:instructions s))))

(defn- accepted-subscription-filter
  "请求 filter ∩ server 明确 opt-in 的 filter。server MUST NOT 发未请求的类型。"
  [s requested]
  (when-let [cfg (:subscriptions s)]
    (let [supported (p/normalize-filters
                     (select-keys cfg
                                  [:tools-list-changed :prompts-list-changed
                                   :resources-list-changed :resource-subscriptions]))
          requested* (p/normalize-filters requested)
          resource-uris (set (get requested* "resourceSubscriptions"))
          accepted (cond-> {}
                     (and (get supported "toolsListChanged")
                          (get requested* "toolsListChanged"))
                     (assoc "toolsListChanged" true)

                     (and (get supported "promptsListChanged")
                          (get requested* "promptsListChanged"))
                     (assoc "promptsListChanged" true)

                     (and (get supported "resourcesListChanged")
                          (get requested* "resourcesListChanged"))
                     (assoc "resourcesListChanged" true)

                     (and (seq (get supported "resourceSubscriptions"))
                          (seq resource-uris))
                     (assoc "resourceSubscriptions"
                            (->> (get supported "resourceSubscriptions")
                                 (filter resource-uris)
                                 sort vec)))]
      (when (seq accepted) accepted))))

(defn subscriptions-listen!
  "`subscriptions/listen` 的服务端 seam：**不启动线程、不注册全局表**。

   `:subscriptions` 配置支持四个 wire 能力位；`:events` 是
   `(fn [{:keys [id filter closed]}])`，返回 finite/infinite sequence 的 wire notification
   （`closed` 是这条流结束的信号，可能为 nil；无限序列应在它完成时结束，否则断开的流收不了尾）。
   返回的 record 由 web 层决定怎么流式；`serve-subscription!` 是通用 owner（HTTP 端点与 stdio 都用它）。
   record 的 `:events` 是 `(fn ([]) ([{:keys [closed]}]))`。"
  [s msg]
  (let [id (get msg "id")
        accepted (accepted-subscription-filter s (get-in msg ["params" "notifications"]))]
    (if-not accepted
      {::error [:invalid-params "subscriptions/listen 没有 server 支持的 filter"]}
      (let [events (get-in s [:subscriptions :events])]
        (when-not (fn? events)
          (throw (ex-info "subscriptions 配置需要 :events 函数" {})))
        (->Subscription true id accepted
                        (fn
                          ([] (map (fn [event] (p/with-subscription-id event id))
                                   (events {:id id :filter accepted})))
                          ([{:keys [closed]}]
                           (map (fn [event] (p/with-subscription-id event id))
                                (events (cond-> {:id id :filter accepted}
                                          closed (assoc :closed closed))))))
                        (-> (p/result-response id {}
                                                {:protocol-version (p/protocol-version-of msg)
                                                 :server-info (:info s)})
                            (p/with-result-subscription-id id)))))))

(defn serve-subscription!
  "把 `Subscription` **边取边写**到 `write!`：ack → events（来一条写一条）→ graceful close response。
   阻塞到事件序列结束或流被关掉；返回写出的帧数。

   - 事件源在写 ack **之前**就取好（hub 在这一刻登记）：ack 之后的变化不会漏；
   - `opts` 的 `:closed`（`CompletableFuture`）是这条流的结束信号：对端断开 / 停机时由 owner 完成，
     这里看到它完成就不再写（graceful close 也不写——写不出去了）；不给就自建一个。返回前总会完成它（hub 据此注销）；
   - `write!` 回 `false` 或抛异常 ⇒ 当作对端走了：完成 `:closed`、停（异常照抛）。回别的值照常继续。"
  ([subscription write!] (serve-subscription! subscription write! nil))
  ([subscription write! {:keys [closed]}]
   (when-not (instance? Subscription subscription)
     (throw (ex-info "serve-subscription! 只接受 server/Subscription" {})))
   (let [{:keys [id filter events close-result]} subscription
         ^CompletableFuture closed (or closed (CompletableFuture.))
         evs (events {:closed closed})
         n (volatile! 0)
         emit! (fn [frame]
                 (let [r (try (write! frame)
                              (catch Throwable t (.complete closed true) (throw t)))]
                   (vswap! n inc)
                   (when (false? r) (.complete closed true))))]
     (try
       (emit! (p/subscription-acknowledged id filter))
       (loop [xs evs]
         (when-not (.isDone closed)
           (when-let [xs (seq xs)]
             (when-not (.isDone closed)
               (emit! (first xs))
               (recur (rest xs))))))
       (when-not (.isDone closed)
         (emit! close-result))
       @n
       (finally (.complete closed true))))))

(defn legacy-events
  "legacy 客户端（2025-11-25 及更早）的推送事件源：`:notifier` 上登记一个收全部通知的监听者，回它的阻塞事件序列；
   没配 `:notifier` ⇒ nil（这台 server 没有推送）。`closed` 完成 ⇒ 注销、序列结束。
   HTTP 端点的 GET 推送流与 `stdio-server!` 用它；自己写传输的宿主也可以。"
  [s closed]
  (when-let [hub (:notifier s)]
    (notifier/subscribe hub :legacy closed)))

(defn call-tool-result
  "工具 handler 想**自己组** `CallToolResult`（`isError`、多块 content、自带 structuredContent）时，用它包一下返回值：
   原样回给客户端，不再经缺省的「字符串 ⇒ text、map ⇒ structuredContent」包装。"
  [result]
  (when-not (map? result)
    (throw (ex-info "call-tool-result 要一个 CallToolResult map" {:result result})))
  (vary-meta result assoc ::call-tool-result true))

(defn- log!
  "按 `:log` 选项打日志：nil ⇒ timbre；false ⇒ 不打；函数 ⇒ 交给宿主（宿主的函数抛了也不影响请求）。"
  [s level message data]
  (let [l (:log s)]
    (cond
      (false? l) nil
      (fn? l) (try (l level message data) (catch Throwable _ nil))
      :else (case level
              :error (log/error message (pr-str data))
              :info (log/info message (pr-str data))
              (log/warn message (pr-str data))))))

(defn- call-tool!
  [s params]
  (let [nm (get params "name")
        args (cond-> (or (get params "arguments") {})
               ;; MRTR retry 的补充输入在 params 顶层；handler 只看 arguments，
               ;; 所以这里把这两个协议字段投影给应用层
               (contains? params "inputResponses")
               (assoc "inputResponses" (get params "inputResponses"))

               (contains? params "requestState")
               (assoc "requestState" (get params "requestState")))
        tool (get (:tools-by-name s) nm)]
    (if-not tool
      ;; 工具不存在是**协议错误**（客户端叫了个不存在的名字），不是工具失败
      {::error [:invalid-params (str "未知工具: " nm)]}
      (try
        (let [v ((:handler tool) args (:ctx s))]
          ;; MRTR 结果必须作为 Result 返回，不能被 tool-result 塞进 structuredContent
          (cond
            (p/input-required? v) v
            (::call-tool-result (meta v)) (with-meta v nil)
            :else (tool-result v)))
        (catch Throwable t
          ;; 完整消息**只进日志**；回给客户端的默认只有类名（见 `server` 的 docstring）
          (log! s :warn "MCP server 工具抛异常" {:tool nm :exception (.getName (class t)) :message (.getMessage t)})
          (or (when-let [f (:on-tool-error s)]
                (try
                  (let [r (f {:tool nm :args args :exception t :ctx (:ctx s)})]
                    (cond
                      (string? r) (tool-error-result r)
                      (map? r) (cond-> r (not (contains? r "isError")) (assoc "isError" true))
                      :else nil))
                  (catch Throwable t2
                    (log! s :warn "MCP server :on-tool-error 钩子抛异常" {:tool nm :message (.getMessage t2)})
                    nil)))
              (tool-error-result
               (if (:expose-error-messages? s)
                 (str "工具执行失败: " (.getName (class t)) ": " (.getMessage t))
                 (str "工具执行失败: " (.getName (class t)) "（详情见 server 日志）")))))))))

(defn- read-resource!
  [s params]
  (let [uri (get params "uri")
        r (get (:resources-by-uri s) uri)]
    (if-not r
      ;; skill 文件走标准的 resources/read（扩展没有专用的读法）
      (or (some-> (skill-catalog s) (skills/read-result uri))
          ;; 规范：资源不存在用 `-32602`（老版本的 `-32002` 已作废，不再发）
          {::error [:invalid-params (str "未知资源: " uri)]})
      (let [v ((:read r) uri)]
        (if (p/input-required? v)
          v
          {"contents" [(cond-> {"uri" uri}
                         (:mimeType r) (assoc "mimeType" (:mimeType r))
                         true (assoc "text" (str v)))]})))))

(defn- get-prompt!
  [s params]
  (let [nm (get params "name")
        pr (get (:prompts-by-name s) nm)]
    (if-not pr
      {::error [:invalid-params (str "未知提示词: " nm)]}
      (let [v ((:get pr) (or (get params "arguments") {}))]
        (cond
          (p/input-required? v) v
          (:description pr) (cond-> {"messages" v}
                              (:description pr) (assoc "description" (:description pr)))
          :else {"messages" v})))))

(defn- complete!
  "`completion/complete`：handler 回 `{:values […] :total n :hasMore bool}`（键可以是关键字或字符串）。
   规范：一次最多 100 个候选，多出来的截掉并标 `hasMore`。"
  [s params]
  (let [v ((:complete s) {:ref (get params "ref")
                          :argument (get params "argument")
                          :context (get params "context")})
        g (fn [k] (or (get v k) (get v (name k))))
        values (mapv str (or (g :values) []))
        capped (vec (take 100 values))]
    {"completion" (cond-> {"values" capped}
                    (some? (g :total)) (assoc "total" (g :total))
                    (or (g :hasMore) (> (count values) 100)) (assoc "hasMore" true))}))

(defn- skills-dispatch
  "Skills 扩展的三个方法；没配 `:skills` ⇒ nil（落到「未知方法」）。"
  [s method params]
  (when (some? (:skills s))
    (condp = method
      skills/method-list
      (or (skills/list-result (skill-catalog s) {:cursor (get params "cursor")})
          {::error [:invalid-params "skills/list 的 cursor 认不出"]})

      skills/method-get
      (let [uri (get params "uri")]
        (or (when (string? uri) (skills/get-result (skill-catalog s) uri))
            {::error [:invalid-params (str "No skill is served at " uri)]}))

      skills/method-directory-read
      (let [uri (get params "uri")]
        (or (when (string? uri) (skills/directory-result (skill-catalog s) uri))
            {::error [:invalid-params (str uri " is not a directory resource")]}))

      nil)))

(defn- dispatch
  "方法 → 结果 map，或 `{::error [code message]}`。**不关心时代**——时代只影响
   信封（`_meta` 校验与 `resultType`），不影响每个方法做什么。"
  [s method params]
  (condp = method
    "server/discover"  (discover-result s)
    "tools/list"       {"tools" (mapv tool->wire (:tools s))}
    "tools/call"       (call-tool! s params)
    "resources/list"   {"resources" (into (mapv resource->wire (:resources s))
                                           (some-> (skill-catalog s) skills/resources))}
    "resources/templates/list" {"resourceTemplates" (mapv resource-template->wire
                                                          (:resource-templates s))}
    "resources/read"   (read-resource! s params)
    "prompts/list"     {"prompts" (mapv prompt->wire (:prompts s))}
    "prompts/get"      (get-prompt! s params)
    (or (when (and (= method (p/method :completion-complete)) (:complete s))
          (complete! s params))
        (skills-dispatch s method params)
        ;; 扩展方法：内建的都没接住才轮到它
        (when-let [f (get (:methods s) method)]
          (let [r (f params s)]
            (if (map? r) r {::error [:internal-error (str "扩展方法 " method " 没有返回结果对象")]})))
        {::error [:method-not-found (str "未知方法: " method)]})))

;;; ============================================================
;;; 信封校验
;;; ============================================================

(defn- param-header-error
  [id header message]
  (p/error-response id :header-mismatch
                    (str "Header mismatch: " message)
                    {:mismatch {:header header}}))

(defn- check-param-headers
  "`tools/call` 的 body/header 一致性。headers getter 的键必须是小写 HTTP 名。"
  [s msg headers]
  (let [id (get msg "id")
        tool-name (get-in msg ["params" "name"])
        args (get-in msg ["params" "arguments"])
        tool (get (:tools-by-name s) tool-name)
        schema (or (:parameters tool) (:input_schema tool)
                   {"type" "object" "properties" {}})
        {:keys [reason declarations]} (p/header-declarations-result schema)]
    (when (seq declarations)
      (let [declared (into #{}
                           (map #(str "mcp-param-" (str/lower-case (:header-name %))))
                           declarations)]
        (or
         (some (fn [[header value]]
                 (when (and (str/starts-with? header "mcp-param-")
                            (not (contains? declared header)))
                   (let [suffix (subs header (count "mcp-param-"))]
                     (param-header-error id (str "Mcp-Param-" suffix)
                                         (str header " 没有对应的 x-mcp-header 声明")))))
               headers)
         (some (fn [{:keys [path header-name type]}]
                 (let [header (str "Mcp-Param-" header-name)
                       key (str/lower-case header)
                       value (get headers key)
                       decoded (when value (p/decode-header-value value))
                       raw (reduce (fn [node k]
                                     (if (map? node) (get node k) ::absent))
                                   (or args {}) path)]
                   (cond
                     (or (= raw ::absent) (nil? raw))
                     nil

                     (map? raw)
                     (param-header-error id header
                                         (str header " 对应的参数不能是对象"))

                     (sequential? raw)
                     (param-header-error id header
                                         (str header " 对应的参数不能是数组"))

                     (and (= "integer" type)
                          (or (not (integer? raw))
                              (not (<= (- 1 (bit-shift-left 1 53)) raw
                                       (- (bit-shift-left 1 53) 1)))))
                     (when value
                       (param-header-error
                        id header
                        (str header " 对应的参数值没有 HTTP 镜像形态")))

                     (nil? value)
                     (param-header-error
                      id header
                      (str "请求体带 " (pr-str raw) "，但缺少 " header))

                     (nil? decoded)
                     (param-header-error
                      id header
                      (str header " 是非法的 Base64 sentinel 值"))

                     :else
                     (let [matches?
                           (if (= "integer" type)
                             (and (re-matches #"-?\d+(\.\d+)?" decoded)
                                  (= (bigdec decoded) (bigdec raw)))
                             (= decoded (str raw)))]
                       (when (not matches?)
                         (param-header-error
                          id header
                          (str header " 解码值 " decoded
                               " 与请求体 " (pr-str raw) " 不一致")))))))
               declarations)
         (some (fn [[header value]]
                 (when (str/starts-with? header "mcp-param-")
                   (let [trimmed (str/trim value)
                         unsafe? (or (not= value trimmed)
                                     (some (fn [c] (or (< c 0x20) (> c 0x7e)))
                                           (map int value)))]
                     (when unsafe?
                       (param-header-error id header
                                           (str header " 含 HTTP 不安全字符"))))))
               headers)
         (when (and reason (not= reason "duplicate"))
           (log! s :warn "MCP tools/call 的 x-mcp-header schema 非法" {:tool tool-name :reason reason})
           nil))))))

(defn check-headers
  "HTTP 层用：头与信封是否一致。一致返回 nil，不一致返回一条 `-32020` 错误响应。

   给出 MCP server map 的三参 arity 还会校验 SEP-2243 的 `Mcp-Param-*`；
   保留两参 arity 是老 web 层的兼容入口。先做标准头，再做参数镜像头。

   **只有传输层看得见头**，所以这条校验不能藏在 `handle-message` 里；但规则属于
   协议，所以也不能让每个 web 层各写一遍。折中就是这个函数：web 层拿到请求后
   先过一遍它，再把 body 交给 `handle-message`。

   `headers` 是**小写键**的 map（HTTP 头大小写不敏感，Ring 也给小写）。

   modern **请求**缺必填头也算 `-32020`：无状态协议不能靠 body 半猜半撞。
   `Mcp-Name` 只在方法真的有路由目标时必填；通知没有 POST 语义，豁免缺失检查。"
  ([msg headers] (check-headers nil msg headers))
  ([s msg headers]
  (let [id (get msg "id")
        h (fn [k] (get headers k))
        pv (p/protocol-version-of msg)
        method (get msg "method")
        rname (p/routing-name msg)
        mismatch (cond
                   (and (p/modern? pv) (some? id) (str/blank? (h "mcp-protocol-version")))
                   "缺少 MCP-Protocol-Version 头"

                   (and (p/modern? pv) (some? id) (str/blank? (h "mcp-method")))
                   "缺少 Mcp-Method 头"

                   (and (p/modern? pv) (some? id) rname (str/blank? (h "mcp-name")))
                   (str "缺少 Mcp-Name 头（目标: " rname "）")

                   (and pv (h "mcp-protocol-version") (not= pv (h "mcp-protocol-version")))
                   (str "MCP-Protocol-Version 头 (" (h "mcp-protocol-version")
                        ") 与信封里的版本 (" pv ") 不一致")

                   (and method (h "mcp-method") (not= method (h "mcp-method")))
                   (str "Mcp-Method 头 (" (h "mcp-method") ") 与 method (" method ") 不一致")

                   (and rname (h "mcp-name") (not= rname (h "mcp-name")))
                   (str "Mcp-Name 头 (" (h "mcp-name") ") 与目标 (" rname ") 不一致"))]
    (if mismatch
      (p/error-response id :header-mismatch mismatch)
      (when (and s (= (get msg "method") (p/method :tools-call)))
        (check-param-headers s msg headers))))))

(defn- modern-request?
  "带 modern `_meta` 形状的请求。

   只要 `_meta` 存在就进入校验——否则缺 `protocolVersion` 会被错当 legacy，
   而 malformed modern envelope 必须回 `-32602`。完全没有 `_meta` 才是 legacy。"
  [msg] (map? (get-in msg ["params" "_meta"])))

(defn- validate-modern
  "modern 侧的必填校验。过了返回 nil，没过返回一条错误响应。"
  [msg]
  (let [id (get msg "id")
        m (get-in msg ["params" "_meta"])
        pv (get m p/meta-protocol-version)
        caps (get m p/meta-client-caps)]
    (cond
      (or (not (map? m)) (not (contains? m p/meta-client-caps)))
      (p/error-response id :invalid-params
                        (str "缺少必填的 _meta/" p/meta-client-caps))

      (not (map? caps))
      (p/error-response id :invalid-params
                        (str "_meta/" p/meta-client-caps " 必须是对象"))

      (not (string? pv))
      (p/error-response id :invalid-params
                        (str "_meta/" p/meta-protocol-version " 必须是非空字符串"))

      (str/blank? pv)
      (p/error-response id :invalid-params
                        (str "_meta/" p/meta-protocol-version " 必须是非空字符串"))

      (not (some #{pv} supported-versions))
      (p/unsupported-version-error id pv supported-versions))))

;;; ============================================================
;;; 入口
;;; ============================================================

(defn- initialize-result
  "legacy 握手的回执。**版本要协商**：客户端要的版本我们支持就用它，
   否则给我们最新的 legacy 版——不能默默按自己的版本回，客户端会按回执行事。"
  [s params]
  (let [requested (get params "protocolVersion")
        negotiated (if (some #{requested} supported-versions)
                     requested
                     p/version-2025-11)]
    (cond-> {"protocolVersion" negotiated
             "capabilities" (capabilities s :legacy)
             "serverInfo" (:info s)}
      (:instructions s) (assoc "instructions" (:instructions s)))))

(defn handle-message
  "**一条进、一条出**的纯函数。通知返回 nil（协议禁止给通知回响应）。

   modern 请求走无状态语义并带上 `resultType` / `_meta.serverInfo`；
   legacy 请求（`initialize` 或没有 `_meta` 的）按老语义回。"
  [s msg]
  (let [id (get msg "id")
        method (get msg "method")
        params (or (get msg "params") {})]
    (cond
      ;; 通知：不回
      (nil? id) nil

      (nil? method)
      (p/error-response id :invalid-request "缺少 method")

      ;; legacy 握手
      (= method "initialize")
      (p/result-response id (initialize-result s params))

      (modern-request? msg)
      (or (validate-modern msg)
          (if (= method (p/method :subscriptions-listen))
            ;; subscriptions/listen 不产普通 JSON response；返回 seam 给传输 owner。
            (let [r (subscriptions-listen! s msg)]
              (if-let [[code message] (::error r)]
                (p/error-response id code message)
                r))
            (let [pv (p/protocol-version-of msg)
                  r (dispatch s method params)
                  ;; 规范：server MUST NOT 向客户端要它没声明的能力 —— 这一轮 input_required 作废，回 -32021
                  missing (when (p/input-required? r)
                            (required-capabilities r (get-in params ["_meta" p/meta-client-caps])))]
              (cond
                (::error r) (let [[code message] (::error r)] (p/error-response id code message))
                (seq missing) (p/missing-capability-error id missing)
                :else (p/result-response id (with-cache-hint s method params r)
                                         {:protocol-version pv
                                          :server-info (:info s)})))))

      ;; legacy 的 ping：回空结果（老客户端拿它探活）。modern 已删掉这个方法，带 `_meta` 的 ping 照旧 -32601
      (= method (p/method :ping))
      (p/result-response id {})

      :else
      ;; 没有 `_meta` 也不是 initialize：按 legacy 请求服务（我们本来就无状态）
      (let [r (dispatch s method params)]
        (if-let [[code message] (::error r)]
          (p/error-response id code message)
          (p/result-response id r))))))

;;; ============================================================
;;; stdio 服务端
;;; ============================================================

(defn stdio-server!
  "把 stdin/stdout 当传输跑起来（**阻塞**，直到 stdin 关闭）。

   两条必须守住的：

   1. **响应只写 stdout，日志只写 stderr**。往 stdout 打一行日志，对面的解析器就
      废了——这是 stdio server 最常见的翻车方式；
   2. **一行一条，不能有裸换行**。`p/encode` 出来的 JSON 本身不含换行。

   推送（designs/mcp-push-and-server-core.md §4）：modern 的 `subscriptions/listen` 在一条虚拟线程上
   `serve-subscription!`（边取边写，不挡读循环）；配了 `:notifier` 时，legacy 客户端发过 `initialize` 后，
   hub 的通知直接写到 stdout。所有写出串行化（一行不会被两条消息交错）；stdin 关闭时收掉全部流。"
  ([s] (stdio-server! s *in* *out*))
  ([s in out]
   (let [r (java.io.BufferedReader. (if (instance? java.io.Reader in)
                                      ^java.io.Reader in
                                      (java.io.InputStreamReader. ^java.io.InputStream in "UTF-8")))
         w (java.io.BufferedWriter. (if (instance? java.io.Writer out)
                                      ^java.io.Writer out
                                      (java.io.OutputStreamWriter. ^java.io.OutputStream out "UTF-8")))
         lock (Object.)
         write! (fn [m]
                  (locking lock
                    (.write w ^String (p/encode m))
                    (.newLine w)
                    (.flush w))
                  true)
         streams (atom [])
         spawn! (fn [^CompletableFuture closed f]
                  (swap! streams conj [closed
                                       (Thread/startVirtualThread
                                        ^Runnable (fn []
                                                    (try (f)
                                                         (catch IOException _ nil)
                                                         (catch Throwable t
                                                           (log! s :warn "MCP stdio 推送流出错" {:message (.getMessage t)}))
                                                         (finally (.complete closed true)))))]))
         legacy? (atom false)]
     (try
       (loop []
         (when-let [line (.readLine r)]
           (when-not (str/blank? line)
             (let [msg (p/parse line)
                   resp (if msg
                          (handle-message s msg)
                          (p/error-response nil :parse-error "不是合法的 JSON"))]
               (cond
                 (nil? resp) nil

                 (instance? Subscription resp)
                 (let [closed (CompletableFuture.)]
                   (spawn! closed #(serve-subscription! resp write! {:closed closed})))

                 :else
                 (do
                   ;; legacy 握手过的连接：先登记（之后的变化不漏），再回 initialize 的响应
                   (when (and (map? msg) (= "initialize" (get msg "method")) (:notifier s)
                              (compare-and-set! legacy? false true))
                     (let [closed (CompletableFuture.)
                           evs (legacy-events s closed)]
                       (spawn! closed #(doseq [ev evs] (write! ev)))))
                   (write! resp)))))
           (recur)))
       (finally
         ;; stdin 关了：收掉全部推送流（hub 注销、阻塞的事件序列结束）
         (doseq [[^CompletableFuture closed ^Thread t] @streams]
           (.complete closed true)
           (.join t 2000)))))))
