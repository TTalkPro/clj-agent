(ns im.ttalk.agent.a2a.card
  "A2A 1.0 Agent Card：名片就是线上 JSON（串键 map）。

   - `generate`：配置 ⇒ 名片（可选签名，见 im.ttalk.agent.a2a.card-sign）；
   - `decode`：客户端校验对端名片；
   - `select-interface`：按名片顺序取第一个绑定与版本都被客户端支持的接口；
   - `etag`、`required-extensions`、`capability?`。

   配置：
   ```clojure
   {:name \"Echo\" :description \"Echoes input\"          ; 必需
    :url \"https://a.example.com/a2a\"                    ; 单个 JSON-RPC 接口；或给 :interfaces
    :interfaces [{:url … :binding :jsonrpc|:http-json|\"GRPC\" :tenant … :protocol-version \"1.0\"}]
    :version \"1.0.0\" :provider {:organization … :url …} :documentation-url … :icon-url …
    :skills [{:id :name :description :tags :examples :input-modes :output-modes :security-requirements}]
    :default-input-modes [\"text/plain\" …] :default-output-modes […]
    :extensions [{:uri … :description … :required? true :params {…}}]
    :security-schemes {\"bearer\" {\"httpAuthSecurityScheme\" {\"scheme\" \"Bearer\"}}}   ; 线上 JSON 原样
    :security-requirements [{\"schemes\" {\"bearer\" {\"list\" []}}}]
    :sign {:key … :kid … :alg \"ES256\"}}
   ```
   能力（capabilities）由 server 按实际开关传入。"
  (:require [clojure.string :as str]
            [im.ttalk.agent.a2a.card-sign :as sign]
            [im.ttalk.agent.a2a.errors :as e]
            [im.ttalk.agent.a2a.types :as types]
            [cheshire.core :as json])
  (:import (java.security MessageDigest)
           (java.util HexFormat)))

(set! *warn-on-reflection* true)

(def default-modes ["text/plain" "application/json"])

(defn binding-name
  "绑定名规范化（:jsonrpc ⇒ \"JSONRPC\"，:http-json / :rest ⇒ \"HTTP+JSON\"，:grpc ⇒ \"GRPC\"；串原样）。"
  ^String [b]
  (case b
    :jsonrpc "JSONRPC"
    (:http-json :rest) "HTTP+JSON"
    :grpc "GRPC"
    (str b)))

(defn- bad-card! [why] (throw (e/lib-error :bad-card (str "Agent Card 配置无效：" why))))

(defn- put-opt [m k v] (if (or (nil? v) (= "" v) (and (coll? v) (empty? v))) m (assoc m k v)))

(defn- interface [{:keys [url binding tenant protocol-version]}]
  (when-not (string? url) (bad-card! "interface :url"))
  (put-opt {"url" url
            "protocolBinding" (binding-name (or binding :jsonrpc))
            "protocolVersion" (or protocol-version types/protocol-version)}
           "tenant" tenant))

(defn- skill [{:keys [id name description tags examples input-modes output-modes security-requirements]}]
  (when-not (and id name) (bad-card! "skill needs :id and :name"))
  (-> {"id" (str id) "name" (str name) "description" (str (or description "")) "tags" (vec (or tags []))}
      (put-opt "examples" (some-> examples vec))
      (put-opt "inputModes" (some-> input-modes vec))
      (put-opt "outputModes" (some-> output-modes vec))
      (put-opt "securityRequirements" (some-> security-requirements vec))))

(defn- extension [{:keys [uri description required? params]}]
  (when-not (string? uri) (bad-card! "extension :uri"))
  (cond-> (put-opt {"uri" uri} "description" description)
    required? (assoc "required" true)
    (seq params) (assoc "params" params)))

