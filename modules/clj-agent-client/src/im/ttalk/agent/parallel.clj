(ns im.ttalk.agent.parallel
  "并行分支 + 选取策略（SA-07；对标 Spring AI Agent 0.8 的 parallel node，
   设计 designs/spring-ai-borrow.md §9）。

   `run-parallel` 把一组 thunk 各放一根虚拟线程上跑，**策略**决定什么时候收：

   | 策略 | 收的时机 | 采用哪些 |
   |---|---|---|
   | `(all)`                       | 全部结束 | 全部成功的 |
   | `(first-n n)`                 | 成功数到 n（或全部结束） | 最先成功的 n 个 |
   | `(first-matching pred)`       | 有成功值满足 pred（或全部结束） | 第一个满足的 |
   | `(at-least n timeout-ms)`     | 全部结束；到点时成功 ≥ n 就收，否则判失败 | 到点前成功的 |
   | `(succeeded-within timeout-ms)` | 全部结束，或到点 | 到点前成功的 |
   | `(with-timeout p ms)`         | 给任意策略加死线：到点按 p 的到点规则，没有规则就判失败 | 同 p |

   策略在**开始时、每个分支完成时、到点时**各问一次。收的时候还没结束的分支被**取消**
   （中断线程 + 调 `:on-cancel`）。结果按**声明顺序**：采用的给值，没采用的给 nil。

   ```clojure
   (run-parallel [#(search-a q) #(search-b q) #(search-c q)] (first-n 1))
   ;; => {:values [nil \"b 的结果\" nil] :selected #{1} :status [:cancelled :selected :cancelled]
   ;;     :errors {} :satisfied? true :timed-out? false}
   ```

   与 `subagent.delegate/fanout-tool` 的 `:select` 配合：N 个子 agent 里谁先给出能用的答案就用谁，
   其余当场 kill。"
  (:import [java.util.concurrent ExecutorService Executors Future LinkedBlockingQueue TimeUnit]))

(set! *warn-on-reflection* true)

;;; ============================================================
;;; 策略
;;; ============================================================

;; 策略 = map：
;;   :decide     (fn [st] -> :wait | :finish)   开始时与每个分支完成时问
;;   :timeout-ms 到点时间（可选）
;;   :on-timeout (fn [st] -> :finish | :fail)    到点时问（缺省 :fail）
;;   :select     (fn [st] -> 采用的下标集合)     缺省：全部成功的
;; st = {:total n :done [{:index i :ok? b :value v :error t} …按完成顺序]}

(defn- successes [st] (filter :ok? (:done st)))
(defn- all-done? [st] (= (count (:done st)) (:total st)))

(defn all
  "全部结束才收；采用全部成功的。"
  []
  {:name :all :decide #(if (all-done? %) :finish :wait)})

(defn first-n
  "最先成功的 n 个。"
  [n]
  {:name [:first-n n]
   :decide #(if (or (>= (count (successes %)) n) (all-done? %)) :finish :wait)
   :select #(into #{} (comp (take n) (map :index)) (successes %))
   :satisfied? #(>= (count (successes %)) n)})

(defn first-matching
  "第一个成功且值满足 pred 的。"
  [pred]
  (let [hit (fn [st] (first (filter #(pred (:value %)) (successes st))))]
    {:name :first-matching
     :decide #(if (or (hit %) (all-done? %)) :finish :wait)
     :select #(if-let [h (hit %)] #{(:index h)} #{})
     :satisfied? #(some? (hit %))}))

(defn at-least
  "等全部结束；到点时成功数 ≥ n 就收下已成功的，否则判失败（`:satisfied? false`）。"
  [n timeout-ms]
  {:name [:at-least n]
   :decide #(if (all-done? %) :finish :wait)
   :timeout-ms timeout-ms
   :on-timeout #(if (>= (count (successes %)) n) :finish :fail)
   :satisfied? #(>= (count (successes %)) n)})

(defn succeeded-within
  "等全部结束或到点，收下到点前成功的。"
  [timeout-ms]
  {:name :succeeded-within
   :decide #(if (all-done? %) :finish :wait)
   :timeout-ms timeout-ms
   :on-timeout (constantly :finish)})

(defn with-timeout
  "给策略加死线（取更早的那个）。到点按原策略的 `:on-timeout`，没有就判失败。"
  [policy timeout-ms]
  (assoc policy :timeout-ms (if-let [t (:timeout-ms policy)] (min t timeout-ms) timeout-ms)))

;;; ============================================================
;;; 执行
;;; ============================================================

(defonce ^:private default-executor
  (delay (Executors/newVirtualThreadPerTaskExecutor)))

(defn run-parallel
  "并行跑 thunks，按策略收。返回：

   ```clojure
   {:values     [v|nil …]                 ; 声明顺序；没采用的为 nil
    :selected   #{下标}
    :status     [:selected|:succeeded|:failed|:cancelled …]
    :errors     {下标 Throwable}
    :timed-out? bool                       ; 是不是到点收的
    :satisfied? bool}                      ; 策略的要求达到没有（first-n 不够 n 个 / at-least 到点不够 → false）
   ```

   opts：`:executor`（缺省共享的虚拟线程 executor）、`:on-cancel`（`(fn [下标])`，取消某分支时调，
   如 kill 子 agent；异常吞掉）。分支抛的异常算失败，不往外抛。"
  [thunks policy & {:keys [executor on-cancel]}]
  (let [thunks (vec thunks)
        total (count thunks)
        ^ExecutorService ex (or executor @default-executor)
        q (LinkedBlockingQueue.)
        futs (mapv (fn [i t]
                     (.submit ex ^Callable
                              (fn []
                                (.put q (try {:index i :ok? true :value (t)}
                                             (catch Throwable e {:index i :ok? false :error e}))))))
                   (range) thunks)
        deadline (when-let [t (:timeout-ms policy)] (+ (System/nanoTime) (* 1000000 (long t))))
        decide (:decide policy)
        [st outcome] (loop [st {:total total :done []}]
                       (if (= :finish (decide st))
                         [st :finish]
                         (let [left (when deadline (- deadline (System/nanoTime)))
                               r (if left
                                   (when (pos? left) (.poll q left TimeUnit/NANOSECONDS))
                                   (.take q))]
                           (if r
                             (recur (update st :done conj r))
                             [st (if (= :finish ((or (:on-timeout policy) (constantly :fail)) st))
                                   :timeout-finish
                                   :timeout-fail)]))))
        done-idx (set (map :index (:done st)))
        selected (if (= :timeout-fail outcome)
                   #{}
                   ((or (:select policy) #(into #{} (map :index) (successes %))) st))]
    ;; 收：没结束的分支取消
    (doseq [i (range total) :when (not (done-idx i))]
      (.cancel ^Future (futs i) true)
      (when on-cancel (try (on-cancel i) (catch Throwable _ nil))))
    (let [by-idx (into {} (map (juxt :index identity)) (:done st))]
      {:values (mapv (fn [i] (when (selected i) (:value (by-idx i)))) (range total))
       :selected selected
       :status (mapv (fn [i] (let [r (by-idx i)]
                               (cond (selected i) :selected
                                     (nil? r) :cancelled
                                     (:ok? r) :succeeded
                                     :else :failed)))
                     (range total))
       :errors (into {} (keep (fn [r] (when-not (:ok? r) [(:index r) (:error r)]))) (:done st))
       :timed-out? (not= :finish outcome)
       :satisfied? (and (not= :timeout-fail outcome)
                        (boolean ((or (:satisfied? policy) (constantly true)) st)))})))
