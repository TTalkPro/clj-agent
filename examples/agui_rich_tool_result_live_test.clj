(ns agui-rich-tool-result-live-test
  "RT-06 真机：工具结果带图（designs/agui-rich-tool-results.md）。

   测试 PNG：96×64，左半红 / 右半蓝 / 底部绿条。

   覆盖三条路径：
   1. OpenAI Chat 兼容（wire 合成 user 消息）
   2. Anthropic 兼容（tool_result.content 原生带图块）
   3. AG-UI 前端工具闭环（runtime resume payload 带 content —— RT-02 主路径）

   运行（需 GLM_API_KEY，兼容旧名 ZHIPU_API_KEY）：
     clojure -M -e \"(load-file \\\"examples/agui_rich_tool_result_live_test.clj\\\")\""
  (:require [clojure.string :as str]
            [im.ttalk.agent.agui.runtime :as rt]
            [im.ttalk.agent.agui.tools :as agui-tools]
            [im.ttalk.agent.memory :as memory]
            [im.ttalk.agent.model :as model]
            [im.ttalk.agent.model.content :as content]
            [im.ttalk.agent.model.message :as msg]
            [im.ttalk.agent.model.response :as resp]
            [im.ttalk.agent.pause :as pause]
            [im.ttalk.agent.provider.zhipu :as zhipu])
  (:import [java.awt.image BufferedImage]
           [javax.imageio ImageIO]
           [java.io ByteArrayOutputStream]))

(def ^:private MODEL "glm-5.3-flash")

(def api-key (or (System/getenv "GLM_API_KEY")
                 (System/getenv "ZHIPU_API_KEY")))

(when-not api-key
  (println "需要 GLM_API_KEY（或旧名 ZHIPU_API_KEY）")
  (System/exit 1))

(def failures (atom 0))

(defn- text-of
  "zhipu 的 call-llm 直连返回原始响应 map；经 chat-model 归一化时是 record。
   两者都认：OpenAI 形态走 :choices，Anthropic 形态走 :content 块。"
  [r]
  (cond
    (satisfies? resp/ILLMResponse r) (resp/response-text r)
    (map? r)
    (or (some->> (get-in r [:choices])
                 (map (fn [c] (or (:content (:message c)) (:content c))))
                 (remove str/blank?)
                 seq
                 (str/join "\n"))
        (some->> (:content r)
                 (keep (fn [b] (when (and (map? b) (= "text" (:type b))) (:text b))))
                 seq
                 (str/join "\n"))
        "")
    :else (str r)))

(defn check [desc ok? & [detail]]
  (if ok?
    (println "  ✓" desc)
    (do (swap! failures inc)
        (println "  ✗ FAIL:" desc (when detail (pr-str detail))))))

;;; ============================================================
;;; 测试 PNG：左红 / 右蓝 / 底部绿条
;;; ============================================================

(defn test-png-bytes
  []
  (let [img (BufferedImage. 96 64 BufferedImage/TYPE_INT_RGB)]
    (doseq [x (range 96) y (range 64)]
      (.setRGB img x y
               (cond
                 (< y 48) (if (< x 48) 0xE53935 0x1E88E5)  ; 左红 / 右蓝
                 :else 0x43A047)))                        ; 底部绿条
    (let [os (ByteArrayOutputStream.)]
      (ImageIO/write img "png" os)
      (.toByteArray os))))

(def img-part
  "中立文件部件（inline base64 PNG）"
  (delay (content/image-part (test-png-bytes) {:media-type "image/png"})))

(def agui-image-content
  "AG-UI InputContent 形态（resume payload 的 content 字段）"
  (delay [{:type "image"
           :source {:type "data" :value (:data @img-part) :mimeType "image/png"}}]))

(def tool-result-text
  "前端工具回传的 result 文本：带一个「按图改 DSL」的任务"
  (str "### inspect_drawing\n"
       "- 渲染尺寸 96×64\n"
       "- 当前 DSL: {\"panelA\":{\"color\":\"?\"},\"panelB\":{\"color\":\"?\"},\"statusBar\":{\"color\":\"?\"}}"))

