(ns im.ttalk.agent.mcp.notifier
  "MCP 服务端的**变更广播**：「工具表变了」这类事件发给所有开着的监听流（designs/mcp-push-and-server-core.md §2）。

   ```clojure
   (require '[im.ttalk.agent.mcp.notifier :as notifier]
            '[im.ttalk.agent.mcp.server :as srv])

   (def hub (notifier/notifier))
   (def s (srv/server {:name \"demo\" :version \"1.0\" :tools [...] :notifier hub}))

   ;; 工具表变了（权限档切换、插件装卸……）——发给所有监听者
   (notifier/tools-changed! hub)
   (notifier/close-all! hub)      ;; 停机：每条流都收到 graceful close
   ```

   `server` 是纯值，不能装可变的监听表，所以广播放在这个**独立的可变对象**里：它比 server 值活得久，宿主每条请求
   现组一个 server 值（工具表按权限过滤）也没关系——只要都挂同一个 hub。

   两种监听者：

   | 监听者 | 谁开 | 收什么 |
   |---|---|---|
   | modern（`subscriptions/listen`） | `server/subscriptions-listen!` 的事件源 | 只收它订阅且 server 接受的那几类（规范：MUST NOT 发未请求的类型） |
   | legacy（2025-11-25 及更早） | HTTP 的 GET 推送流、stdio 上 `initialize` 过的连接 | 全部 `list_changed`（legacy 没有订阅过滤，能力位里 `listChanged` 就是承诺） |

   监听者的事件是一个**阻塞的惰性序列**（底下是一条队列）：取下一个元素会等到有事件、`close-all!` 或这条流的
   `closed` future 完成（对端断开 / 停机）为止。注册发生在调用 `subscribe` 的那一刻，不是第一次取元素的时候 ——
   web 层先注册、再回 ack，ack 之后的变化一条都不会漏。

   ⚠️ 事件不缓存、不重放：没人在听时发的通知直接丢（2026 已删除 resume；客户端重连后自己重新 list）。"
  (:require [im.ttalk.agent.mcp.protocol :as p])
  (:import (java.util.concurrent CompletableFuture ConcurrentHashMap LinkedBlockingQueue)
           (java.util.concurrent.atomic AtomicLong)))

(set! *warn-on-reflection* true)

(def ^:private end ::end)

(def ^:private list-changed->filter
  {(p/method :tools-list-changed) "toolsListChanged"
   (p/method :prompts-list-changed) "promptsListChanged"
   (p/method :resources-list-changed) "resourcesListChanged"})

(defn notifier
  "新建一个广播 hub（可变；线程安全）。"
  []
  {::listeners (ConcurrentHashMap.)
   ::seq (AtomicLong. 0)})

(defn notifier? [x] (and (map? x) (contains? x ::listeners)))

(defn- wants?
  "这条监听者要不要这条通知。legacy 监听者（filter = :legacy）收全部；modern 只收订阅过的类型。"
  [filter msg]
  (if (= :legacy filter)
    true
    (let [method (get msg "method")]
      (if-let [k (list-changed->filter method)]
        (true? (get filter k))
        (if (= method (p/method :resources-updated))
          (contains? (set (get filter "resourceSubscriptions")) (get-in msg ["params" "uri"]))
          false)))))

(defn- queue-seq [^LinkedBlockingQueue q]
  (lazy-seq
   (let [x (.take q)]
     (when-not (identical? x end)
       (cons x (queue-seq q))))))

(defn subscribe
  "登记一个监听者，回它的事件序列（阻塞的惰性序列，见 ns 文档）。

   - `filter`  modern：规范化后的 wire filter（`{\"toolsListChanged\" true …}`）；legacy：`:legacy`
   - `closed`  这条流结束的信号（`CompletableFuture`；可为 nil）。完成 ⇒ 注销、序列结束

   宿主一般不直接调它：`server` 的 `:notifier` 选项与 HTTP / stdio 的传输会替你调。"
  ([hub filter] (subscribe hub filter nil))
  ([hub filter ^CompletableFuture closed]
   (let [^ConcurrentHashMap listeners (::listeners hub)
         k (.incrementAndGet ^AtomicLong (::seq hub))
         q (LinkedBlockingQueue.)]
     (.put listeners k {:filter filter :queue q})
     (when closed
       (.whenComplete closed
                      (reify java.util.function.BiConsumer
                        (accept [_ _ _]
                          (.remove listeners k)
                          (.offer q end)))))
     (queue-seq q))))

(defn notify!
  "把一条 JSON-RPC 通知（`{\"method\" … \"params\" …}`，`jsonrpc` 可省）发给要它的监听者。回收到它的监听者个数。
   modern 监听者收到时会被 server 补上 subscription id（`_meta`）。"
  [hub msg]
  (let [msg (cond-> msg (not (contains? msg "jsonrpc")) (assoc "jsonrpc" "2.0"))]
    (reduce (fn [n {:keys [filter ^LinkedBlockingQueue queue]}]
              (if (wants? filter msg)
                (do (.offer queue msg) (inc n))
                n))
            0
            (vals (::listeners hub)))))

(defn tools-changed!
  "`notifications/tools/list_changed`：工具表变了。"
  [hub] (notify! hub {"method" (p/method :tools-list-changed)}))

(defn prompts-changed!
  "`notifications/prompts/list_changed`。"
  [hub] (notify! hub {"method" (p/method :prompts-list-changed)}))

(defn resources-changed!
  "`notifications/resources/list_changed`。"
  [hub] (notify! hub {"method" (p/method :resources-list-changed)}))

(defn resource-updated!
  "`notifications/resources/updated`：只发给订阅了这个 URI 的 modern 监听者（与全部 legacy 监听者）。"
  [hub uri] (notify! hub {"method" (p/method :resources-updated) "params" {"uri" uri}}))

(defn listener-count
  "开着的监听者个数（modern + legacy）。"
  [hub] (.size ^ConcurrentHashMap (::listeners hub)))

(defn close-all!
  "让每条监听流**正常收尾**（modern 流随后写 graceful close response）并清空登记。回关掉的个数。"
  [hub]
  (let [^ConcurrentHashMap listeners (::listeners hub)
        ks (vec (.keySet listeners))]
    (reduce (fn [n k]
              (if-let [{:keys [^LinkedBlockingQueue queue]} (.remove listeners k)]
                (do (.offer queue end) (inc n))
                n))
            0 ks)))
