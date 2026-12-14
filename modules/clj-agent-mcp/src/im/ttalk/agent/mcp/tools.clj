(ns im.ttalk.agent.mcp.tools
  "把 MCP server 的工具接成 clj-agent 的**内联工具**。

   ```clojure
   (def servers [{:url \"https://example.com/mcp\" :server-id \"demo\"}
                 {:command [\"npx\" \"-y\" \"@modelcontextprotocol/server-filesystem\" \"/tmp\"]}])

   (create-agent (update spec :tools into (connect-servers servers)))
   ```

   产出是**普通 map**（`{:name :description :parameters :handler}`），所以本 ns
   ——以及整个 `clj-agent-mcp` 模块——不需要 require 任何 clj-agent 的东西。
   谁要用谁 conj 进 `:tools`。

   ## 连接发生在**装配期**

   `connect-servers` 会真的去连、去 `tools/list`。取舍与理由：server 挂了就在起
   服务时报错（这里是记 warn 跳过那一个），**不要每轮对话多一次 `tools/list` 的
   网络往返**。代价是「server 中途新增了工具」要重启才看得见——`notifications/
   tools/list_changed` 那条路等有人真要再说。

   ## MCP Apps

   工具的 `_meta` 里带 `io.modelcontextprotocol/ui-resource-uri` 说明它会画一块
   界面。这里只做两件事：**在描述里告诉模型**「这个工具会出界面」，以及把 uri
   记在工具的 metadata 上。真正把界面拉起来是前端的事（`agui.mcp` 那半边）。"
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [im.ttalk.agent.mcp.client :as mc]
            [im.ttalk.agent.mcp.protocol :as p]
            [taoensso.timbre :as log])
  (:import [java.security MessageDigest]))

(set! *warn-on-reflection* true)

(defn result-text
  "`tools/call` 的结果 → 喂回模型的字符串。

   `content` 是块数组（text / image / resource / resource_link…）。取所有 text 块
   拼起来；**一块 text 都没有就整个 JSON 化**——宁可给模型一坨 JSON，也别给它 nil。

   `structuredContent` 优先：2025-06-18 起工具可以给结构化结果，有它就用它
   （模型更好读，也免得 text 块只是它的一份字符串复读）。"
  [result]
  (let [structured (or (get result "structuredContent") (:structuredContent result))
        blocks (or (get result "content") (:content result))
        texts (keep (fn [b] (when (= "text" (or (get b "type") (:type b)))
                              (or (get b "text") (:text b))))
                    blocks)]
    (cond
      (some? structured) (json/generate-string structured)
      (seq texts) (str/join "\n" texts)
      (seq blocks) (json/generate-string blocks)
      :else "")))

(defn ui-resource-uri
  "这个 MCP 工具带 UI 资源吗？带就返回那个 uri（= 它是个 MCP App 工具）。

   规范的位置是 **`_meta.ui.resourceUri`**（嵌套对象）。同时兼容扁平写法
   `_meta` 里直接挂 `ui/resourceUri` ——那是本仓早期实现按猜测写的键，外面也可能
   有 server 这么发。**认多一种不会错认**：两处都没有就不是 App 工具。"
  [mcp-tool]
  (let [m (or (get mcp-tool "_meta") (:_meta mcp-tool))
        ui (or (get m p/ui-meta-key) (get m (keyword p/ui-meta-key)))
        v (or (get ui "resourceUri") (:resourceUri ui)
              (get m "ui/resourceUri") (get m (keyword "ui/resourceUri")))]
    (when (string? v) v)))