(def ask
  "给模型的任务：先调工具看图，再描述 + 按图改 DSL"
  "请先调用 inspect_drawing 工具查看渲染结果，然后：1) 用一句话说出图里左半、右半、底部分别是什么颜色；2) 把工具结果里 DSL 的三个 \"?\" 按实际颜色改成对应颜色（如 red / blue / green），输出改好的完整 JSON，不要输出别的内容。")

;;; ============================================================
;;; 场景 0：模型连通性
;;; ============================================================

(defn- model-available? []
  (try
    (let [r (model/call-llm (zhipu/create-provider {:api-key api-key})
                            {:model MODEL :max-tokens 4096}
                            [(msg/user "只回答：ok")]
                            [])]
      (println "模型连通:" (pr-str (text-of r)))
      true)
    (catch Exception e
      (println "  ✗ 模型不可用:" (.getMessage e) (ex-data e))
      false)))

;;; ============================================================
;;; 场景 1：OpenAI Chat 兼容 —— tool 文本 + 合成 user 消息
;;; ============================================================

(defn- neutral-conversation []
  [(msg/user ask)
   (msg/assistant-tool-calls [(msg/tool-call "c1" "inspect_drawing" {})])
   (msg/tool-result "c1" "inspect_drawing" [(content/text-part tool-result-text) @img-part])])

