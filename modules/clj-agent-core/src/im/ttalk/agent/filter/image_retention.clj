(ns im.ttalk.agent.filter.image-retention
  "历史 tool 图片的**发送视图**保留过滤。

   看图闭环里每轮前端工具都可能回一张渲染图；不加处理时第 N 轮请求会把前
   N-1 张旧图全部重发。本 filter 只改发给模型的消息，不改历史存储——与
   normalize / compaction 的「只改请求视图」口径一致。

   `{:keep-last 1 :tools #{\"inspect_drawing\"}}` 表示：匹配工具的结果里出现
   的图片，只保留最后 1 张；更早的按出现序替换成一句占位文本。`:tools`
   缺省匹配所有 tool 消息。**缺省不挂**——保留几张是宿主策略，底层只提供
   这一个可组合的 filter。"
  (:require [im.ttalk.agent.filter :as flt]
            [im.ttalk.agent.model.content :as content]
            [im.ttalk.agent.model.message :as msg]))

(set! *warn-on-reflection* true)

(defn- match-tool? [tools m]
  (or (nil? tools) (contains? (set tools) (:name m))))

(defn- image-part? [p]
  (and (content/file-part? p) (content/image? p)))

(defn retain-images
  "对一份中立消息序列做图片保留；纯函数，返回新 vector。"
  [msgs {:keys [keep-last tools]
         :or {keep-last 1 tools nil}}]
  (let [total (count (for [m msgs
                           :when (and (msg/tool? m) (match-tool? tools m))
                           p (:content m)
                           :when (image-part? p)]
                       p))
        cutoff (- total keep-last)]
    (if (<= cutoff 0)
      (vec msgs)
      (let [i (atom -1)]
        (mapv (fn [m]
                (if (and (msg/tool? m) (match-tool? tools m) (sequential? (:content m)))
                  (update m :content
                          (fn [parts]
                            (mapv (fn [p]
                                    (if (image-part? p)
                                      (let [k (swap! i inc)]
                                        (if (< k cutoff)
                                          (content/text-part (str "[image from round " (inc k) " omitted]"))
                                          p))
                                      p))
                                  parts)))
                  m))
              msgs)))))

(defn image-retention-filter
  "构造 `:chat` filter。opts 见 `retain-images`；**缺省不会挂到任何装配方**。"
  ([opts] (flt/create-filter :image-retention
           :chat (fn [req chain]
                   (chain (flt/update-messages req retain-images opts)))))
  ([] (image-retention-filter nil)))
