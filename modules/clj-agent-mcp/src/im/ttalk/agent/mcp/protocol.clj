(ns im.ttalk.agent.mcp.protocol
  "MCP 协议的**纯数据层**：方法名、`_meta` 键、错误码、版本、能力、信封构造与解析。

   **零 I/O、零状态**——传输在 `mcp.transport`，会话与回退策略在 `mcp.client`，
   服务端派发在 `mcp.server`。本 ns 只回答「这条消息长什么样」。

   ## 两个时代（本 ns 同时认识，因为编解码是共用的）

   规范 `2026-07-28`（SEP-2575 + SEP-2567）把 MCP 改成了**无状态**协议：

   | | legacy（≤ 2025-11-25） | modern（≥ 2026-07-28） |
   |---|---|---|
   | 开场 | `initialize` 握手 + `notifications/initialized` | **没有握手**，`server/discover` 可选 |
   | 版本/能力/身份 | 握手时协商一次，之后靠会话记住 | **每条请求自带**，放在 `params._meta` 里 |
   | HTTP 会话 | `Mcp-Session-Id` | **没有会话**；`Mcp-Method` / `Mcp-Name` 变必填头 |
   | 结果 | 直接是 result 对象 | 多一个 `resultType`（`complete` / `input_required`） |
   | roots / sampling / logging | 正常特性 | **全部 deprecated**（SEP-2577） |

   「服务器不得从上一条请求推断任何东西」是 modern 的核心不变量——所以
   `request` 每次都把版本与能力塞进 `_meta`，这不是冗余，是协议要求。

   ## 一处**必须**照做否则静默出错的地方

   modern 的 HTTP 传输要求 `MCP-Protocol-Version` 头与 `_meta` 里的版本**一致**，
   不一致 server 回 `-32020 HeaderMismatch`。所以「往信封里写版本」和「往头里写
   版本」必须是同一个值的两次投影，不能各写各的——`transport` 那侧因此从信封里
   反读版本（`protocol-version-of`），而不是自己记一份。"
  (:require [cheshire.core :as json]
            [clojure.string :as str]))

(set! *warn-on-reflection* true)

;;; ============================================================
;;; 版本
;;; ============================================================

(def version-2026-07 "2026-07-28")
(def version-2025-11 "2025-11-25")
(def version-2025-06 "2025-06-18")
(def version-2025-03 "2025-03-26")
(def version-2024-11 "2024-11-05")

(def latest-version
  "本实现首选的版本。modern 时代从这一版开始。"
  version-2026-07)