(defn test-openai-chat-wire []
  (println "\n=== 场景 1: OpenAI Chat 兼容（tool 文本 + 紧跟合成 user 消息带 image_url） ===")
  (let [p (zhipu/create-provider {:api-key api-key})
        r (try (model/call-llm p {:model MODEL :max-tokens 4096}
                               (neutral-conversation) [])
               (catch Exception e
                 (println "  调用失败:" (.getMessage e))
                 nil))
        text (some-> r text-of)]
    (println "  回复:" (pr-str text))
    (check "调用成功" (some? r))
    (check "finish_reason stop" (or (nil? (get-in r [:choices 0 :finish_reason]))
                                   (= "stop" (get-in r [:choices 0 :finish_reason]))))
    (check "答出颜色（红/蓝/绿）"
           (and text (re-find #"红|red" text) (re-find #"蓝|blue" text) (re-find #"绿|green" text)))
    (check "DSL 里的 ? 被按图改掉"
           (and text (re-find #"red" text) (re-find #"blue" text) (re-find #"green" text)))))

;;; ============================================================
;;; 场景 2：Anthropic 兼容 —— tool_result.content 原生带 image 块
;;; ============================================================

(defn test-anthropic-wire []
  (println "\n=== 场景 2: Anthropic 兼容（tool_result.content = [text, image]） ===")
  (let [p (zhipu/create-anthropic-provider {:api-key api-key})
        r (try (model/call-llm p {:model MODEL :max-tokens 4096}
                               (neutral-conversation) [])
               (catch Exception e
                 (println "  调用失败:" (.getMessage e))
                 nil))
        text (some-> r text-of)]
    (println "  回复:" (pr-str text))
    (check "调用成功" (some? r))
    (check "finish_reason stop" (or (nil? (get-in r [:choices 0 :finish_reason]))
                                   (= "stop" (get-in r [:choices 0 :finish_reason]))))
    (check "答出颜色（红/蓝/绿）"
           (and text (re-find #"红|red" text) (re-find #"蓝|blue" text) (re-find #"绿|green" text)))))

;;; ============================================================
;;; 场景 3：AG-UI 前端工具闭环 —— resume payload 带 content
;;; ============================================================

(defn- wait-terminal
  ([events timeout-ms] (wait-terminal events timeout-ms #{:run/finished :run/error :run/cancelled :run/paused} 0))
  ([events timeout-ms types from-idx]
   (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
     (loop []
       (let [ts (filter #(contains? types (:type %)) (drop from-idx @events))]
         (if (seq ts)
           (last ts)
           (if (> (System/currentTimeMillis) deadline)
             nil
             (do (Thread/sleep 100) (recur)))))))))

(defn test-agui-frontend-loop []
  (println "\n=== 场景 3: AG-UI 前端工具闭环（resume payload.content 带图） ===")
  (let [zhipu-p (zhipu/create-provider {:api-key api-key})
        seen (atom [])
        p (reify model/ILLMProvider
            (provider-name [_] (model/provider-name zhipu-p))
            (call-llm [_ cfg ms ts] (swap! seen conj ms) (model/call-llm zhipu-p cfg ms ts))
            (call-llm-stream [_ cfg ms ts cb] (swap! seen conj ms) (model/call-llm-stream zhipu-p cfg ms ts cb))
            (extract-tool-calls [_ r] (model/extract-tool-calls zhipu-p r))
            (extract-text [_ r] (model/extract-text zhipu-p r))
            (build-tool-result [_ id c] (model/build-tool-result zhipu-p id c))
            (supports-function-calling? [_] (model/supports-function-calling? zhipu-p))
            (supports-stream? [_] (model/supports-stream? zhipu-p))
            (tool->schema [_ t] (model/tool->schema zhipu-p t)))
        ;; ⛔ 不传 :model 会用 provider 缺省模型（glm-4.7 纯文本）——
        ;; 带图请求会被拒（:validation-error，正是 §四预期的行为）
        af (agui-tools/agent-fn {:provider p
                                 :model MODEL
                                 :memory (memory/in-memory-store)
                                 :pause-store (pause/in-memory-pause-store)})
        r (rt/runtime {:agent-fn af})
        fe-tool (agui-tools/frontend-tool {:name "inspect_drawing"
                                           :description "渲染画板并把渲染结果回传（客户端执行）"
                                           :parameters {:type "object" :properties {}}})
        events (atom [])
        _ (rt/subscribe r "c-live" {:on-event #(swap! events conj %)})
        _ (rt/start-run! r "c-live" ask {:tools [fe-tool]})
        paused (wait-terminal events 120000)]
    (check "第一段暂停在 inspect_drawing（前端工具）"
           (and paused (= :run/paused (:type paused))))
    (when (= :run/paused (:type paused))
      (let [tool-result-ev (some #(when (= :tool/result (:type %)) %) @events)]
        (println "  tool/result 事件 content 形态:"
                 (pr-str (cond-> (:content tool-result-ev) (sequential? (:content tool-result-ev)) type))))
      (let [resume-idx (count @events)
              ;; 运行层的 :reply 载荷是 {:message …}——客户端协议的 `result`
              ;; → `:message` 由 server 层翻译（resume_test.clj 的真 HTTP 测试覆盖）
              _ (rt/resume-run! r "c-live" "reply"
                                {:message tool-result-text
                                 :content @agui-image-content})
            fin (wait-terminal events 180000 #{:run/finished :run/error :run/cancelled} resume-idx)
            tool-result-ev (some #(when (= :tool/result (:type %)) %) (drop resume-idx @events))
            text (:text fin)]
        (println "  终态:" (pr-str (select-keys fin [:type :run-id :error])))
        (println "  回复:" (pr-str text))
        (check "续跑正常收尾 :run/finished" (= :run/finished (:type fin)))
        (check "模型看到了图并答出颜色（红/蓝/绿）"
               (and text (re-find #"红|red" text) (re-find #"蓝|blue" text) (re-find #"绿|green" text)))
        (check "DSL 的 ? 被按图改掉"
               (and text (re-find #"red" text) (re-find #"blue" text) (re-find #"green" text)))
        (check "历史里 tool 消息（:tool/result 事件出现且带 content）"
               (some? tool-result-ev))
        (when tool-result-ev
          (println "  tool/result 事件 content 形态:" (pr-str (type (:content tool-result-ev))))))
      (rt/shutdown! r))))

;;; ============================================================
;;; 主流程
;;; ============================================================

(println "RT-06 真机测试（" MODEL "，测试 PNG 96×64 左红/右蓝/底部绿条）")

(if-not (model-available?)
  (System/exit 1)
  (do (test-openai-chat-wire)
      (test-anthropic-wire)
      (test-agui-frontend-loop)
      (println)
      (if (zero? @failures)
        (println "✓ RT-06 真机全部通过")
        (do (println "✗ 失败项:" @failures) (System/exit 1)))))
