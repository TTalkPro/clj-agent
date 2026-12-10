(ns im.ttalk.agent.server.origin
  "浏览器 Origin 的放行判定（MCP / A2A / AG-UI 端点共用）。原在 `im.ttalk.agent.server.agui.http`，0.10 拆模块时挪到
   clj-agent-server-core，让只要 MCP 端点的宿主不必拉 AG-UI；`agui.http` 里的同名函数原样保留（转调这里）。

   端点选项 `:origin-allowed` 是一个谓词 `(fn [origin] bool)`：

   ```clojure
   (require '[im.ttalk.agent.server.origin :as origin])
   (origin/origin-allow \"http://localhost:3000\")   ;; 白名单（逐字比，区分大小写）
   (origin/origin-loopback)                          ;; 只放 http(s)://回环名（本机工具 / 本机网页）
   (origin/origin-any)                               ;; ⚠️ 只给开发用
   ```

   缺省**拒**：没配谓词时，带 Origin 的请求一律不放行（防 DNS rebinding）；不带 Origin（curl / 服务端到服务端）放行。"
  (:require [clojure.string :as str]
            [im.ttalk.agent.server.guard :as guard]
            [im.ttalk.agent.server.strings :as err]
            [im.ttalk.agent.server.strings :refer [msg]]))

(set! *warn-on-reflection* true)

(defn origin-allow
  "白名单谓词（区分大小写，逐字比）。一个都不给 / 有 nil ⇒ 抛 `agui-registry/origin-allow-need-one`。"
  [& origins]
  (when (or (empty? origins) (some nil? origins))
    (throw (err/error (msg :agui-registry/origin-allow-need-one) {:im.ttalk.agent.server/kind :argument})))
  (let [s (set origins)] (fn [origin] (contains? s origin))))

(defn origin-loopback
  "只放行 `http://` / `https://` 加回环主机名（localhost、127.0.0.0/8、[::1]，端口随意）的 Origin。
   给只在本机用的端点（编辑器、桌面应用）：本机网页能连，别的站点经 DNS rebinding 连不上。`null` 与别的 scheme 都拒。"
  []
  (fn [origin]
    (let [o (str/trim (or origin ""))
          hostport (cond (str/starts-with? o "http://") (subs o 7)
                         (str/starts-with? o "https://") (subs o 8))]
      (boolean
       (when (and hostport (not (str/includes? hostport "/")) (not (str/includes? hostport "@")))
         (guard/loopback-host? (guard/host-of-header hostport)))))))

(defn origin-any
  "⚠️⚠️ 只给开发用（生产用 `origin-allow` 列白名单）。"
  []
  (constantly true))

(defn origin-ok?
  "这个 Origin 放不放行：没有 Origin（curl / 服务端）⇒ 放行；没配谓词 ⇒ 拒；谓词抛 ⇒ 拒。"
  [opts origin]
  (cond (empty? origin) true
        (nil? (:origin-allowed opts)) false
        :else (try (boolean ((:origin-allowed opts) origin)) (catch Throwable _ false))))