(def modern-versions
  "走**每请求 `_meta`** 的版本（无 `initialize` 握手）。"
  #{version-2026-07})

(def legacy-versions
  "走 `initialize` 握手的版本，**从新到旧**——回退时按这个顺序挑。"
  [version-2025-11 version-2025-06 version-2025-03 version-2024-11])

(defn modern?
  "这个版本是 modern 时代的吗？"
  [v] (contains? modern-versions v))

(defn best-legacy-version
  "从 server 报的 `supported` 列表里挑一个**我们也支持**的 legacy 版本；
   挑不出就退到 `2025-11-25`（legacy 里最新的那个，`initialize` 本来就会再协商一次）。"
  [supported]
  (let [s (set supported)]
    (or (first (filter s legacy-versions)) version-2025-11)))

;;; ============================================================
;;; 方法名
;;; ============================================================

(def method-names
  "全部方法名。**字符串常量集中一处**——散在各处拼错了不会报错，只会收到
   `-32601 MethodNotFound`，而那看起来像「server 不支持」。"
  {:discover            "server/discover"
   :initialize          "initialize"
   :initialized         "notifications/initialized"
   :ping                "ping"
   :tools-list          "tools/list"
   :tools-call          "tools/call"
   :resources-list      "resources/list"
   :resources-read      "resources/read"
   :resources-templates "resources/templates/list"
   :resources-subscribe "resources/subscribe"
   :prompts-list        "prompts/list"
   :prompts-get         "prompts/get"
   :completion-complete "completion/complete"
   :elicitation-create  "elicitation/create"
   :subscriptions-listen "subscriptions/listen"
   :subscriptions-acknowledged "notifications/subscriptions/acknowledged"
   ;; 服务端推送的变更通知（modern 走 subscriptions/listen 流，legacy 走 GET 推送流 / stdio）
   :tools-list-changed  "notifications/tools/list_changed"
   :prompts-list-changed "notifications/prompts/list_changed"
   :resources-list-changed "notifications/resources/list_changed"
   :resources-updated   "notifications/resources/updated"
   ;; Skills 扩展（io.modelcontextprotocol/skills，SEP-2640）
   :skills-list         "skills/list"
   :skills-get          "skills/get"
   :resources-directory-read "resources/directory/read"
   ;; 以下三个 2026-07-28 起 deprecated（SEP-2577），只为连老 server 保留
   :logging-set-level   "logging/setLevel"
   :roots-list          "roots/list"
   :sampling-create     "sampling/createMessage"})

(defn method
  "取方法名；给了未知关键字**当场抛**（装配期错误好过运行期 -32601）。"
  [k]
  (or (get method-names k)
      (throw (ex-info "未知的 MCP 方法" {:key k :known (sort (keys method-names))}))))

;;; ============================================================
;;; `_meta` 键
;;; ============================================================

(def meta-protocol-version "io.modelcontextprotocol/protocolVersion")
(def meta-client-info      "io.modelcontextprotocol/clientInfo")
(def meta-client-caps      "io.modelcontextprotocol/clientCapabilities")
(def meta-server-info      "io.modelcontextprotocol/serverInfo")
(def meta-log-level        "io.modelcontextprotocol/logLevel")
(def meta-subscription-id  "io.modelcontextprotocol/subscriptionId")
(def meta-progress-token   "progressToken")

;; W3C Trace Context / Baggage（SEP-414）：**不带**反向域名前缀，是 `_meta` 键规则的明文例外。
(def meta-traceparent "traceparent")
(def meta-tracestate  "tracestate")
(def meta-baggage     "baggage")

(def trace-meta-keys
  "调用方可以经 client 的 `:trace-context` 带上的三个键；别的键不从这条路进 `_meta`。"
  [meta-traceparent meta-tracestate meta-baggage])

(def ui-meta-key
  "MCP Apps 扩展：工具 `_meta` 里那个 **`ui` 对象**的键。

   规范（`/extensions/apps/overview`）写的是 **`_meta.ui.resourceUri`**——
   一个嵌套对象，不是扁平的 `ui/resourceUri` 那种写法。同一个对象里还可能有 `csp`
   （app 能加载哪些外部源）与 `permissions`（麦克风/摄像头之类）。

   猜错这个键**不会报错**，只会「明明是 App 工具却没画出界面」——所以这里写死，
   并在 `mcp.tools/ui-resource-uri` 里同时兼容那个扁平写法。"
  "ui")

(def ui-extension-id
  "MCP Apps 扩展在 `capabilities.extensions` 里的标识。"
  "io.modelcontextprotocol/ui")

;;; ============================================================
;;; subscriptions
;;; ============================================================

(def subscription-filters
  "**wire key**；keyword 只在这里转成协议名，其他地方不要再拼。"
  {:tools-list-changed "toolsListChanged"
   :prompts-list-changed "promptsListChanged"
   :resources-list-changed "resourcesListChanged"
   :resource-subscriptions "resourceSubscriptions"})

(defn normalize-filters
  "client/server 共用的 filter 规范化：keyword key → exact wire key；
   boolean 只保留 true；resource URI 丢弃空值、去重排序。
   返回 `nil` 表示什么都没订阅。"
  [filters]
  (when (map? filters)
    (let [m (into {}
                  (map (fn [[k v]]
                         (let [wire (get subscription-filters k k)]
                           [wire (if (= wire "resourceSubscriptions")
                                   (->> (cond (sequential? v) v (some? v) [v] :else [])
                                        (filter (fn [uri] (and (string? uri) (seq (str/trim uri)))))
                                        distinct sort vec)
                                   (true? v))])))
                  filters)
          accepted (cond-> {}
                     (true? (get m "toolsListChanged")) (assoc "toolsListChanged" true)
                     (true? (get m "promptsListChanged")) (assoc "promptsListChanged" true)
                     (true? (get m "resourcesListChanged")) (assoc "resourcesListChanged" true)
                     (seq (get m "resourceSubscriptions"))
                     (assoc "resourceSubscriptions" (get m "resourceSubscriptions")))]
      (when (seq accepted) accepted))))

(defn subscription-id-of
  "从消息 / result 的 `_meta` 里读 subscription id。"
  [msg]
  (get-in msg ["params" "_meta" meta-subscription-id]))

(defn with-subscription-id
  "把 subscription id 写进消息 `_meta`；已有同名值不改（server 不得换 id）。"
  [msg id]
  (cond-> msg
    (not= id (get-in msg ["params" "_meta" meta-subscription-id]))
    (assoc-in ["params" "_meta" meta-subscription-id] id)))

(defn subscription-acknowledged
  "长流的**第一条**消息。`accepted` 必须是 normalized wire filter。"
  [id accepted]
  (-> {"jsonrpc" "2.0"
       "method" (get method-names :subscriptions-acknowledged)
       "params" {"notifications" (or accepted {})}}
      (with-subscription-id id)))

(defn with-result-subscription-id
  "graceful close 是 response：subscription id 放在 result._meta。"
  [resp id]
  (assoc-in resp ["result" "_meta" meta-subscription-id] id))

;;; ============================================================
;;; 错误码
;;; ============================================================

(def error-codes
  "JSON-RPC 标准码 + MCP 在 `-32020..-32099` 这段里定义的码。

   **`-32000..-32019` 是历史遗留段**，规范明令新实现不得再分配；
   `-32002`（资源不存在）只在读老 server 时接受，自己不发。"
  {:parse-error       -32700
   :invalid-request   -32600
   :method-not-found  -32601
   :invalid-params    -32602
   :internal-error    -32603
   ;; MCP 2026-07-28
   :header-mismatch                    -32020
   :missing-required-client-capability -32021
   :unsupported-protocol-version       -32022})

(def ^:private code->key
  (into {} (map (fn [[k v]] [v k])) error-codes))

(defn error-key
  "错误码 → 关键字（认不出就 nil）。"
  [code] (get code->key code))

(def sep-2575-error-codes
  "**modern 时代的三个「你确实在跟新 server 说话」的信号**。

   双时代回退的判据全在这三个码上：收到它们说明对面**懂** modern，只是这条请求
   有问题（版本不支持 / 能力不够 / 信封头不匹配）——**不该回退到 `initialize`**，
   回退也治不好。收到**别的**任何 JSON-RPC 错误，才说明对面是 legacy server。
   （规范 PR #2844 明确要求回退不得只认单个错误码。）"
  #{(:header-mismatch error-codes)
    (:missing-required-client-capability error-codes)
    (:unsupported-protocol-version error-codes)})