(defn generate
  "配置 ⇒ 名片。caps：{:streaming? :push-notifications? :extended-agent-card?}。"
  ([config] (generate config {:streaming? true :push-notifications? true :extended-agent-card? false}))
  ([{:keys [name description url interfaces version provider documentation-url icon-url skills
            default-input-modes default-output-modes extensions security-schemes security-requirements sign]
     :as _config}
    {:keys [streaming? push-notifications? extended-agent-card?]}]
   (when-not (string? name) (bad-card! ":name"))
   (when-not (string? description) (bad-card! ":description"))
   (let [ifaces (cond (seq interfaces) (mapv interface interfaces)
                      url [(interface {:url url :binding :jsonrpc})]
                      :else (bad-card! ":url or :interfaces"))
         caps (cond-> {"streaming" (boolean streaming?)
                       "pushNotifications" (boolean push-notifications?)
                       "extendedAgentCard" (boolean extended-agent-card?)}
                (seq extensions) (assoc "extensions" (mapv extension extensions)))
         card (-> {"name" name
                   "description" description
                   "supportedInterfaces" ifaces
                   "version" (or version "1.0.0")
                   "capabilities" caps
                   "defaultInputModes" (vec (or default-input-modes default-modes))
                   "defaultOutputModes" (vec (or default-output-modes default-modes))
                   "skills" (mapv skill skills)}
                  (put-opt "provider" (when provider {"organization" (str (:organization provider))
                                                      "url" (str (or (:url provider) ""))}))
                  (put-opt "documentationUrl" documentation-url)
                  (put-opt "iconUrl" icon-url)
                  (put-opt "securitySchemes" security-schemes)
                  (put-opt "securityRequirements" (some-> security-requirements vec)))]
     (if sign (sign/sign card sign) card))))

;; ── 客户端 ────────────────────────────────────────────

(def ^:private required-fields
  ["name" "description" "supportedInterfaces" "version" "capabilities"
   "defaultInputModes" "defaultOutputModes" "skills"])

(defn decode
  "校验对端名片（map 或 JSON 串）；不合规 ⇒ ex-info（`errors/kind` = :invalid-agent-card）。"
  [card]
  (let [card (if (string? card)
               (try (json/parse-string card)
                    (catch Exception ex (throw (e/lib-error :invalid-agent-card (str "远端 Agent Card 无效：" (ex-message ex)) nil ex))))
               card)]
    (when-not (map? card) (throw (e/lib-error :invalid-agent-card "远端 Agent Card 无效：不是对象")))
    (when-let [missing (seq (remove #(contains? card %) required-fields))]
      (throw (e/lib-error :invalid-agent-card (str "远端 Agent Card 无效：缺 " (str/join ", " missing)))))
    (let [ifs (get card "supportedInterfaces")]
      (when-not (and (sequential? ifs) (seq ifs)
                     (every? #(and (map? %) (every? (fn [k] (string? (get % k)))
                                                    ["url" "protocolBinding" "protocolVersion"]))
                             ifs))
        (throw (e/lib-error :invalid-agent-card "远端 Agent Card 无效：supportedInterfaces"))))
    card))

(defn- major-minor [v]
  (let [[a b] (str/split (str v) #"\.")] (if b (str a "." b) (str v))))

(defn select-interface
  "按名片顺序取第一个双方都支持的接口；没有 ⇒ ex-info（`errors/kind` = :no-compatible-interface）。
   opts：:bindings（缺省 [:jsonrpc :http-json]）、:versions（缺省 [\"1.0\"]）。"
  [card {:keys [bindings versions]}]
  (let [bs (set (map binding-name (or bindings [:jsonrpc :http-json])))
        vs (set (or versions [types/protocol-version]))]
    (or (first (filter #(and (bs (get % "protocolBinding")) (vs (major-minor (get % "protocolVersion"))))
                       (get card "supportedInterfaces")))
        (throw (e/lib-error :no-compatible-interface
                            (str "远端 Agent Card 里没有双方都支持的接口（绑定 " (str/join "," bs) "，版本 " (str/join "," vs) "）"))))))

;; ── 辅助 ──────────────────────────────────────────────

(defn etag
  "强 ETag：名片 JSON 的 SHA-256（前 16 字节）。"
  ^String [card]
  (let [h (.digest (MessageDigest/getInstance "SHA-256") (.getBytes (json/generate-string card) java.nio.charset.StandardCharsets/UTF_8))]
    (str "\"" (.formatHex (HexFormat/of) h 0 16) "\"")))

(defn required-extensions
  "required = true 的扩展 URI。"
  [card]
  (into [] (keep #(when (true? (get % "required")) (get % "uri")))
        (get-in card ["capabilities" "extensions"])))

(defn declared-extensions
  "名片声明的全部扩展 URI。"
  [card]
  (into [] (keep #(get % "uri")) (get-in card ["capabilities" "extensions"])))

(defn capability?
  "名片是否声明某能力（\"streaming\" / \"pushNotifications\" / \"extendedAgentCard\"）。"
  [card k]
  (true? (get-in card ["capabilities" k])))
