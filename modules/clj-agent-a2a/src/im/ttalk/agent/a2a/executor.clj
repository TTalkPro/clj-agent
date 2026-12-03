(ns im.ttalk.agent.a2a.executor
  "执行器 adapter（designs/a2a-module.md §5）：决定「收到一条消息之后做什么」。

   协议 `Executor` 只有一个方法 `execute`；三种 adapter：
   - **普通 fn**：`(fn [ctx] result)` 直接就是执行器（本 ns 给 IFn 扩展了协议）；
   - **clj-agent 工具循环**：`im.ttalk.agent.a2a.executor.agent/executor`（react/invoke，contextId = 会话 ID）；
   - **自定义**：任何实现了 `Executor` 的值（record / reify），比如转发给外部工作流引擎。

   在任务的虚拟线程上跑。ctx：
   `{:task 任务 :task-id :context-id :message :history :extensions :tenant :owner :metadata :accepted-output-modes}`；
   `:task` 可直接用于 im.ttalk.agent.a2a.task 的 `working!` `add-artifact!` `append-artifact!` 等发流式事件。

   result：
   | 返回 | 效果 |
   |---|---|
   | `[:ok content]` | content（文本 / Part / Part 向量 / Artifact）作产物，置 :completed |
   | `[:message content]` | 只回一条 Message（文本 / Part / Part 向量 / Message）；临时阶段不建任务，否则以它完成 |
   | `[:input-required q]` `[:auth-required x]` | 中断态，q / x 进状态消息 |
   | `[:rejected r]` `[:error r]` | :rejected / :failed |
   | 其他（nil、:ok …） | 执行器自管状态，这里不动 |

   只回 Message：阻塞 / 流式发送的新任务以临时任务起跑，执行器调 `working!` 这类不带消息的进度不会让任务对外可见；
   只要没发带消息的状态、产物、中断态或终态，返回 `[:message …]` 时客户端拿到的就是一条 Message，服务端不留记录。"
  (:require [im.ttalk.agent.a2a.task :as task]))

(set! *warn-on-reflection* true)

(defprotocol Executor
  (execute [executor ctx] "处理一条消息 ⇒ result（见 ns 文档）。"))

(extend-protocol Executor
  clojure.lang.Fn
  (execute [f ctx] (f ctx)))

(defn apply-result!
  "把执行器的返回值落到任务上。"
  [t result]
  (when (vector? result)
    (let [[tag x] result]
      (case tag
        :ok (task/complete! t x)
        :message (task/reply-message! t x)
        :input-required (task/request-input! t x)
        :auth-required (task/request-auth! t x)
        :rejected (task/reject! t x)
        :error (task/fail! t x)
        nil))))

(defn start!
  "在任务名下起执行器 ⇒ :ok / :executor-running / :terminal。"
  [t executor ctx]
  (task/run! t (fn []
                 (task/working! t)
                 (apply-result! t (execute executor (assoc ctx :task t))))))
