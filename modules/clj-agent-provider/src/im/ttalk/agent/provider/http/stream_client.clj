(ns im.ttalk.agent.provider.http.stream-client
  "provider 的真流式 —— 传输是 `im.ttalk.http/stream-lines`（clj-http，designs/http-module.md；
   最初为替代 http-kit 的伪流式而写，修 BUG2）。本 ns 只留 provider 语义：parse-fn / process-fn、canonical error
   （超时 / 非 2xx / IO）、模型名核对、限流头、重试与取消登记。

   与 http-kit 客户端的根本区别：http-kit 的 `:as :stream` 等整段响应收完才兑现
   promise（伪流式）；`stream-lines` 用 `BodyHandlers/fromLineSubscriber`（响应式 Flow.Subscriber），
   **每行 SSE 到达即回调**——真增量、非阻塞、可取消、原生背压。

   与现有 stream 处理器无缝衔接：parse-fn / process-fn 复用 stream.anthropic / stream.openai
   的纯函数（parse-sse-line / process-event），传输层只负责把行喂进来。

   回调契约（与 http-kit 版 post-stream-async 一致）：
   - :on-token    (fn [token-data] ...)   每个 token/事件产出
   - :on-complete (fn [final-state] ...)   流正常结束
   - :on-error    (fn [{:keys [error cause status]}] ...)  连接/解析/非 2xx 失败

   返回 {:future CompletableFuture :cancel (fn [])}：
   - future 在流结束（或失败）时完成；
   - cancel 取消上游 HTTP（客户端断连/超时/用户停止时调用，不再消耗 token）。"
  (:require [cheshire.core :as json]
            [clojure.string]
            [taoensso.timbre :as log]
            [im.ttalk.agent.async :as async]
            [im.ttalk.agent.filter :as flt]
            [im.ttalk.http :as http]
            [im.ttalk.http.jdk-transport :as jdk-transport]
            [im.ttalk.http.transport :as transport]
            [im.ttalk.http.failure :as failure]
            [im.ttalk.agent.model.error :as errors]
            [im.ttalk.agent.streaming :as streaming]
            [im.ttalk.agent.provider.common.rate-limit :as rate-limit]
            [im.ttalk.agent.provider.http.retry :as retry]
            [im.ttalk.agent.provider.http.client :as http-client]
            [im.ttalk.agent.retry :as core-retry])
  (:import [java.util.concurrent CancellationException CompletableFuture]
           [java.util.concurrent.atomic AtomicBoolean]
           [java.util.function BiFunction]))

(set! *warn-on-reflection* true)

;;; ============================================================
;;; 共享 HttpClient（连接池复用；executor 可换虚拟线程）
;;; ============================================================