(defn server-hash
  "server 的稳定哈希——**前端引用某个 server 用它**，不必知道 url。
   与上游 `getServerHash` 同款：md5 of `{type,url}`。"
  [{:keys [url command]}]
  (let [payload (json/generate-string (if url
                                        {:type "http" :url url}
                                        {:type "stdio" :command (vec command)}))
        md (MessageDigest/getInstance "MD5")]
    (->> (.digest md (.getBytes ^String payload "UTF-8"))
         (map #(format "%02x" %))
         (apply str))))

(defn wire-name
  "MCP 工具名 → 发给模型的合法工具名（`^[a-zA-Z0-9_-]{1,64}$`，OpenAI 与 Anthropic 的交集）：
   非法字符换 `_`（MCP server 常见 `server.tool`、带 `/`），超 64 截断并加 `_` + 6 位哈希（按原名 SHA-256），空名 ⇒ `tool`。

   与 core 的 `im.ttalk.agent.tool/sanitize-name` **逐字同一算法**（本模块不依赖 core，故抄一份；
   两边一致由 clj-agent-agui 的 `mcp-test` 钉住）。调用 server 时仍用原名（handler 闭包持有）；
   同一注册表里清洗后撞名，由 `build-chat-client` 再加哈希改名。"
  ^String [n]
  (let [s (str n)]
    (if (re-matches #"[a-zA-Z0-9_-]{1,64}" s)
      s
      (let [c (if (empty? s) "tool" (str/replace s #"[^a-zA-Z0-9_-]" "_"))]
        (if (> (count c) 64)
          (let [md (MessageDigest/getInstance "SHA-256")
                h (->> (.digest md (.getBytes s "UTF-8"))
                       (take 3)
                       (map #(format "%02x" (bit-and (long %) 0xff)))
                       (apply str))]
            (str (subs c 0 57) "_" h))
          c)))))

(defn ->inline-tool
  "MCP 工具 → 内联工具 map。

   `:parameters` 直接用 server 给的 `inputSchema`（JSON Schema 2020-12）——
   **不翻译**（翻译一遍只会引入我们自己的 bug，而模型看的就是这份 schema）。
   调用前由框架经 fail-open 桥校验（`tool-schema/json-schema->malli`）：认识的关键字
   进 Malli，不认识的构造（`$ref` / `anyOf` …）降级为 `:any`，编译失败则该工具不校验——
   第三方 schema 再怪也不会误拒合法调用或炸装配期。

   描述里追加 `[UI Resource: …]` 与上游一致：这是给**模型**的提示——「这个工具会
   画出一块界面」，它据此决定要不要再啰嗦一遍结果。

   **工具名**：发给模型的 `:name` 是清洗过的 `wire-name`（`a.b/c` → `a_b_c`），`:original-name` 是 server 给的原名，
   调用 server 时用原名。"
  [c mcp-tool]
  (let [nm (or (get mcp-tool "name") (:name mcp-tool))
        desc (or (get mcp-tool "description") (:description mcp-tool) "")
        schema (or (get mcp-tool "inputSchema") (:inputSchema mcp-tool)
                   {:type "object" :properties {}})
        ui (ui-resource-uri mcp-tool)]
    (with-meta
      {:name (wire-name nm)
       :wire-name (wire-name nm)
       :original-name nm
       :description (if ui (str desc "\n[UI Resource: " ui "]") desc)
       :parameters schema
       :handler (fn [args _ctx] (result-text (mc/call-tool c nm args)))}
      {::mcp true
       ::ui-resource ui
       ::server-id (or (get-in c [:opts :server-id])
                       (server-hash (:opts c)))
       ::client c
       ::raw mcp-tool})))

(defn mcp-tool? [tool] (boolean (::mcp (meta tool))))
(defn tool-ui-resource [tool] (::ui-resource (meta tool)))
(defn tool-server-id [tool] (::server-id (meta tool)))
(defn tool-client [tool] (::client (meta tool)))

(defn app-tools
  "工具集里带 UI 资源的那些（MCP Apps）。"
  [tools] (filterv #(and (mcp-tool? %) (tool-ui-resource %)) tools))

(defn connect-servers
  "连上每个 server、列出工具、转成内联工具。

   **一个 server 挂了不拖垮别的**：记一条 warn 然后跳过——不是静默吞掉，也不是
   让整个 agent 起不来。返回值是所有成功接入的工具。"
  [servers]
  (reduce
   (fn [acc spec]
     (try
       (let [c (mc/client spec)
             _ (mc/connect! c)
             tools (mapv #(->inline-tool c %) (mc/list-tools c))]
         (log/info "MCP server 接入:" (or (:url spec) (first (:command spec)))
                   "时代" (name (mc/era c)) "工具" (count tools) "个")
         (into acc tools))
       (catch Throwable t
         (log/warn "MCP server 接不上，跳过:" (or (:url spec) (first (:command spec)))
                   (.getMessage t))
         acc)))
   []
   servers))

(defn with-tools
  "把 MCP 工具并进一份 agent 配置的 `:tools`。**一层包装，不是配置项**。"
  [spec servers]
  (update spec :tools into (connect-servers servers)))

;;; ============================================================
;;; 连接池：不可达冷却 + 客户端作用域（SA-08，对标 Spring AI 2.1 MCP client）
;;; ============================================================
;;
;; `connect-servers` 只在装配期连一次：起服务时挂了的跳过，**运行中**挂了的那个 server
;; 每次调用都要再等一遍超时。池子补上运行期这一半：
;;
;; - **冷却**：调用时连不上（传输层失败——不是 server 回的 JSON-RPC 错误）⇒ 该 server 标成
;;   不可达 `:cooldown-ms`（缺省 30 秒）；冷却期内它的工具**直接快速失败**，不再碰网络，
;;   `available?` / `available-tool-names` 也不再列它——配 core 的
;;   `flt/tool-availability-filter`，这些工具就从这一轮发给模型的工具列表里拿掉，请求照常进行。
;;   冷却过了，下一次调用 / `refresh!` 再试。
;; - **客户端作用域** `:client-scope`：`:shared`（缺省，每个 server 一个长连接客户端）、
;;   `:per-call`（每次工具调用新建、连、调、关——给按请求鉴权 / 无状态网关）、
;;   或 `(fn [spec] -> client)`（自定义：每次调用取一个，生命周期归它管）。

(defn- pool-key [spec] (or (:server-id spec) (server-hash spec)))

(defn- transport-failure?
  "连不上（传输层）⇒ true；server 回了 JSON-RPC 错误 ⇒ 它是活的 ⇒ false。"
  [t]
  (not (mc/mcp-error? t)))

(defn server-pool
  "MCP 连接池（不连接；`refresh!` / `pool-tools` 时才连）。

   opts：`:cooldown-ms`（缺省 30000）、`:client-scope`（`:shared` 缺省 / `:per-call` / `(fn [spec] client)`）、
   `:clock`（`(fn [] 毫秒)`，测试用）。"
  [servers & {:keys [cooldown-ms client-scope clock]
              :or {cooldown-ms 30000 client-scope :shared}}]
  {:order (mapv pool-key servers)
   :entries (atom (into {} (map (fn [s] [(pool-key s) {:spec s}])) servers))
   :cooldown-ms cooldown-ms
   :client-scope client-scope
   :clock (or clock #(System/currentTimeMillis))})

(defn- now [pool] ((:clock pool)))

(defn- cooling? [pool entry]
  (when-let [u (:down-until entry)] (< (now pool) u)))

(defn- mark-down! [pool k ^Throwable t]
  (let [until (+ (now pool) (:cooldown-ms pool))]
    (log/warn "MCP server 不可达，冷却" (quot (:cooldown-ms pool) 1000) "秒:" k (.getMessage t))
    (swap! (:entries pool) update k
           (fn [e] (when-let [c (:client e)] (try (mc/close! c) (catch Throwable _ nil)))
             (assoc e :down-until until :error (.getMessage t) :client nil)))))

(defn- mark-up! [pool k]
  (swap! (:entries pool) update k dissoc :down-until :error))

(defn- fresh-client [spec]
  (let [c (mc/client spec)]
    (try (mc/connect! c) c
         (catch Throwable t
           (try (mc/close! c) (catch Throwable _ nil))
           (throw t)))))

(defn- with-client
  "按作用域拿客户端跑 f。"
  [pool k f]
  (let [scope (:client-scope pool)
        spec (get-in @(:entries pool) [k :spec])]
    (cond
      (= :per-call scope)
      (let [c (fresh-client spec)]
        (try (f c) (finally (try (mc/close! c) (catch Throwable _ nil)))))

      (fn? scope) (f (doto (scope spec) mc/ensure-connected!))

      :else
      (let [c (or (get-in @(:entries pool) [k :client])
                  (let [c (fresh-client spec)]
                    (swap! (:entries pool) assoc-in [k :client] c)
                    c))]
        (f c)))))

(defn- call-through [pool k tool-name schema args]
  (let [e (get @(:entries pool) k)]
    (when (cooling? pool e)
      (throw (ex-info (str "MCP server " k " 暂时不可达（" (:error e) "），约 "
                           (max 1 (quot (- (:down-until e) (now pool)) 1000)) " 秒后再试；请先用别的办法")
                      {:mcp/server k :mcp/cooling true})))
    (try
      (let [r (with-client pool k #(mc/call-tool % tool-name args (cond-> {} schema (assoc :tool-schema schema))))]
        (when (:down-until e) (mark-up! pool k))
        (result-text r))
      (catch Throwable t
        (when (transport-failure? t) (mark-down! pool k t))
        (throw t)))))

(defn- pool-inline-tool [pool k mcp-tool]
  (let [nm (or (get mcp-tool "name") (:name mcp-tool))
        desc (or (get mcp-tool "description") (:description mcp-tool) "")
        schema (or (get mcp-tool "inputSchema") (:inputSchema mcp-tool) {:type "object" :properties {}})
        ui (ui-resource-uri mcp-tool)]
    (with-meta
      {:name (wire-name nm)
       :wire-name (wire-name nm)
       :original-name nm
       :description (if ui (str desc "\n[UI Resource: " ui "]") desc)
       :parameters schema
       :handler (fn [args _ctx] (call-through pool k nm mcp-tool args))}
      {::mcp true ::ui-resource ui ::server-id k ::pool pool ::raw mcp-tool})))

(defn refresh!
  "连还没连上的、冷却已过的 server，列它们的工具。失败的标冷却。返回池子。"
  [pool]
  (doseq [k (:order pool)
          :let [e (get @(:entries pool) k)]
          :when (and (or (nil? (:tools e)) (:down-until e)) (not (cooling? pool e)))]
    (try
      (let [tools (with-client pool k mc/list-tools)]
        (swap! (:entries pool) update k
               (fn [e] (-> e (assoc :tools (mapv #(pool-inline-tool pool k %) tools))
                           (dissoc :down-until :error))))
        (log/info "MCP server 接入:" k "工具" (count tools) "个"))
      (catch Throwable t (mark-down! pool k t))))
  pool)

(defn pool-tools
  "`refresh!` 之后，**当前可用**（不在冷却中）的 server 的全部工具。每次组装请求 / agent 时调它，
   挂掉的 server 的工具就不在里面。"
  [pool]
  (refresh! pool)
  (let [es @(:entries pool)]
    (into [] (mapcat (fn [k] (let [e (es k)] (when-not (cooling? pool e) (:tools e))))) (:order pool))))

(defn available-tool-names
  "现在能用的池内工具名（不触发连接；是发给模型的 `wire-name`）。"
  [pool]
  (let [es @(:entries pool)]
    (into #{} (comp (remove #(cooling? pool %)) (mapcat :tools) (map :name)) (vals es))))

(defn available?
  "池内工具现在能不能用；**不是池内的工具一律 true**——可以直接当
   `flt/tool-availability-filter` 的谓词：`(flt/tool-availability-filter #(mt/available? pool %))`。"
  [pool tool-name]
  (let [es @(:entries pool)
        ;; 认 wire 名，也认 server 给的原名（宿主拿原名来问也答得上）
        owner (some (fn [[_ e]] (when (some #(or (= tool-name (:name %)) (= tool-name (:original-name %)))
                                            (:tools e))
                                  e))
                    es)]
    (or (nil? owner) (not (cooling? pool owner)))))

(defn pool-status
  "每个 server 的状态：`{k {:up? :tools n :error :down-until}}`。"
  [pool]
  (into {} (map (fn [[k e]] [k (cond-> {:up? (and (some? (:tools e)) (not (cooling? pool e)))
                                         :tools (count (:tools e))}
                                  (:error e) (assoc :error (:error e))
                                  (:down-until e) (assoc :down-until (:down-until e)))]))
        @(:entries pool)))

(defn close-pool!
  "关掉池里的共享客户端。"
  [pool]
  (doseq [[k e] @(:entries pool)]
    (when-let [c (:client e)] (try (mc/close! c) (catch Throwable _ nil)))
    (swap! (:entries pool) update k dissoc :client))
  nil)
