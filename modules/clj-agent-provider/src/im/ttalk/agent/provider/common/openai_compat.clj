(ns im.ttalk.agent.provider.common.openai-compat
  "OpenAI 兼容 API 调用

   提供 OpenAI 风格 API 的通用调用代码，供多个 Provider 复用：
   - OpenAI
   - 智谱 AI (ZhiPu)
   - Ollama
   - 其他 OpenAI 兼容 API

   使用示例：

   (require '[im.ttalk.agent.provider.common.openai-compat :as compat])

   ;; 同步调用
   (compat/call-api api-url api-key config messages tools)

   ;; 流式调用
   (compat/call-api-stream api-url api-key config messages tools on-token)"
  (:require [im.ttalk.agent.provider.http.client :as http]
            [im.ttalk.agent.provider.http.stream-client :as stream-client]
            [im.ttalk.agent.provider.common.thinking :as thinking]
            [im.ttalk.agent.provider.common.request-hook :as hook]
            [im.ttalk.agent.provider.schema.openai :as schema]
            [im.ttalk.agent.provider.schema.strict :as strict]
            [im.ttalk.agent.provider.stream.openai :as stream]
            [im.ttalk.agent.filter :as flt]
            [im.ttalk.agent.model.error :as errors]))

(set! *warn-on-reflection* true)

;;; ============================================================
;;; 参数构建
;;; ============================================================

(defn- ->wire-tool-choice
  "将 core 下发的中立 tool-choice 翻译为 OpenAI wire 形态。
   关键字 :auto/:required/:none → 字符串；其余（字符串 / {:type \"function\" ...} 指定工具）原样透传。"
  [tc]
  (case tc
    :auto "auto"
    :required "required"
    :none "none"
    tc))

(defn build-messages
  "构建消息列表（含系统提示）

   参数：
   - system-prompt: 系统提示（可选）
   - messages:      消息列表

   返回：
   完整消息列表"
  [system-prompt messages]
  (if system-prompt
    (into [{:role "system" :content system-prompt}] messages)
    (vec messages)))

(defn- wire-stream-options
  "决定要不要发 `stream_options`：流式时缺省开 `include_usage`；显式 `false` 或 `{}`
   表示不要；其余显式值只在流式时透传。非流式一律不发（OpenAI 规范只许流式带）。"
  [stream-options stream?]
  (when stream?
    (cond
      (nil? stream-options) {:include_usage true}
      (or (false? stream-options)
          (and (map? stream-options) (empty? stream-options))) nil
      :else stream-options)))

(defn build-params
  "构建 API 请求参数

   参数：
   - config:       配置 map，支持：
     - 必需：:model
     - 采样/提示词控制：:max-tokens :temperature :top-p :stop
       :frequency-penalty :presence-penalty :seed :n :tool-choice :user
       :logprobs :top-logprobs :thinking（GLM 等支持思考开关的模型）
     - 工具调用：:tool-choice :parallel-tool-calls（并行工具调用开关）
     - 推理控制：:reasoning-effort（o 系列 / GPT-5）:verbosity（GPT-5 输出冗长度）
     - 多模态输出：:modalities（如 [text audio] 文本+语音）:audio（{:voice .. :format ..}）
     - 系统提示：:system-prompt
     - 结构化输出：:response-format（json_object 或 json_schema+strict 模式）
     - 流式用量：:stream-options（OpenAI 标准 `stream_options`；流式缺省
       `{:include_usage true}`，显式 `false` / `{}` 关闭；非流式恒不发）
     - 专有参数逃生通道：:extra-body（map，直接 merge 进请求体，覆盖各家私有字段）；
       要**删**库生成的键用 :configure-request（见 request-body / common.request-hook）
     - 统一思考档位：:thinking-effort / :thinking-enabled / :thinking-style（见 common.thinking；
       显式 :thinking / :reasoning-effort 优先，原样透传）
   - messages:     消息列表
   - tool-schemas: 工具 schema 列表

   返回：
   API 参数 map

   说明：
   - temperature/top_p 改为「存在才设」—— 不再强塞默认值（推理类模型对此敏感）。
   - OpenAI 兼容协议的 prompt caching 是自动的，无需 cache_control；命中情况见
     响应 usage 的 prompt_tokens_details.cached_tokens（OpenAI）/ prompt_cache_hit_tokens（DeepSeek）。"
  ([config messages tool-schemas] (build-params config messages tool-schemas false))
  ([{:keys [model max-tokens system-prompt temperature top-p stop response-format
            frequency-penalty presence-penalty seed n tool-choice user
            logprobs top-logprobs thinking parallel-tool-calls reasoning-effort verbosity
            modalities audio
            do-sample tool-stream request-id user-id stream-options extra-body]
     :as config}
    messages tool-schemas stream?]
  (let [msgs (build-messages system-prompt messages)
        stream-options (wire-stream-options stream-options stream?)]
    (cond-> (merge {:model model
                    :messages msgs}
                   ;; 统一思考档位（显式 :thinking / :reasoning-effort 在场时不生成对应字段）
                   (thinking/openai-fields config stream?))
      max-tokens                (assoc :max_tokens max-tokens)
      (some? temperature)       (assoc :temperature temperature)
      (some? top-p)             (assoc :top_p top-p)
      (seq tool-schemas)        (assoc :tools tool-schemas)
      tool-choice               (assoc :tool_choice (->wire-tool-choice tool-choice))
      ;; 并行工具调用开关（OpenAI：默认 true；置 false 强制一次一个工具）
      (some? parallel-tool-calls) (assoc :parallel_tool_calls parallel-tool-calls)
      (seq stop)                (assoc :stop stop)
      ;; 结构化输出：response-format 透传（{:type "json_object"} 或
      ;; {:type "json_schema" :json_schema {:name .. :strict true :schema {...}}}）
      response-format           (assoc :response_format response-format)
      ;; 推理档位（o 系列 / GPT-5：low|medium|high；仅显式提供时发送）
      reasoning-effort          (assoc :reasoning_effort reasoning-effort)
      ;; 输出冗长度（GPT-5：low|medium|high）
      verbosity                 (assoc :verbosity verbosity)
      ;; 多模态输出（gpt-4o-audio 等）：modalities ["text" "audio"]、audio {:voice .. :format ..}
      (seq modalities)          (assoc :modalities modalities)
      audio                     (assoc :audio audio)
      (some? frequency-penalty) (assoc :frequency_penalty frequency-penalty)
      (some? presence-penalty)  (assoc :presence_penalty presence-penalty)
      (some? seed)              (assoc :seed seed)
      (some? n)                 (assoc :n n)
      user                      (assoc :user user)
      (some? logprobs)          (assoc :logprobs logprobs)
      (some? top-logprobs)      (assoc :top_logprobs top-logprobs)
      ;; 思考/推理开关（GLM 系列：{:type "enabled"|"disabled" :clear_thinking bool}；
      ;; 仅在显式提供时发送，不影响其他 provider）
      thinking                  (assoc :thinking thinking)
      ;; GLM 对话补全文档字段（仅显式提供时发送）
      (some? do-sample)         (assoc :do_sample do-sample)
      (some? tool-stream)       (assoc :tool_stream tool-stream)
      request-id                (assoc :request_id request-id)
      user-id                   (assoc :user_id user-id)
      ;; 流式 usage：缺省 {:include_usage true}，显式 false / {} 关闭；非流式不发
      (some? stream-options)    (assoc :stream_options stream-options)
      (map? extra-body)         (merge extra-body)))))

(defn request-body
  "发出前的**最终请求体**：`build-params` → 流式补 `:stream true` → 宿主钩子
   `:configure-request`（见 common.request-hook）。

   四条调用路径（同步 / 流式 / 两条 deferred）都只经这里取请求体，钩子因此
   只有一处、且看得见思考字段、`:extra-body` 与 `:stream`（宿主可按 `stream`
   做各家私有规则）。"
  [config messages tool-schemas stream?]
  (hook/apply-hook config
                   (cond-> (build-params config messages tool-schemas stream?)
                     stream? (assoc :stream true))))

(defn effective-api-url
  "这一次请求实际发往的 URL：config 带 `:strict-api-url`（provider 声明 strict 只在另一个端点生效，
   如 DeepSeek 的 /beta）且有工具带 `strict: true` ⇒ 改走它；否则原 api-url。"
  [api-url config tool-schemas]
  (if (and (:strict-api-url config)
           (some #(true? (get-in % [:function :strict])) tool-schemas))
    (:strict-api-url config)
    api-url))

(defn wire-tools
  "工具列表 → OpenAI wire 工具（provider 感知的 strict，TS-07）。

   方言由 config 的 `:strict-dialect` 定（OpenAI 官方预设 `:openai-strict`，其余 OpenAI 兼容缺省 nil = 不认 strict）；
   `:strict-tools true` 对所有工具开 strict，工具上显式 `:strict` 优先。见 `schema.strict`。"
  [config tools]
  (schema/tools->schemas tools (strict/opts config nil)))

;;; ============================================================
;;; 消息构建
;;; ============================================================

(defn build-tool-result
  "构建工具结果消息

   参数：
   - tool-id: 工具调用 ID
   - content: 结果内容

   返回：
   tool 消息 map"
  [tool-id content]
  {:role "tool"
   :tool_call_id tool-id
   :content (if (string? content) content (pr-str content))})

;;; ============================================================
;;; 错误归一化
;;; ============================================================

(def ^:private response->error
  "D5 错误归一化——统一实现见 http.client/response->error。"
  http/response->error)

;;; ============================================================
;;; 同步调用
;;; ============================================================

(defn call-api
  "调用 OpenAI 兼容 API（同步）

   参数：
   - api-url:  API 端点 URL
   - api-key:  API 密钥
   - config:   请求配置
   - messages: 消息列表
   - tools:    工具列表
   - opts:     可选配置 {:timeout 120000, :extra-headers {}}

   返回：
   API 响应 map

   示例：
   (call-api \"https://api.openai.com/v1/chat/completions\"
             \"sk-xxx\"
             {:model \"gpt-4\" :max-tokens 4096}
             [{:role \"user\" :content \"你好\"}]
             [])"
  [api-url api-key config messages tools & [opts]]
  (let [tool-schemas (wire-tools config tools)
        params (request-body config messages tool-schemas false)
        timeout (or (:timeout opts) 120000)
        headers (merge {"Authorization" (str "Bearer " api-key)}
                       (:extra-headers config)
                       (:extra-headers opts))
        ;; 无重试：重试已上移到 ChatModel（`im.ttalk.agent.retry`）。provider
        ;; 只负责「发这一次请求 + 把失败翻成 canonical error」——两层各 retry
        ;; 一次会让实际次数变成 m×n，且下层重试对上层的 :on-retry 不可见。
        response (http/post (effective-api-url api-url config tool-schemas)
                            :headers headers
                            :body params
                            :timeout timeout
                            :http-transport (:http-transport config))]
    (if (:success? response)
      (http/success-body response (:provider-name config) config)
      (errors/throw! (response->error response (:provider-name config))))))

;;; ============================================================
;;; 流式调用
;;; ============================================================

(defn call-api-stream
  "调用 OpenAI 兼容 API（流式，同步）

   参数：
   - api-url:  API 端点 URL
   - api-key:  API 密钥
   - config:   请求配置
   - messages: 消息列表
   - tools:    工具列表
   - on-token: token 回调函数 (fn [{:keys [token index accumulated]}] ...)
   - opts:     可选配置 {:timeout 120000, :extra-headers {}}

   返回：
   与非流式调用兼容的响应格式

   示例：
   (call-api-stream url key config messages tools
     (fn [{:keys [token]}]
       (print token)
       (flush)))"
  [api-url api-key config messages tools on-token & [opts]]
  (let [tool-schemas (wire-tools config tools)
        params (request-body config messages tool-schemas true)
        ;; 真流式：长生成给足超时（java.net.http 的 timeout 是 total）
        timeout (or (:timeout opts) 300000)
        headers (merge {"Authorization" (str "Bearer " api-key)}
                       (:extra-headers config)
                       (:extra-headers opts))
        {:keys [process-fn get-id get-model]} (stream/make-stream-processor)]
    ;; java.net.http 真增量传输：on-token 随每行 SSE 实时触发；
    ;; 同步编排（promise/cancel/分派）统一在 post-stream-sync。
    (stream-client/post-stream-sync
      (effective-api-url api-url config tool-schemas)
      {:headers headers :body params :timeout timeout
       :http-transport (:http-transport config)
       :parse-fn stream/parse-sse-line
       :process-fn process-fn
       :make-initial-state stream/make-initial-state
       :build-response (fn [state] (stream/build-response state
                                                          :id (get-id)
                                                          :model (get-model)))
       :on-token on-token
       :retry (:retry config)            ;; opt-in 建链重试（未出 token 才重试）
       :provider (:provider-name config)
       :first-byte-ms (:first-byte-ms config)
       :idle-ms (:idle-ms config)
       :check-model (when (:check-model? config)
                      {:requested (:model config) :model-fn (fn [_] (get-model))})})))

;;; ============================================================
;;; 异步调用（deferred）
;;; ============================================================
;;;
;;; 与同步版**共用后处理**：`http/post-deferred` 的响应 map 形状与 `http/post`
;;; 逐字相同，故 `:success?` 判定与 `response->error` 只有一份。这条对齐是
;;; 刻意的——旧的 callback 式 `call-api-async` 把裸 HTTP map 交给回调、绕过
;;; wire 转换与归一化，于是永远接不进 filter 链（docs/async-chat-model-design.md §0）。

(defn call-api-deferred
  "调用 OpenAI 兼容 API（异步，返回 deferred<响应体>）。

   参数与语义同 `call-api`；失败落 error channel（canonical error）。
   **无重试**：重试在 ChatModel 层（`im.ttalk.agent.retry/run-async`）。"
  [api-url api-key config messages tools & [opts]]
  (let [tool-schemas (wire-tools config tools)
        params (request-body config messages tool-schemas false)
        timeout (or (:timeout opts) 120000)
        headers (merge {"Authorization" (str "Bearer " api-key)}
                       (:extra-headers config)
                       (:extra-headers opts))]
    (flt/fmap (http/post-deferred (effective-api-url api-url config tool-schemas)
                                  :headers headers
                                  :body params
                                  :timeout timeout
                                  :http-transport (:http-transport config))
              (fn [response]
                (if (:success? response)
                  (http/success-body response (:provider-name config) config)
                  (errors/throw! (response->error response (:provider-name config))))))))

(defn call-api-stream-deferred
  "流式调用（异步，返回 deferred<最终响应>）。

   参数与语义同 `call-api-stream`（含 `:retry` 的建链重试与取消），
   只是不阻塞调用线程。⚠️ on-token 在传输层 executor 上派发，不是调用线程。"
  [api-url api-key config messages tools on-token & [opts]]
  (let [tool-schemas (wire-tools config tools)
        params (request-body config messages tool-schemas true)
        timeout (or (:timeout opts) 300000)
        headers (merge {"Authorization" (str "Bearer " api-key)}
                       (:extra-headers config)
                       (:extra-headers opts))
        {:keys [process-fn get-id get-model]} (stream/make-stream-processor)]
    (stream-client/post-stream-deferred
      (effective-api-url api-url config tool-schemas)
      {:headers headers :body params :timeout timeout
       :http-transport (:http-transport config)
       :parse-fn stream/parse-sse-line
       :process-fn process-fn
       :make-initial-state stream/make-initial-state
       :build-response (fn [state] (stream/build-response state
                                                          :id (get-id)
                                                          :model (get-model)))
       :on-token on-token
       :retry (:retry config)
       :provider (:provider-name config)
       :first-byte-ms (:first-byte-ms config)
       :idle-ms (:idle-ms config)
       :check-model (when (:check-model? config)
                      {:requested (:model config) :model-fn (fn [_] (get-model))})})))