(defn sep-2575-error?
  [code] (contains? sep-2575-error-codes code))

;;; ============================================================
;;; 能力
;;; ============================================================

(def default-client-capabilities
  "我们作为 client 声明的能力。

   **只报真支持的**：`elicitation` 我们能接（`mcp.client` 有回调挂点），
   `roots` / `sampling` 是 2026-07-28 起 deprecated 的特性，不报。
   `extensions` 里报 MCP Apps——它只是说「UI 资源我认得」，渲染在前端。"
  {:elicitation {}
   :extensions {ui-extension-id {:mimeTypes ["text/html;profile=mcp-app"]}}})

(defn client-info
  "`Implementation`：自报家门。协议明说它**不做安全判断**，只用于显示与排查。"
  ([] (client-info "clj-agent-mcp" "0.3"))
  ([name version] {:name name :version version}))

;;; ============================================================
;;; standard/custom headers
;;; ============================================================

(def ^:private base64-sentinel-prefix "=?base64?")
(def ^:private base64-sentinel-suffix "?=")
(def ^:private token-re
  "RFC 9110 token：`1*tchar`。HTTP header 名不能有空格、控制字符和分隔符。"
  #"^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$")
(def ^:private canonical-base64-re
  "RFC 4648 §4：canonical Base64，必须补齐 padding。"
  #"(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?")

(defn header-value
  "把参数镜像值变成 HTTP field value。

   string / integer / boolean 是协议允许的值；string 先判断是否安全 plain ASCII，
   不安全就发 UTF-8 Base64 sentinel。nil 表示省略 header；其他类型（包括 number）
   当场抛，避免悄悄发出一个不符合 schema 的值。"
  [v]
  (cond
    (nil? v) nil
    (boolean? v) (if v "true" "false")
    (integer? v) (str v)
    (string? v)
    (let [unsafe-char? (loop [i 0]
                         (when (< i (count v))
                           (let [c (.codePointAt ^String v i)]
                             (if (or (= c 0x09) (<= 0x20 c 0x7e))
                               (recur (+ i (if (> c 0xffff) 2 1)))
                               true))))
          unsafe? (or (str/blank? v)
                      (and (str/starts-with? v base64-sentinel-prefix)
                           (str/ends-with? v base64-sentinel-suffix))
                      (not= v (str/trim v))
                      unsafe-char?)]
      (if unsafe?
        (str base64-sentinel-prefix
             (.encodeToString (java.util.Base64/getEncoder)
                              (.getBytes ^String v "UTF-8"))
             base64-sentinel-suffix)
        v))
    :else (throw (ex-info "header 镜像只支持 string / integer / boolean"
                          {:value v}))))

(defn decode-header-value
  "严格解码 `Mcp-Param-*`。只在完整的 canonical Base64 sentinel 上解码 UTF-8；
   恶意/坏 sentinel 返回 nil，普通 ASCII 原样返回。"
  [^String v]
  (if (and (str/starts-with? v base64-sentinel-prefix)
           (str/ends-with? v base64-sentinel-suffix)
           (< (+ (count base64-sentinel-prefix) (count base64-sentinel-suffix))
              (count v)))
    (let [b64 (subs v (count base64-sentinel-prefix)
                    (- (count v) (count base64-sentinel-suffix)))]
      (when (and (seq b64) (re-matches canonical-base64-re b64))
        (try (String. (.decode (java.util.Base64/getDecoder) b64) "UTF-8")
             (catch Exception _ nil))))
    v))

(def ^:private safe-integer-min (- 1 (bit-shift-left 1 53)))
(def ^:private safe-integer-max (- (bit-shift-left 1 53) 1))

(defn- safe-integer?
  "SEP-2243 的 integer 以 IEEE754 double 表示，范围是 ±(2^53-1)。"
  [v] (and (integer? v) (<= safe-integer-min v safe-integer-max)))

(def ^:private non-reachable-schema-keys
  "这些分支里的 annotation 不在 `properties` 静态可达链上；扫到就是 invalid tool。"
  ["items" "prefixItems" "contains" "additionalProperties" "unevaluatedProperties"
   "unevaluatedItems" "propertyNames" "patternProperties" "dependentSchemas"
   "oneOf" "anyOf" "allOf" "not" "if" "then" "else" "$defs" "definitions"])

(def ^:private permitted-header-types
  "2026 明确不允许 number；object/array/null/缺 type 也不允许。"
  #{"string" "integer" "boolean"})

(def ^:private object-valued-schema-keys
  "这几个 key 的值是 name -> schema；其余单 schema key 直接把 map 当一个 branch。"
  #{"patternProperties" "dependentSchemas" "$defs" "definitions"})

(defn- visit-header-schema
  "递归扫描一个 schema 节点；返回第一个违反约束的 reason，否则 nil。

   `number` 是唯一例外：它已经 invalid，但仍会保留 declaration，让 server
   能在返回错误前完成 header/body 一致性检查。"
  [node path reachable seen declarations number-fault]
  (when (map? node)
    (if-let [fault
             (when (contains? node "x-mcp-header")
               (cond
                 (or (not reachable) (empty? path))
                 (str (if (empty? path) "<root>" (str/join "." path))
                      ": x-mcp-header is only permitted on statically reachable properties")

                 (not (string? (get node "x-mcp-header")))
                 (str (str/join "." path) ": x-mcp-header MUST be a non-empty string")

                 (not (re-matches token-re (get node "x-mcp-header")))
                 (str (str/join "." path) ": x-mcp-header is not a valid RFC 9110 token")

                 (not (contains? permitted-header-types (get node "type")))
                 (let [fault (str (str/join "." path)
                                  ": x-mcp-header is only permitted on string, integer or boolean")]
                   (if (= "number" (get node "type"))
                     (do (vswap! number-fault (fn [old] (or old fault)))
                         (swap! declarations conj
                                {:path (vec path)
                                 :header-name (get node "x-mcp-header")
                                 :type "number"})
                         nil)
                     fault))

                 :else
                 (let [header-name (get node "x-mcp-header")
                       lower (str/lower-case header-name)]
                   (if (contains? @seen lower)
                     (str "duplicate x-mcp-header: " header-name)
                     (do
                       (swap! seen assoc lower header-name)
                       (swap! declarations conj
                              {:path (vec path)
                               :header-name header-name
                               :type (get node "type")})
                       nil)))))]
      fault
      (or
       (some (fn [[k child]]
               (visit-header-schema child (conj path k) reachable
                                    seen declarations number-fault))
             (get node "properties"))
       (some (fn [k]
               (let [v (get node k)
                     branches (cond
                                (sequential? v) v
                                (and (map? v) (contains? object-valued-schema-keys k))
                                (vals v)
                                :else [v])]
                 (some #(visit-header-schema %
                                             (conj path (str "<" k ">"))
                                             false seen declarations number-fault)
                       branches)))
             non-reachable-schema-keys)))))

(defn- header-declarations*
  "扫描 schema；返回 valid/invalid 两个固定形状，调用方不必猜 nil 是空声明还是坏 schema。"
  [schema]
  (let [seen (atom {})
        declarations (atom [])
        number-fault (volatile! nil)
        fault (visit-header-schema schema [] true seen declarations number-fault)]
    (cond
      (or fault @number-fault)
      {:valid false
       :reason (or fault @number-fault)
       ;; number-only fault 的 declaration 已收集，server 仍可继续做 header 校验。
       :declarations (when (or (nil? fault) @number-fault) @declarations)}

      :else
      {:valid true :declarations @declarations})))

(defn header-declarations-result
  "完整扫描结果。`{:valid false :declarations [...]}` 表示 schema 无效，但
   declaration 仍可用于 server 侧 header 校验（目前仅 `number` 例外）。"
  [schema] (header-declarations* schema))

(defn header-declarations
  "有效 schema 的声明列表；invalid schema 返回 nil（调用方 warn 后剔除该 tool）。"
  [schema]
  (let [r (header-declarations* schema)]
    (when (:valid r) (:declarations r))))

(defn valid-header-schema?
  "工具 inputSchema 是否符合 SEP-2243 的 annotation 约束。"
  [schema] (some? (header-declarations schema)))

(defn- value-at-path
  [args path]
  (reduce (fn [node k]
            (if (map? node) (get node k) ::absent))
          (or args {})
          path))

(defn header-params
  "按 schema 从 arguments 提取 `Mcp-Param-*` headers。

   只接受静态 `properties` 链上的 primitive；nil / 缺省 / 非 primitive 值省略。
   invalid schema 返回 nil，而不是发出半个 header。"
  [schema args]
  (when-let [declarations (header-declarations schema)]
    (into {}
          (keep (fn [{:keys [path header-name]}]
                  (let [raw (value-at-path args path)]
                    (when (and (not= ::absent raw)
                               (or (string? raw)
                                   (and (integer? raw) (safe-integer? raw))
                                   (boolean? raw)))
                      [(str "Mcp-Param-" header-name)
                       (header-value raw)]))))
          declarations)))

;;; ============================================================
;;; 信封
;;; ============================================================

(defn- meta-of
  "组 modern 的 per-request `_meta`。

   `protocolVersion` 与 `clientCapabilities` 是**必填**——缺了 server MUST 回
   `-32602`。`clientInfo` 是 SHOULD，我们默认带上。"
  [{:keys [protocol-version client-info client-capabilities log-level extra-meta]}]
  (cond-> {meta-protocol-version protocol-version
           meta-client-caps (or client-capabilities default-client-capabilities)}
    client-info (assoc meta-client-info client-info)
    log-level   (assoc meta-log-level (name log-level))
    (seq extra-meta) (merge extra-meta)))

(defn request
  "组一条 JSON-RPC 请求。

   `opts`：
   - `:id`                 请求 id（必填；协议禁止 null，也禁止重复未回的 id）
   - `:protocol-version`   **给了就写 `_meta`**（modern 信封），传 nil 就不写（legacy）
   - `:client-info` / `:client-capabilities` / `:log-level` / `:extra-meta`

   **「写不写 `_meta`」由调用方决定，不在这里按版本号猜**：时代是 client 判出来的
   （见 `mcp.client`），这里只负责照做。曾经在这儿加过一道 `(modern? version)` 的
   守卫，结果是**探测一个我们没列进 `modern-versions` 的新版本时，`_meta` 被静默
   丢掉**——请求于是变成 legacy 形状，server 按老语义服务，双方都不报错。

   **legacy 不写 `_meta`**：老 server 见到陌生的 `_meta` 未必报错，但可能把它
   当成参数的一部分（`initialize` 那条路最容易出这种事），没必要冒险。"
  [method-name params {:keys [id protocol-version] :as opts}]
  (when (nil? id) (throw (ex-info "JSON-RPC 请求必须有 id" {:method method-name})))
  {"jsonrpc" "2.0"
   "id" id
   "method" method-name
   "params" (cond-> (or params {})
              protocol-version (assoc "_meta" (meta-of opts)))})

(defn notification
  "组一条通知（**没有 id**，对方 MUST NOT 回）。"
  ([method-name] (notification method-name nil nil))
  ([method-name params] (notification method-name params nil))
  ([method-name params {:keys [protocol-version] :as opts}]
   (cond-> {"jsonrpc" "2.0" "method" method-name}
     (or params protocol-version)
     (assoc "params" (cond-> (or params {})
                       protocol-version (assoc "_meta" (meta-of opts)))))))

(defn result-response
  "服务端：成功响应。

   **`resultType` 是 2026-07-28 新增的必填字段**；对 legacy 客户端不发——
   它们不认识，而规范说客户端把「缺省」当作 `complete`。"
  ([id result] (result-response id result nil))
  ([id result {:keys [protocol-version server-info result-type]}]
   {"jsonrpc" "2.0"
    "id" id
    "result" (let [base (or result {})]
               (if (and protocol-version (modern? protocol-version))
                 (let [meta (assoc (or (get base "_meta") {})
                                   ;; handler 放进 result._meta 的同名值优先；
                                   ;; resultType 由信封强制，handler 不能关掉
                                   meta-server-info (or (get-in base ["_meta" meta-server-info])
                                                        server-info))]
                   (-> base
                       (assoc "_meta" meta)
                       ;; handler 自己给出的 input_required 不能被信封改回 complete
                       (assoc "resultType" (or result-type (get base "resultType")
                                               "complete"))))
                 base))}))

(defn error-response
  "服务端：错误响应。`code` 可以是关键字（查 `error-codes`）或整数。"
  ([id code message] (error-response id code message nil))
  ([id code message data]
   {"jsonrpc" "2.0"
    "id" id
    "error" (cond-> {"code" (if (keyword? code) (get error-codes code) code)
                     "message" message}
              (some? data) (assoc "data" data))}))

(defn unsupported-version-error
  "`-32022`：带上**我们支持的版本列表**，客户端据此重挑一个重试。
   不带 `supported` 的话客户端只能猜——规范因此把它写成 data 的必备内容。"
  [id requested supported]
  (error-response id :unsupported-protocol-version "Unsupported protocol version"
                  {"supported" (vec supported) "requested" requested}))

(defn missing-capability-error
  "`-32021`：告诉客户端**缺哪几个能力**，否则它不知道该补什么。"
  [id required]
  (error-response id :missing-required-client-capability
                  "Missing required client capability"
                  {"requiredCapabilities" (vec required)}))

;;; ============================================================
;;; 解析
;;; ============================================================

(defn response-error
  "响应里的错误（没有就 nil）。返回 `{:code :message :data}`。"
  [resp]
  (when-let [e (or (:error resp) (get resp "error"))]
    {:code (or (:code e) (get e "code"))
     :message (or (:message e) (get e "message"))
     :data (or (:data e) (get e "data"))}))

(defn response-result
  "响应里的 result（没有就 nil）。"
  [resp]
  (or (:result resp) (get resp "result")))

(defn result-type
  "结果类型。**缺省当 `complete`**——老 server 不发这个字段，规范明确要求这样兜底。"
  [result]
  (or (:resultType result) (get result "resultType") "complete"))

(defn input-required?
  "MRTR：server 说「还差点信息」（`resultType = input_required`）。"
  [result] (= "input_required" (result-type result)))

(defn protocol-version-of
  "从**已组好的请求信封**里反读版本——HTTP 传输要拿它写 `MCP-Protocol-Version`
   头。反读而不是各记一份，是因为头与信封不一致 server 会回 `-32020`。"
  [msg]
  (get-in msg ["params" "_meta" meta-protocol-version]))

(defn routing-name
  "Streamable HTTP 的 `Mcp-Name` 头取哪个值。

   规范只对三个方法要求：`tools/call` / `prompts/get` 取 `params.name`，
   `resources/read` 取 `params.uri`。别的方法不发这个头。"
  [msg]
  (let [m (get msg "method")
        p (get msg "params")]
    (cond
      (#{"tools/call" "prompts/get"} m) (get p "name")
      (= "resources/read" m) (get p "uri")
      :else nil)))

(defn parse
  "JSON 文本 → 消息 map（键保持**字符串**，与信封构造侧一致）。解析失败返回 nil。"
  [s]
  (try (json/parse-string s) (catch Exception _ nil)))

(defn encode
  "消息 map → JSON 文本。"
  [msg] (json/generate-string msg))
