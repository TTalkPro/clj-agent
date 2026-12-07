(ns im.ttalk.agent.provider.stream.anthropic
  "Anthropic 流式响应处理

   处理 Anthropic API 的 SSE 流式响应。
   构建的响应格式与非流式调用兼容，并支持统一响应转换。

   Anthropic 的流式事件类型：
   - message_start:       消息开始
   - content_block_start: 内容块开始
   - content_block_delta: 内容块增量（文本或工具输入）
   - content_block_stop:  内容块结束
   - message_delta:       消息增量
   - message_stop:        消息结束

   使用示例：

   (require '[im.ttalk.agent.provider.stream.anthropic :as stream])

   ;; 处理流式响应块
   (let [[new-state token-data] (stream/process-event event state)]
     (when token-data
       (print (:token token-data))))

   ;; 构建统一格式响应
   (stream/normalize-response final-state)"
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [taoensso.timbre :as log]
            [im.ttalk.agent.model.error :as errors]
            [im.ttalk.agent.model.message :as msg]
            [im.ttalk.agent.model.response :as response]
            [im.ttalk.agent.provider.common.business-codes :as codes]))

(set! *warn-on-reflection* true)

;;; ============================================================
;;; 状态管理
;;; ============================================================

;; 累积器（顶层 :accumulated/:reasoning-accumulated 与块内 :text/:thinking/:input）
;; 用 StringBuilder 而非字符串拼接：逐 token `(str acc t)` 对长度 n 的回复是 O(n²)。
;; SSE 行由 Flow.Subscriber 串行投递（onNext 不并发、state 走 reset! 无重试），
;; 原地 append 安全；build/normalize 时统一物化为 String。

(defn make-initial-state
  "创建流式处理的初始状态

   返回：
   状态 map {:accumulated StringBuilder :index 0 :content-blocks {} :message nil}"
  []
  {:accumulated (StringBuilder.)
   :reasoning-accumulated (StringBuilder.)
   :index 0
   :content-blocks {}
   :message nil})

(defn- append-str
  "向（可能尚不存在的）StringBuilder 累积器追加一段文本，返回该 StringBuilder。
   已有字符串（如 content_block_start 自带 :text \"\"）转为累积器并保留内容；
   非字符串占位（如 tool_use 块自带 :input {}）一律换新累积器起步。"
  ^StringBuilder [existing ^String s]
  (let [^StringBuilder sb (cond
                            (instance? StringBuilder existing) existing
                            (string? existing) (StringBuilder. ^String existing)
                            :else (StringBuilder.))]
    (when s (.append sb s))
    sb))

(defn- materialize-block
  "把内容块里累积用的 StringBuilder 字段物化为 String（幂等；非累积器字段原样保留）。"
  [block]
  (reduce (fn [b k]
            (if (instance? StringBuilder (get b k))
              (update b k str)
              b))
          block
          [:text :thinking :input]))

;;; ============================================================
;;; SSE 解析
;;; ============================================================