(def ^{:doc "默认共享 HttpClient——与非流式 http.client 同一实例（同一连接池 / 虚拟线程 executor），
   避免两套独立连接池。"}
  default-client
  http-client/default-client)

(defn- timeout-error [provider first? limit]
  (errors/error :timeout-error
                (str "流式" (if first? "空闲" "首字节") "超时（" limit "ms 内没有收到数据）")
                {:provider provider :retryable? true
                 :code (if first? :idle-timeout :first-byte-timeout)}))

(defn- io-error
  "传输层异常 ⇒ canonical error；网络错补上细分 `:code`（`im.ttalk.http.failure/classify`：
   :name-resolution-error / :connection-error / :secure-connection-error），`:retryable?` 判定不变。"
  [raw]
  (let [t (loop [x raw seen #{}]
            (if (and (instance? Throwable x)
                     (not (contains? seen x))
                     (or (instance? java.util.concurrent.CompletionException x)
                         (instance? java.util.concurrent.ExecutionException x))
                     (.getCause ^Throwable x))
              (recur (.getCause ^Throwable x) (conj seen x))
              x))
        e (errors/exception->error t)
        data (ex-data t)
        transport-kind (::transport/error data)
        kind (cond
               (transport/error? t)
               (if (= :unknown-io transport-kind)
                 (failure/classify (::transport/cause data))
                 transport-kind)
               (instance? java.io.IOException t) (failure/classify t))]
    (cond-> e
      (and (transport/error? t) (not= :invalid-request transport-kind)
           (not= :cancelled-error transport-kind))
      (assoc :type :network-error)
      (and kind (not= kind :unknown) (nil? (:code e))) (assoc :code kind))))

(defn- unwrap-exception [^Throwable t]
  (loop [x t seen #{}]
    (if (and (some? x)
             (not (contains? seen x))
             (or (instance? java.util.concurrent.CompletionException x)
                 (instance? java.util.concurrent.ExecutionException x))
             (some? (.getCause x)))
      (recur (.getCause x) (conj seen x))
      x)))

(defn- resolve-transport
  "`:http-transport` 是插件边界；迁移期只把 JDK HttpClient 的 `:client` 包起来。"
  [{:keys [http-transport client]}]
  (cond
    http-transport (transport/assert-transport! http-transport)
    (instance? java.net.http.HttpClient client) (jdk-transport/transport {:client client})
    (some? client) (transport/invalid-request! ":client 只接受 java.net.http.HttpClient；换实现请用 :http-transport")
    :else @http-client/default-transport))

;;; ============================================================
;;; 入口
;;; ============================================================

(defn post-stream-async
  "真流式 POST。opts:
   - :headers :body :timeout
   - :parse-fn :process-fn :initial-state   （复用 stream 处理器）
   - :on-token :on-complete :on-error       （**终止回调只触发一次**：watchdog / 模型核对 / 取消竞争时先到者为准）
   - :provider  （错误归一化用，可选）
   - :client    （自定义 HttpClient，可选）
   designs/provider-reliability.md §4 / §6 新增（均可选，不给即旧行为）：
   - :first-byte-ms  从发出请求到第一行 SSE 到达的上限（缺省 = :idle-ms）
   - :idle-ms        相邻两行之间的上限（SSE 注释心跳行也算活动）
                     超时 → on-error 收 {:type :timeout-error :retryable? true
                                        :code :first-byte-timeout | :idle-timeout}，并取消上游
   - :check-model    {:requested \"m\" :model-fn (fn [state] model)}：每行处理后若尚未核对且 model-fn
                     给出非空模型名 → 比较；不一致 → on-error 收 :model-mismatch，**该行 token 不投递**
   - :on-headers     (fn [status headers]) 响应头到达时调用（限流快照 / 错误带头）

   非 2xx：错误体 + 响应头经 `http.client/response->error` 归一（业务码表、Retry-After）。

   返回 {:future :cancel}。"
  [url {:keys [headers body timeout parse-fn process-fn initial-state
               on-token on-complete on-error on-headers provider client
               http-transport
               first-byte-ms idle-ms check-model]
        :or   {initial-state {}}}]
  (let [state         (atom initial-state)
        done?         (AtomicBoolean. false)
        handle        (promise)
        model-done?   (atom (nil? check-model))
        finish-error! (fn [e] (when (.compareAndSet done? false true)
                                (when on-error (on-error e))))
        mismatch      (fn [st]
                        (when-not @model-done?
                          (when-let [m (not-empty (some-> ((:model-fn check-model) st) str))]
                            (reset! model-done? true)
                            (let [req (:requested check-model)]
                              (when (and (string? req) (seq req) (not= req m))
                                (errors/error :provider-error
                                              (str "请求的模型是 " req "，服务端却以 " m " 作答")
                                              {:provider provider :status 200 :retryable? false
                                               :code :model-mismatch}))))))
        on-line       (fn [line]
                        (when-not (.get done?)
                          (try
                            (when-let [ev (parse-fn line)]
                              (let [[new-state token] (process-fn ev @state)]
                                (reset! state new-state)
                                (if-let [mm (when check-model (mismatch new-state))]
                                  (do (finish-error! mm)
                                      ((:cancel @handle)))
                                  (when (and token on-token) (on-token token)))))
                            (catch Throwable t
                              ;; 单行处理异常不应中断整条流；记录并继续
                              (log/warn "流式行处理异常，已跳过" {:error (.getMessage t)})))))
        h             (transport/stream-lines
                        (resolve-transport {:http-transport http-transport :client client})
                        {:method :post
                         :url url
                         ;; Content-Type: application/json 由 http/build-request 在调用方没给时补上
                         ;; （缺了它 MiniMax 解析不到 body 报"缺 messages"）
                         :headers (merge http-client/*default-headers* headers)
                         :body (if (string? body) body (json/generate-string body))
                         :timeout-ms (or timeout 300000)
                         :first-byte-ms first-byte-ms
                         :idle-ms idle-ms
                         :on-response (fn [status hs] (when on-headers (on-headers status hs)))
                         :on-line on-line})
        _             (deliver handle h)
        ;; 终止回调在返回的 future 完成**之前**触发（调用方 @future 之后即可读 result / err）
        fut           (.handle ^CompletableFuture (:future h)
                               (reify BiFunction
                                 (apply [_ v t]
                                   (let [t (unwrap-exception t)]
                                     (cond
                                     (nil? t)
                                     (if (contains? v :body)
                                       ;; 非 2xx：错误体（+ 响应头）⇒ canonical error（业务码表、Retry-After）
                                       (let [b (:body v)
                                             parsed (try (json/parse-string b true) (catch Exception _ b))]
                                         (finish-error! (http-client/response->error
                                                          {:status (:status v) :body parsed :headers (:headers v)}
                                                          (or provider :unknown))))
                                       (when (.compareAndSet done? false true)
                                         (when on-complete (on-complete @state))))

                                     (http/timeout-error? t)
                                     (finish-error! (timeout-error provider (= :idle (http/timeout-error? t))
                                                                   (:limit-ms (ex-data t))))

                                     (and (transport/error? t :timeout-error)
                                          (= :timeout-error (::transport/error (ex-data t))))
                                     (finish-error! (timeout-error provider
                                                                   (= :idle (get (::transport/data (ex-data t)) :phase))
                                                                   (:limit-ms (::transport/data (ex-data t)))))

                                     (instance? CancellationException t)
                                     (finish-error! (errors/exception->error t))

                                     :else
                                     (finish-error! (io-error t))))
                                   v)))]
    {:future fut
     :cancel (:cancel h)}))

(defn- deliver-built
  "on-complete 的公共实现：build-response 抛错进 err 通道（此前在 subscriber.onComplete 里抛，
   被吞成「流式响应未产出结果」，原始错误丢失）；成功则按响应头挂 :rate-limit（§6）。"
  [build-response headers-atom result err state]
  (try
    (let [r (build-response state)
          rl (rate-limit/parse-rate-limit @headers-atom)]
      (deliver result (cond-> r (and rl (map? r) (not (:rate-limit r))) (assoc :rate-limit rl))))
    (catch Throwable t
      (deliver err (errors/exception->error t)))))

(defn post-stream-deferred
  "post-stream-async 的**异步**包装：不阻塞，返回 deferred<最终响应>。

   opts 与语义（含 `:retry` 的「未出 token 才重试」、取消返回空响应、
   `:provider-error` 兜底）与 `post-stream-sync` **逐字相同**——两者共用同一批
   判据，差别只有两处：等流结束用 `flt/fbind` 而不是 `@future`；重试退避用
   `async/delayed` 而不是 `Thread/sleep`（异步路径上 sleep 会睡掉传输层
   executor 的线程）。

   **取消登记的线程**：`streaming/*register-cancel*` 是动态 var，只在调用线程
   可见。故本函数在**进入时**就把它取出来闭包住，重试 attempt（跑在完成线程上）
   照样登记得上——同步版靠「整个 loop 都在调用线程」天然成立，异步版必须显式
   把它带过去。见 docs/async-chat-model-design.md §6.1。"
  [url {:keys [make-initial-state build-response provider on-token retry] :as opts}]
  (let [retry-cfg (cond
                    (true? retry) retry/default-retry-opts
                    (map? retry)  (merge retry/default-retry-opts retry)
                    :else         nil)
        ;; 在调用线程取出登记函数，跨线程照样用得上
        register! (or streaming/*register-cancel* (fn [_] nil))]
    (letfn [(settle [n result err tokens-out? cancelled? attempt-fn]
              (cond
                @cancelled? (build-response (make-initial-state))

                (realized? err)
                (let [e @err]
                  (if (and retry-cfg
                           (< n (:max-retries retry-cfg))
                           (core-retry/retry-error? e retry-cfg)
                           (not @tokens-out?))
                    (flt/fbind (async/delayed (retry/compute-backoff n retry-cfg))
                               (fn [_] (attempt-fn (inc n))))
                    (errors/throw! e)))

                (realized? result) @result

                :else (errors/throw! (errors/error :provider-error
                                                   "流式响应未产出结果"
                                                   {:provider provider}))))
            (attempt [n]
              (let [result (promise)
                    err    (promise)
                    tokens-out? (atom false)
                    cancelled?  (atom false)
                    hdrs        (atom nil)
                    {:keys [future cancel]}
                    (post-stream-async
                      url
                      (-> opts
                          (dissoc :make-initial-state :build-response :retry)
                          (assoc :initial-state (make-initial-state)
                                 :on-token (when on-token
                                             (fn [t]
                                               ;; 暂定的工具调用增量（`:partial? true`，SA-05）不算「已交付」：
                                               ;; 它从不被当成调用，重试后会从头再来一遍
                                               (when-not (:partial? t) (reset! tokens-out? true))
                                               (on-token t)))
                                 :on-headers (fn [status h]
                                               (reset! hdrs h)
                                               (when-let [f (:on-headers opts)] (f status h)))
                                 :on-complete (fn [state] (deliver-built build-response hdrs result err state))
                                 :on-error (fn [e] (deliver err e)))))]
                (when cancel
                  (register! (fn [] (reset! cancelled? true) (cancel))))
                ;; 取消会让 future 抛 CancellationException / onError——宽 catch 后照常进判定
                (-> (flt/fcatch future (fn [_] nil))
                    (flt/fbind (fn [_] (settle n result err tokens-out? cancelled? attempt))))))]
      (attempt 0))))

(defn post-stream-sync
  "post-stream-async 的同步包装：阻塞当前线程直至流结束，返回最终响应（保持同步签名）。

   之前 openai_compat / anthropic / dashscope 三处各自手写同一套
   「promise 对 + 包装 cancel + cond 分派」编排，现统一收敛于此。

   在 post-stream-async 的 opts 之外新增/替代：
   - :make-initial-state (fn [] state)        初始状态构造器（取消时再次调用以构建空响应）
   - :build-response     (fn [final-state])   流结束时构建最终响应
   - （post-stream-async 的 :first-byte-ms / :idle-ms / :check-model / :on-headers 原样透传；
     成功响应按响应头挂 :rate-limit，designs/provider-reliability.md §4 / §6）
   - :retry              建链阶段重试（opt-in，同 http.retry/maybe-with-retry 约定：
                         true → 默认配置；map → 合并 default-retry-opts）。
                         仅当失败可重试（`im.ttalk.agent.retry/retry-error?`：canonical error
                         的 :retryable?，配置可用 :skip-types / :retryable? 改判据）**且尚未向
                         on-token 流出任何 token** 时退避重试——token 已出说明调用方
                         已观察到部分输出，重试会重复内容，此时按原样抛错。
                         流式错误体不带响应头，故不支持 Retry-After，只走指数退避。
   （:initial-state / :on-complete / :on-error 由本函数接管，调用方不再传。）

   取消语义：包装的 cancel 登记到 im.ttalk.agent.streaming 的在途注册表（每次
   attempt 重新登记，替换为最新 cancel）；被调用时先标记本地 cancelled? 再取消上游。
   取消会让 java.net.http 触发 onError（连接中止）或让 future 抛 CancellationException
   ——故 @future 宽 catch，且 cond 里 cancelled? 优先于 err。取消返回空响应，不抛错、
   不重试。

   失败：err 已兑现 → 按 D5 canonical error 抛出；流结束但无结果 → :provider-error。"
  [url {:keys [make-initial-state build-response provider on-token retry] :as opts}]
  (let [retry-cfg (cond
                    (true? retry) retry/default-retry-opts
                    (map? retry)  (merge retry/default-retry-opts retry)
                    :else         nil)]
    (loop [attempt 0]
      (let [result (promise)
            err    (promise)
            tokens-out? (atom false)
            hdrs   (atom nil)
            {:keys [future cancel]}
            (post-stream-async
              url
              (-> opts
                  (dissoc :make-initial-state :build-response :retry)
                  (assoc :initial-state (make-initial-state)
                         :on-token (when on-token
                                     (fn [t]
                                               ;; 暂定的工具调用增量（`:partial? true`，SA-05）不算「已交付」：
                                               ;; 它从不被当成调用，重试后会从头再来一遍
                                               (when-not (:partial? t) (reset! tokens-out? true))
                                               (on-token t)))
                         :on-headers (fn [status h]
                                       (reset! hdrs h)
                                       (when-let [f (:on-headers opts)] (f status h)))
                         :on-complete (fn [state] (deliver-built build-response hdrs result err state))
                         :on-error (fn [e] (deliver err e)))))
            cancelled? (atom false)
            _ (streaming/register-cancel! (fn [] (reset! cancelled? true) (when cancel (cancel))))]
        (try @future                     ;; 阻塞直到流结束（保持同步签名）
             (catch Throwable _ nil))
        (cond
          @cancelled?        (build-response (make-initial-state))
          (realized? err)
          (let [e @err]
            (if (and retry-cfg
                     (< attempt (:max-retries retry-cfg))
                     (core-retry/retry-error? e retry-cfg)
                     (not @tokens-out?))
              (do (Thread/sleep (long (retry/compute-backoff attempt retry-cfg)))
                  (recur (inc attempt)))
              (errors/throw! e)))
          (realized? result) @result
          :else (errors/throw! (errors/error :provider-error
                                             "流式响应未产出结果"
                                             {:provider provider})))))))
