(ns im.ttalk.agent.a2a.push
  "A2A 推送投递（designs/a2a-module.md §3）：配置存在任务存储里，任务对象缓存自己的配置，每产生一个事件调
   `deliver!`。每份配置（`[task-id config-id]`）一条虚拟线程按产生顺序 `POST` StreamResponse：
   ```
   Content-Type: application/a2a+json
   Authorization: <scheme> <credentials>      （有 authentication 时）
   X-A2A-Notification-Token: <token>          （有 token 时）
   ```
   失败按指数退避重试，至少投递一次（接收端应幂等）；投递线程空闲一分钟退出。
   `check-url`：SSRF 闸（建配置时由操作层调）。"
  (:require [clojure.string :as str]
            [cheshire.core :as json]
            [im.ttalk.http.transport :as ht]
            [im.ttalk.http.jdk-transport :as jdk])
  (:import (java.net Inet4Address Inet6Address InetAddress URI)
           (java.util.concurrent ConcurrentHashMap LinkedBlockingQueue TimeUnit)
           (java.util.concurrent.atomic AtomicLong)))

(set! *warn-on-reflection* true)

;; ── SSRF 闸 ───────────────────────────────────────────

(defn- private-address? [^InetAddress a]
  (or (.isLoopbackAddress a) (.isSiteLocalAddress a) (.isLinkLocalAddress a) (.isAnyLocalAddress a)
      (.isMulticastAddress a)
      (let [b (.getAddress a)]
        (if (instance? Inet4Address a)
          (let [o0 (bit-and (aget b 0) 0xff) o1 (bit-and (aget b 1) 0xff)]
            (or (zero? o0) (and (= o0 100) (<= 64 o1 127))))      ; 0/8、CGNAT 100.64/10
          (= 0xfc (bit-and (aget b 0) 0xfe))))))                    ; IPv6 ULA fc00::/7

(defn check-url
  "校验 webhook URL：scheme 要 http / https；缺省拒绝回环、私网、链路本地、CGNAT 地址与 localhost（主机名先解析再查）。
   回 nil = 通过，否则回原因串。"
  [url allow-private?]
  (let [^URI u (try (URI. (str url)) (catch Exception _ nil))
        scheme (some-> u (.getScheme) str/lower-case)
        host (some-> u (.getHost) (str/replace #"^\[|\]$" ""))]
    (cond
      (nil? u) "malformed URL"
      (not (#{"http" "https"} scheme)) "scheme must be http or https"
      (str/blank? host) "malformed URL"
      allow-private? nil
      (or (= "localhost" (str/lower-case host)) (str/ends-with? (str/lower-case host) ".localhost"))
      "private, loopback or link-local addresses are not allowed"
      :else (let [addrs (try (vec (InetAddress/getAllByName host)) (catch Exception _ []))]
              (cond (empty? addrs) "host does not resolve"
                    (some private-address? addrs) "private, loopback or link-local addresses are not allowed"
                    :else nil)))))

;; ── 投递 ──────────────────────────────────────────────

(defn pusher
  "投递器。opts：:http-transport（clj-http transport，缺省 JDK）、:retries（缺省 3）、:retry-delay-ms（缺省 1000）、
   :timeout-ms（缺省 10000）。"
  ([] (pusher nil))
  ([{:keys [http-transport retries retry-delay-ms timeout-ms]}]
   {:workers (ConcurrentHashMap.)
    :transport (or http-transport (jdk/transport))
    :retries (or retries 3)
    :retry-delay-ms (or retry-delay-ms 1000)
    :timeout-ms (or timeout-ms 10000)
    :stats {:sent (AtomicLong.) :failed (AtomicLong.) :retries (AtomicLong.)}}))

(defn- post! [{:keys [transport timeout-ms]} cfg ^String body]
  (let [auth (get cfg "authentication")
        headers (cond-> {"content-type" "application/a2a+json"}
                  (get auth "scheme") (assoc "authorization" (str (get auth "scheme") " " (get auth "credentials" "")))
                  (get cfg "token") (assoc "x-a2a-notification-token" (get cfg "token")))
        resp (ht/request transport {:method :post :url (get cfg "url") :headers headers :body body
                                           :as :discard :timeout-ms timeout-ms})]
    (<= 200 (long (:status resp)) 299)))

(defn- deliver-one! [{:keys [retries retry-delay-ms stats] :as p} cfg payload]
  (let [body (json/generate-string payload)]
    (loop [attempt 0]
      (let [ok (try (post! p cfg body) (catch Exception _ false))]
        (cond
          ok (.incrementAndGet ^AtomicLong (:sent stats))
          (< attempt (long retries))
          (do (.incrementAndGet ^AtomicLong (:retries stats))
              (Thread/sleep (long (min 30000 (* (long retry-delay-ms) (bit-shift-left 1 attempt)))))
              (recur (inc attempt)))
          :else (.incrementAndGet ^AtomicLong (:failed stats)))))))

(defn- worker-loop [p key ^LinkedBlockingQueue q]
  (loop []
    (if-let [[cfg payload] (.poll q 60 TimeUnit/SECONDS)]
      (do (deliver-one! p cfg payload) (recur))
      (do (.remove ^ConcurrentHashMap (:workers p) key q)
          ;; 摘除前后刚好进来的事件照发完
          (loop [] (when-let [[cfg payload] (.poll q)] (deliver-one! p cfg payload) (recur)))))))

(defn deliver!
  "把一个 StreamResponse 投给若干配置（异步，不阻塞调用方）。"
  [p task-id configs payload]
  (doseq [cfg configs]
    (let [key [task-id (get cfg "id")]
          ^ConcurrentHashMap workers (:workers p)
          q (or (.get workers key)
                (let [nq (LinkedBlockingQueue.)]
                  (if-let [existing (.putIfAbsent workers key nq)]
                    existing
                    (do (Thread/startVirtualThread ^Runnable (fn [] (worker-loop p key nq))) nq))))]
      (.offer ^LinkedBlockingQueue q [cfg payload])))
  nil)

(defn stats
  "投递统计 {:sent :failed :retries :workers}。"
  [p]
  (into {:workers (.size ^ConcurrentHashMap (:workers p))}
        (map (fn [[k ^AtomicLong v]] [k (.get v)])) (:stats p)))