(defn parse-sse-line
  "解析 SSE 数据行

   参数：
   - line: SSE 行字符串（如 \"data: {...}\"）

   返回：
   解析后的 JSON 对象或 nil

   示例：
   (parse-sse-line \"data: {\\\"type\\\": \\\"message_start\\\"}\")
   ; => {:type \"message_start\" ...}"
  [line]
  (when (and line (str/starts-with? line "data: "))
    (let [data-str (subs line 6)]
      (when-not (= data-str "[DONE]")
        (try
          (json/parse-string data-str true)
          ;; 不静默吞错：半截 JSON / 断流时记 warn，避免最终响应"看似正常但缺内容"难以排障。
          (catch Exception e
            (log/warn "Anthropic SSE 行 JSON 解析失败，已跳过该行"
                      {:data-preview (subs data-str 0 (min 200 (count data-str)))
                       :error (.getMessage e)})
            nil))))))

;;; ============================================================
;;; 流式处理
;;; ============================================================

(defn process-event
  "处理流式事件

   参数：
   - event: 解析后的 SSE 事件（JSON 对象）
   - state: 当前累积状态

   返回：
   [更新后的状态, token-data 或 nil]

   token-data 格式：
   {:token \"...\" :index n}

   示例：
   (let [[new-state token] (process-event event state)]
     (when token
       (print (:token token))))"
  [event state]
  (let [event-type (:type event)]
    (case event-type
      ;; 消息开始 - 保存消息元数据
      "message_start"
      [(assoc state :message (:message event)) nil]

      ;; 内容块开始 - 记录块信息
      "content_block_start"
      (let [block (:content_block event)
            block-index (:index event)]
        [(update state :content-blocks assoc block-index block)
         ;; tool_use 块开头：发一个暂定部件（带 id / name，参数增量为空），SA-05
         (when (= "tool_use" (:type block))
           {:tool-call-deltas [{:index block-index :id (:id block) :name (:name block) :args-delta ""}]
            :partial? true})])

      ;; 内容块增量更新 - 处理文本流
      "content_block_delta"
      (let [delta (:delta event)
            delta-type (:type delta)]
        (cond
          ;; 文本增量：同时累积到 :accumulated 和对应内容块的 :text，
          ;; 使 build-response 走内容块路径（真实流总会先发 content_block_start）时文本不丢
          (= delta-type "text_delta")
          (let [text (:text delta)
                block-index (:index event)
                new-index (inc (:index state))]
            (.append ^StringBuilder (:accumulated state) ^String text)
            [(-> state
                 (assoc :index new-index)
                 (update-in [:content-blocks block-index :text] append-str text))
             {:token text
              :index new-index}])

          ;; 工具输入增量（JSON 片段）
          ;; 注意：content_block_start 的 tool_use 块自带 :input {}（空 map），
          ;; 不能直接向其追加否则会拼成 "{}{...}" 致 cheshire 只解析出 {}，
          ;; 工具参数整体丢失。append-str 对非 StringBuilder 占位一律换新累积器起步。
          (= delta-type "input_json_delta")
          (let [block-index (:index event)
                partial-json (:partial_json delta)]
            [(update-in state [:content-blocks block-index :input]
                        append-str partial-json)
             ;; 暂定部件（SA-05）：只给界面预览，最终参数以 content_block_stop 解析的为准
             (when (seq partial-json)
               {:tool-call-deltas [(cond-> {:index block-index :args-delta partial-json}
                                     (get-in state [:content-blocks block-index :id])
                                     (assoc :id (get-in state [:content-blocks block-index :id])))]
                :partial? true})])

          ;; 思考/推理增量（extended thinking）：累积到块 :thinking 与顶层 :reasoning-accumulated，
          ;; 通过 :reasoning-token 单独 emit（不放进 :token，避免污染答案流）
          (= delta-type "thinking_delta")
          (let [thinking (:thinking delta)
                block-index (:index event)]
            (.append ^StringBuilder (:reasoning-accumulated state) ^String thinking)
            [(update-in state [:content-blocks block-index :thinking] append-str thinking)
             {:reasoning-token thinking
              :reasoning? true}])

          ;; 思考块签名增量：挂到对应块（便于多轮 thinking 回传）
          (= delta-type "signature_delta")
          (let [block-index (:index event)]
            [(assoc-in state [:content-blocks block-index :signature] (:signature delta))
             nil])

          ;; 其他增量类型
          :else
          [state nil]))

      ;; 内容块结束 - 解析工具输入
      "content_block_stop"
      (let [block-index (:index event)
            block (get-in state [:content-blocks block-index])]
        (if (and (= (:type block) "tool_use")
                 (instance? StringBuilder (:input block)))
          ;; 物化并解析累积的 JSON 字符串
          (let [parsed-input (try
                               (json/parse-string (str (:input block)) true)
                               (catch Exception _ {}))]
            [(assoc-in state [:content-blocks block-index :input] parsed-input)
             nil])
          [state nil]))

      ;; 消息增量更新（delta 含 stop_reason；usage 在事件顶层，需并入 message.usage）
      "message_delta"
      [(update state :message
               (fn [m]
                 (-> (merge m (:delta event))
                     (update :usage merge (:usage event)))))
       nil]

      ;; 消息结束
      "message_stop"
      [state nil]

      ;; 流式错误事件（如 overloaded_error / api_error）：记录到 state
      "error"
      [(assoc state :error (:error event)) nil]

      ;; 其他事件类型
      [state nil])))

;;; ============================================================
;;; 响应构建
;;; ============================================================

(defn build-response
  "从流式状态构建最终响应（Anthropic 原始格式）

   参数：
   - state: 最终累积状态

   返回：
   与非流式调用兼容的 Anthropic 响应格式

   示例：
   (build-response final-state)
   ; => {:id \"...\" :content [...] :stop_reason \"end_turn\" ...}"
  [state]
  ;; 流内错误帧 → canonical error（overloaded_error 可重试、billing_error 欠费、
  ;; prompt is too long 超长…，designs/provider-reliability.md §1）。原始帧保留在 :context。
  (when-let [err (:error state)]
    (errors/throw! (assoc (codes/stream-error :anthropic err) :stream? true)))
  (let [message (:message state)
        accumulated (str (:accumulated state))
        content-blocks (:content-blocks state)]
    ;; 构建与同步调用返回格式兼容的响应
    (-> message
        (assoc :content
               (if (seq content-blocks)
                 ;; 有内容块时，按索引排序后返回（物化累积期的 StringBuilder 字段）
                 (->> content-blocks
                      (sort-by first)
                      (mapv (comp materialize-block second)))
                 ;; 只有累积文本时，构造文本块
                 [{:type "text" :text accumulated}])))))

(defn- extract-text-from-blocks
  "从内容块中提取文本"
  [content-blocks accumulated]
  (if (seq content-blocks)
    (->> content-blocks
         vals
         (filter #(= (:type %) "text"))
         (map :text)
         (str/join "\n"))
    accumulated))

(defn- extract-tool-calls-from-blocks
  "从内容块中提取工具调用"
  [content-blocks]
  (when (seq content-blocks)
    (->> content-blocks
         vals
         (filter #(= (:type %) "tool_use"))
         (mapv (fn [{:keys [id name input]}]
                 ;; Anthropic wire 的 tool_use 块字段叫 :input；统一响应形状为 :args
                 (msg/tool-call id name input))))))

(defn normalize-response
  "从流式状态构建统一格式响应

   参数：
   - state: 最终累积状态

   返回：
   统一响应格式：
   {:text \"...\"
    :tool-calls [{:id :name :args}]
    :usage {:input-tokens n :output-tokens m :total-tokens t}
    :finish-reason :stop | :tool-use | :max-tokens
    :provider :anthropic
    ...}

   示例：
   (normalize-response final-state)
   ; => {:text \"你好\"
   ;     :tool-calls []
   ;     :finish-reason :stop
   ;     :provider :anthropic}"
  [state]
  (let [message (:message state)
        accumulated (str (:accumulated state))
        content-blocks (update-vals (:content-blocks state) materialize-block)
        text (extract-text-from-blocks content-blocks accumulated)
        tool-calls (extract-tool-calls-from-blocks content-blocks)
        reasoning (str (:reasoning-accumulated state))]
    (response/make-response
      :id (:id message)
      :model (:model message)
      :text (when (seq text) text)
      :reasoning (when (seq reasoning) reasoning)
      :tool-calls (when (seq tool-calls) tool-calls)
      :usage (:usage message)
      :finish-reason (:stop_reason message)
      :provider :anthropic)))

;;; ============================================================
;;; 流处理器工厂
;;; ============================================================

(defn make-stream-processor
  "创建流处理器

   返回：
   处理器 map，包含：
   - :process-fn  处理函数 (fn [event state] -> [new-state token-data])
   - :initial-state 初始状态

   示例：
   (let [{:keys [process-fn initial-state]} (make-stream-processor)]
     ;; 处理流
     (let [final-state (reduce ...)]
       (build-response final-state)))"
  []
  {:process-fn process-event
   :initial-state (make-initial-state)})

