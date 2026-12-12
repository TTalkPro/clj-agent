(ns im.ttalk.agent.agui.runtime-test
  "runtime 的行为契约（docs/agent-runtime-design.md §9.6 测试清单）。"
  (:require [clojure.test :refer [deftest is testing]]
            [im.ttalk.agent.async :as async]
            [im.ttalk.agent.agui.runtime :as rt]
            [im.ttalk.agent.agui.support :as sup]
            [im.ttalk.agent.memory :as memory]
            [im.ttalk.agent.chat-model :as cm]
            [im.ttalk.agent.simple-agent :as agent]
            [im.ttalk.agent.tool :refer [deftool]])
  (:import [java.util.concurrent CompletableFuture]))

(def side-effects
  "工具真的跑过没有——`stop!` 之后它仍然会跑完（JVM 上取消不是抢占）。"
  (atom []))

(def tool-gate
  "工具里的闸门：测试 deliver 之前它不返回。取消的时序因此是确定的，不靠 sleep 猜。"
  (atom nil))

(def ^:private gate-timeout-ms
  "闸门不设「业务上的」超时。`stop-semantics-test` 在 stop 前已经等到
   `:tool/started`，随后测试自己持有闸门并一定 deliver；若给 promise 一段
   普通的超时，聚合跑 / CI 卡顿时工具可能在 stop 前自己放行，run 正常收尾，
   `stop!` 于是 false——G-09 那个间歇红的根因。用极大值只兜住 deref 契约，
   不再参与任何时序。

   曾经是 5000ms，聚合跑（近 500 个测试同一个 JVM）时间歇性红：整套跑起来
   之后，从「run 起跑」到测试线程执行到 `stop!` 那一行，偶尔会被拖过 5 秒；
   闸门于是自己超时放行，工具跑完、循环续跑、run 正常结束——`stop!` 拿到的
   是个已经没了的 run，返回 false，终态成了 `:run/finished`。

   这正是 §9.8 第 5 条那个教训换个位置又长了一次：**阈值在负载高的机器上必然
   翻车**。这里的阈值躲不掉（不设超时就是「测试挂了要等到天荒地老」），
   但可以把它放到远离真实时序的地方。"
  Long/MAX_VALUE)

;; 诊断（2026-11-08）：stop-semantics-test 曾间歇性红一次（stop! 返回 false、
;; 终态不是 :cancelled，工具却跑完了），压测 ~45 次未复现。每次调用记下闸门当时的
;; 状态、在闸门上实际等了多久、是放行还是超时，失败时随断言一起打印。
(def gate-trace (atom []))

(deftool slow-mark
  "卡在闸门上，放行后打个记号（用来验证「取消不杀正在跑的工具」）"
  [[label :string "记号"]]
  (let [g @tool-gate
        t0 (System/nanoTime)
        res (when g (deref g gate-timeout-ms ::gate-timeout))]
    (swap! gate-trace conj {:label label
                            :thread (str (Thread/currentThread))
                            :gate (cond (nil? g) :nil (= res ::gate-timeout) :timed-out :else :released)
                            :waited-ms (quot (- (System/nanoTime) t0) 1000000)
                            :at-ms (System/currentTimeMillis)}))
  (swap! side-effects conj label)
  (str "已标记 " label))

(defn- diag
  "失败时打印的现场：时间线（相对 t0 的毫秒）、闸门记录、run 状态、事件类型序列、终态。"
  [t0 marks r c]
  (pr-str {:marks-ms (into {} (map (fn [[k v]] [k (- v t0)])) @marks)
           :gate-trace (mapv #(update % :at-ms - t0) @gate-trace)
           :run-status (rt/run-status r "c1")
           :types ((:types c))
           :terminal (select-keys (sup/terminal-event ((:events c))) [:type :reason :error :run-id])}))

(defn- tool-call-response [id name args]
  {:text nil :tool-calls [{:id id :name name :args args}]})

(defn- run-to-terminal!
  [r conv-id message]
  (let [c (sup/collector)
        unsub (rt/subscribe r conv-id {:on-event (:on-event c)})
        started (rt/start-run! r conv-id message)]
    (sup/wait-for #(sup/terminal-event ((:events c))))
    (unsub)
    {:events ((:events c)) :started started}))

(deftest detached-run-test
  (testing "订阅者中途退订，run 照常跑完，历史照常进 ChatMemory"
    (let [store (memory/in-memory-store)
          r (sup/runtime {:provider (sup/provider [{:text "一二三四五六"}] {:chunk-size 1 :delay-ms 5})
                          :memory store})
          c (sup/collector)
          unsub (rt/subscribe r "c1" {:on-event (:on-event c)})]
      (rt/start-run! r "c1" "hi")
      (sup/wait-for #(some #{:message/delta} ((:types c))))
      (unsub)                                    ;; 断线：连接没了
      (is (sup/wait-for #(= :idle (:state (rt/run-status r "c1"))))
          "run 与请求解耦——订阅者走了它照跑")
      (is (= "一二三四五六"
             (->> (memory/mem-get store "c1") (filter #(= :assistant (:role %))) last :content)))
      (rt/shutdown! r))))

(deftest parent-run-id-test
  (testing ":parent-run-id 落到 :run/started 上——AG-UI 的 RUN_STARTED.parentRunId
            就这一次机会（RUN_FINISHED / RUN_ERROR 没有这一位）"
    (let [r (sup/runtime {:provider (sup/provider [{:text "好"}])})
          c (sup/collector)
          _ (rt/subscribe r "c1" {:on-event (:on-event c)})]
      (rt/start-run! r "c1" "hi" {:parent-run-id "parent-1"})
      (sup/wait-for #(sup/terminal-event ((:events c))))
      (let [started (->> ((:events c)) (filter #(= :run/started (:type %))) first)]
        (is (= "parent-1" (:parent-run-id started))))
      (rt/shutdown! r)))

  (testing "不传就没有这个键——不是 nil 占位"
    (let [r (sup/runtime {:provider (sup/provider [{:text "好"}])})
          c (sup/collector)
          _ (rt/subscribe r "c1" {:on-event (:on-event c)})]
      (rt/start-run! r "c1" "hi")
      (sup/wait-for #(sup/terminal-event ((:events c))))
      (let [started (->> ((:events c)) (filter #(= :run/started (:type %))) first)]
        (is (not (contains? started :parent-run-id))))
      (rt/shutdown! r))))

(deftest reconnect-since-test
  (testing "断线重连按 :since 补缺口——拼起来与全程在线逐字相同"
    (let [r (sup/runtime {:provider (sup/provider [{:text "一二三四五六七八"}] {:chunk-size 1 :delay-ms 5})})
          full (sup/collector)
          a (sup/collector)
          _ (rt/subscribe r "c1" {:on-event (:on-event full)})
          unsub-a (rt/subscribe r "c1" {:on-event (:on-event a)})]
      (rt/start-run! r "c1" "hi")
      (sup/wait-for (fn [] (>= (count (filter #(= :message/delta (:type %)) ((:events a)))) 2)))
      (unsub-a)
      (let [seen (mapv :seq ((:events a)))
            b (sup/collector)]
        (sup/wait-for #(sup/terminal-event ((:events full))))
        (rt/subscribe r "c1" {:since (last seen) :on-event (:on-event b)})
        (is (= (mapv :seq ((:events full)))
               (into (mapv :seq ((:events a))) (mapv :seq ((:events b)))))
            "A 收到的 ++ 重连后补的 == 全程在线收到的")
        (is (= ((:events full)) (into ((:events a)) ((:events b))))))
      (rt/shutdown! r)))

  (testing ":since 缺省 = 只收新事件（不重放）"
    (let [r (sup/runtime {:provider (sup/provider [{:text "ok"}])})]
      (run-to-terminal! r "c1" "hi")
      (let [late (sup/collector)]
        (rt/subscribe r "c1" {:on-event (:on-event late)})
        (is (empty? ((:events late)))))
      (rt/shutdown! r))))

(deftest resync-when-behind-test
  (testing ":since 早于缓冲起点 → 先发 :run/resync（ChatMemory 快照）再接 live"
    (let [r (sup/runtime {:provider (sup/provider [{:text "第一轮"} {:text "第二轮"}])}
                         {:buffer-size 3})]
      (run-to-terminal! r "c1" "hi")
      (run-to-terminal! r "c1" "再来")
      (let [c (sup/collector)]
        (rt/subscribe r "c1" {:since 0 :on-event (:on-event c)})
        (let [evs ((:events c))]
          (is (= :run/resync (:type (first evs))))
          (is (seq (:messages (first evs))) "快照来自 ChatMemory，不是第二个真相店")
          (is (= ["hi" "第一轮" "再来" "第二轮"]
                 (mapv :content (:messages (first evs)))))))
      (rt/shutdown! r))))

(deftest concurrent-start-test
  (testing "并发 start-run! 同一会话：恰好一个 :started，其余 :busy"
    (let [hold (promise)
          r (sup/runtime {:provider (sup/provider (repeat 200 {:text "在跑"}) {:hold hold})})
          results (->> (range 50)
                       (mapv (fn [_] (future (rt/start-run! r "c1" "hi"))))
                       (mapv deref))
          _ (deliver hold true)]
      (is (= 1 (count (filter #(= :started (:status %)) results))))
      (is (= 49 (count (filter #(= :busy (:status %)) results))))
      (is (apply = (keep :run-id results)) ":busy 报的是正在跑的那个 run-id")
      (rt/shutdown! r))))

(deftest supersede-test
  (testing ":supersede：旧 run 落 :run/cancelled（**不是 :error**），新 run 正常完成"
    (let [hold (promise)
          r (sup/runtime {:provider (sup/provider [{:text "慢的一轮"} {:text "新的一轮"}]
                                                  {:chunk-size 1 :hold hold})}
                         {:on-concurrent :supersede})
          c (sup/collector)]
      (rt/subscribe r "c1" {:on-event (:on-event c)})
      (let [first-run (rt/start-run! r "c1" "第一句")]
        (sup/wait-for (fn [] (some #{:message/delta} ((:types c)))))
        ;; 旧 run 卡在闸门上 → supersede 一定发生在它跑完之前（不靠 sleep 赌）
        (let [f (future (rt/start-run! r "c1" "第二句"))
              _ (sup/wait-for (fn [] (:stopping? (rt/run-status r "c1"))) 2000)
              _ (deliver hold true)
              second-run (deref f 5000 ::timeout)]
          (is (= :started (:status second-run)))
          (is (not= (:run-id first-run) (:run-id second-run)))
          (sup/wait-for (fn [] (= :idle (:state (rt/run-status r "c1")))))
          (let [by-run (group-by :run-id ((:events c)))
                old-evs (get by-run (:run-id first-run))
                new-evs (get by-run (:run-id second-run))
                terminal? #(#{:run/cancelled :run/error :run/finished :run/paused} (:type %))]
            (is (= :run/cancelled (:type (last old-evs))))
            (is (= :run/finished (:type (last new-evs))))
            (is (= 1 (count (filter terminal? old-evs))) "旧 run 也只有一个终态"))))
      (rt/shutdown! r))))

(deftest stop-semantics-test
  (testing "stop! 后终态是 :cancelled；**正在跑的工具照样跑完**（JVM 无抢占）"
    (reset! side-effects [])
    (reset! gate-trace [])
    (let [gate (promise)                 ;; 自己持有这只闸门：放行时不再回读全局 atom
          _ (reset! tool-gate gate)
          t0 (System/currentTimeMillis)
          marks (atom {})
          mark! #(swap! marks assoc % (System/currentTimeMillis))
          r (sup/runtime {:provider (sup/provider [(tool-call-response "tc1" "slow-mark" {:label "A"})
                                                   {:text "不该跑到这里"}])
                          :tools [#'slow-mark]})
          c (sup/collector)]
      (rt/subscribe r "c1" {:on-event (fn [ev]
                                        (when (#{:tool/started :run/finished :run/cancelled :run/error} (:type ev))
                                          (mark! (:type ev)))
                                        ((:on-event c) ev))})
      (rt/start-run! r "c1" "跑工具")
      (mark! :start-run-returned)
      (let [seen? (sup/wait-for #(some #{:tool/started} ((:types c))))]
        (mark! (if seen? :wait-tool-started-ok :wait-tool-started-TIMEOUT)))
      ;; 工具卡在闸门上：stop 一定落在「工具正在跑」这个窗口里
      (mark! :before-stop)
      ;; stop 结果先记录；deliver 放 finally——就算未来的 stop! 实现意外抛错，
      ;; 测试也不能吊死在这只没有超时的闸门上。
      (let [stopped (try (rt/stop! r "c1") (finally (deliver gate true)))]
        (mark! :after-stop)
        (is (true? stopped) (str "登记成功\n诊断：" (diag t0 marks r c))))
      (is (false? (rt/stop! r "c1")) "重复 stop 是 no-op")
      ;; **这里不能断言「一定还在停的过程中」**：取消的语义是「放弃等待 +
      ;; 协作式中断」（§4.8），run 完全可能在这两行之间就收口了——工具还卡在
      ;; 闸门上，但循环已经不等它了。原来写死 `(true? :stopping?)`，聚合跑时
      ;; 间歇性红，红的是**断言**不是实现。要么还在停，要么已经停稳，都对。
      (let [st (rt/run-status r "c1")]
        (is (or (:stopping? st) (= :idle (:state st)))
            "「正在停止…」或已经停稳——取消不等工具，两者都合法"))
      (is (sup/wait-for #(sup/terminal-event ((:events c)))))
      (is (= :run/cancelled (:type (sup/terminal-event ((:events c)))))
          (str "诊断：" (diag t0 marks r c)))
      ;; 同理：run 的终态可能**早于**工具跑完，所以这条要等，不能直接读
      (is (sup/wait-for #(= ["A"] @side-effects)) "取消 = 放弃等待，不是杀线程"
          )
      (rt/shutdown! r)))

  (testing "stop! 带 run-id 只停那一个，不误伤别的"
    (let [hold (promise)
          r (sup/runtime {:provider (sup/provider (repeat 10 {:text "在跑"}) {:hold hold})})]
      (rt/start-run! r "c1" "hi")
      (is (false? (rt/stop! r "c1" "别的 run-id")))
      (is (false? (rt/stop! r "没有这个会话")))
      (deliver hold true)
      (rt/shutdown! r))))

(deftest error-run-test
  (testing "provider 抛异常：补关开着的块 + 恰好一个 :run/error"
    (let [r (sup/runtime {:provider (sup/provider [(fn [] (throw (ex-info "boom" {})))])})
          {:keys [events]} (run-to-terminal! r "c1" "hi")]
      (is (= :run/error (:type (last events))))
      (is (= 1 (count (filter #(#{:run/error :run/finished :run/cancelled :run/paused} (:type %)) events))))
      (rt/shutdown! r))))

(deftest subscriber-isolation-test
  (testing "抛异常的订阅者被摘除，其他订阅者与 run 不受影响"
    (let [r (sup/runtime {:provider (sup/provider [{:text "一二三"}] {:chunk-size 1})})
          good (sup/collector)
          bad-calls (atom 0)]
      (rt/subscribe r "c1" {:on-event (fn [_] (swap! bad-calls inc) (throw (ex-info "订阅者炸了" {})))})
      (rt/subscribe r "c1" {:on-event (:on-event good)})
      (let [{:keys [events]} (run-to-terminal! r "c1" "hi")]
        (is (= 1 @bad-calls) "炸一次就被摘")
        (is (= :run/finished (:type (last ((:events good))))))
        (is (seq events)))
      (rt/shutdown! r)))

  (testing "慢订阅者不改变别人的事件顺序"
    (let [r (sup/runtime {:provider (sup/provider [{:text "一二三四"}] {:chunk-size 1})})
          fast (sup/collector)]
      (rt/subscribe r "c1" {:on-event (fn [_] (Thread/sleep 3))})
      (rt/subscribe r "c1" {:on-event (:on-event fast)})
      (let [_ (run-to-terminal! r "c1" "hi")
            seqs (mapv :seq ((:events fast)))]
        (is (= (sort seqs) seqs)))
      (rt/shutdown! r))))

(deftest shutdown-test
  (testing "shutdown!：in-flight run 被停、订阅者收到 on-close、表清空"
    (let [r (sup/runtime {:provider (sup/provider (repeat 5 {:text "很慢"}) {:chunk-size 1 :delay-ms 30})})
          closed (atom [])
          c (sup/collector)]
      (rt/subscribe r "c1" {:on-event (:on-event c) :on-close #(swap! closed conj %)})
      (rt/start-run! r "c1" "hi")
      (sup/wait-for #(seq ((:events c))))
      (rt/shutdown! r)
      (is (= [:shutdown] @closed))
      (is (empty? (rt/conversations r)))
      (is (sup/terminal-event ((:events c))) "被停的 run 也有终态")
      (is (thrown? clojure.lang.ExceptionInfo (rt/start-run! r "c1" "关了还想起跑"))))))

(deftest same-semantics-as-chat-test
  (testing "事件流的最终文本 ≡ agent/chat 的返回值（不长出第二套语义）"
    (let [responses [{:text "同一个答案"}]
          r (sup/runtime {:provider (sup/provider responses)})
          {:keys [events]} (run-to-terminal! r "c1" "hi")
          direct (agent/chat (agent/create-agent {:provider (sup/provider responses)
                                                  :conversation-id "c2"})
                             "hi")]
      (is (= (:text direct) (:text (sup/terminal-event events))))
      (is (= (:text direct) (sup/text-of events)))
      (rt/shutdown! r))))

(deftest tool-events-test
  (testing "工具事件按 start → args → end → result，且 id 全程串得起来"
    (reset! side-effects [])
    (reset! tool-gate nil)
    (let [r (sup/runtime {:provider (sup/provider [(tool-call-response "tc-9" "slow-mark" {:label "B"})
                                                   {:text "跑完了"}])
                          :tools [#'slow-mark]})
          {:keys [events]} (run-to-terminal! r "c1" "跑工具")
          tool-evs (filterv #(#{:tool/started :tool/args :tool/ended :tool/result} (:type %)) events)]
      (is (= [:tool/started :tool/args :tool/ended :tool/result] (mapv :type tool-evs)))
      (is (every? #(= "tc-9" (:tool-call-id %)) tool-evs))
      (is (= {:label "B"} (:args (second tool-evs))))
      (is (= "已标记 B" (:content (last tool-evs))))
      (is (= :run/finished (:type (last events))))
      (rt/shutdown! r))))

(deftest start-run-returns-watermark-test
  (testing "start-run! 交出起跑前的 seq 水位，拿它订阅一条不漏——run 立刻起跑，"
    (testing "而调用方要等返回值才订阅，中间那段真空只能靠 :since 补"
      (let [hold (promise)
            r (sup/runtime {:provider (sup/provider [{:text "第一轮"} {:text "第二轮"}]
                                                    {:hold hold})})]
        ;; 第一个 run：全程没有订阅者
        (let [{:keys [since]} (rt/start-run! r "c1" "hi")]
          (is (= -1 since) "全新会话的水位是 -1")
          (deliver hold true))
        (sup/wait-for #(= :idle (:state (rt/run-status r "c1"))))
        ;; 第二个 run：拿 :since 订阅，必须**从 :run/started 开始**
        (let [{:keys [since]} (rt/start-run! r "c1" "再来")
              c (sup/collector)]
          (rt/subscribe r "c1" {:since since :on-event (:on-event c)})
          (is (sup/wait-for #(sup/terminal-event ((:events c)))))
          (is (= :run/started (:type (first ((:events c)))))
              "第一条就是 :run/started——传 nil 的话它已经溜过去了")
          (is (= :run/finished (:type (last ((:events c)))))))
        (rt/shutdown! r)))))

(deftest run-status-test
  (let [r (sup/runtime {:provider (sup/provider [{:text "ok"}])})]
    (is (nil? (rt/run-status r "不存在")))
    (run-to-terminal! r "c1" "hi")
    (let [st (rt/run-status r "c1")]
      (is (= :idle (:state st)))
      (is (false? (:stopping? st)))
      (is (= ["c1"] (rt/conversations r)))
      (is (pos? (:seq st))))
    (rt/shutdown! r)))

(deftest run-detached-leaves-no-trace-test
  (testing "不留痕的 run：事件照出，但注册表里什么都没多"
    (let [r (sup/runtime {:provider (sup/provider [{:text "你可以问问天气"}])})
          out (atom [])
          done (rt/run-detached!
                {:agent ((:agent-fn r) {:conversation-id "throwaway" :tools []})
                 :message "猜猜用户下一句想说什么"
                 :on-event #(swap! out conj %)})]
      (is (some? (deref done 5000 nil)) "跑完了")
      (is (= :run/started (:type (first @out))))
      (is (= :run/finished (:type (last @out))) "终态照旧良构")
      (is (= "你可以问问天气" (sup/text-of @out)))
      (is (= (range (count @out)) (map :seq @out)) "seq 从 0 起，自己一套号")
      (is (empty? (rt/conversations r)) "**没有会话进注册表**——这正是它与 start-run! 的分野")
      (is (nil? (rt/run-status r "throwaway")))
      (rt/shutdown! r))))

(deftest thread-read-surface-test
  (testing "线程只读面要的两个出口：事件缓冲 + 摘会话"
    (let [r (sup/runtime {:provider (sup/provider [{:text "你好"}])})
          c (sup/collector)]
      (rt/subscribe r "c1" {:on-event (:on-event c)})
      (rt/start-run! r "c1" "hi")
      (is (sup/wait-for #(sup/terminal-event ((:events c)))))
      (testing "buffered-events 就是那份环形缓冲（有界、不落库）"
        (let [evs (rt/buffered-events r "c1")]
          (is (= (mapv :type ((:events c))) (mapv :type evs)))
          (is (= :run/finished (:type (last evs))))))
      (is (nil? (rt/buffered-events r "不存在的会话")))
      (testing "last-active 露出来，线程列表要按它排"
        (is (number? (:last-active (rt/run-status r "c1")))))
      (testing "forget! 摘会话（**不动 ChatMemory**——历史归历史）"
        (rt/forget! r "c1")
        (is (empty? (rt/conversations r)))
        (is (nil? (rt/run-status r "c1"))))
      (rt/shutdown! r))))

;; ── start-run! 离开调用线程（观澜 2026-12-10 反馈 chartroom-start-run-runs-inline）──────────
;; 模型调用的 deferred 在延续挂上去之前就完成了（桩、本地小模型、恰好很快的端点）⇒ CompletableFuture 在挂延续的
;; 那根线程上当场续。修之前：整轮（连第一轮的工具调用）都在调 start-run! 的线程上跑，工具卡着 ⇒ start-run! 不返回。
;; 平时这是个竞态（虚拟线程上的那一步恰好跑得比挂延续快，观澜压测 112 遍才撞一次）⇒ 这里把 `async/vthread` 与
;; 模型的两个异步入口换成「当场同步调完、回已完成的 deferred」，竞态变成必然。
;; ⚠ start-run! 放在 future 里调、带上限地等 —— 回归时这条测试是**红**，⛔ 不把整套测试吊死。

(def ^:private inline-gate (atom nil))

(deftool inline-gated
  "卡在闸门上，测试放行后才返回"
  [[label :string "记号"]]
  (when-let [g @inline-gate] (deref g 60000 nil))
  (str "放行 " label))

(deftest start-run-returns-off-caller-thread-test
  (testing "模型 deferred 已完成 + 第一轮工具卡住 ⇒ start-run! 仍立刻返回（不在调用线程上跑整轮）"
    ;; 平时 chat-async 的第一步（heal：读 store）丢进虚拟线程，它若在延续挂上去之前就完成，后面整轮就在挂延续的线程上当场续。
    ;; 把 `async/vthread` 换成「当场跑完、回已完成的 deferred」⇒ 这个竞态每次都输；模型调用的兜底同理。
    (with-redefs [async/vthread (fn [thunk] (async/completed (thunk)))
                  cm/call-async* (fn [m req] (async/completed (cm/call m req)))
                  cm/stream-call-async* (fn [m req on-token] (async/completed (cm/stream-call m req on-token)))]
      (let [gate (promise)
            _ (reset! inline-gate gate)
            r (sup/runtime {:provider (sup/provider [(tool-call-response "tc1" "inline-gated" {:label "A"})
                                                     {:text "收尾"}])
                            :tools [#'inline-gated]})
            c (sup/collector)
            _ (rt/subscribe r "c1" {:on-event (:on-event c)})
            started (future (rt/start-run! r "c1" "跑"))
            res (deref started 3000 ::timeout)]
        (try
          (is (not= ::timeout res) "工具还卡着，start-run! 就该返回了")
          (is (= :started (:status res)))
          (is (sup/wait-for #(some #{:tool/started} ((:types c)))) "工具确实开始跑了（卡在闸门上）")
          (finally (deliver gate true)))
        (is (sup/wait-for #(sup/terminal-event ((:events c)))))
        (is (= :run/finished (:type (sup/terminal-event ((:events c))))))
        (is (not= :timeout (deref started 5000 :timeout)))
        (rt/shutdown! r)))))

(deftest run-detached-returns-off-caller-thread-test
  (testing "模型 deferred 已完成 + 第一轮工具卡住 ⇒ run-detached! 仍立刻返回（不在调用线程上跑整轮）"
    ;; 与 start-run! 的判据同一套竞态钉法：模型 / store 的异步入口当场完成，
    ;; 只有第一轮工具卡在闸门上 ⇒ run-detached! 若还在调用线程发起，future 那一步就吊死。
    (with-redefs [async/vthread (fn [thunk] (async/completed (thunk)))
                  cm/call-async* (fn [m req] (async/completed (cm/call m req)))
                  cm/stream-call-async* (fn [m req on-token] (async/completed (cm/stream-call m req on-token)))]
      (let [gate (promise)
            _ (reset! inline-gate gate)
            r (sup/runtime {:provider (sup/provider [(tool-call-response "tc1" "inline-gated" {:label "A"})
                                                     {:text "收尾"}])
                            :tools [#'inline-gated]})
            c (sup/collector)
            a ((:agent-fn r) {:conversation-id "suggest" :tools []})
            done (future (rt/run-detached! {:agent a
                                            :message "猜一句"
                                            :on-event (:on-event c)}))
            res (deref done 3000 ::timeout)]
        (try
          (is (not= ::timeout res) "工具还卡着，run-detached! 就该返回了")
          (is (false? (and (instance? CompletableFuture res)
                           (.isDone ^CompletableFuture res)))
              "run 没跑完，返回的 future 不该先完成")
          (is (sup/wait-for #(some #{:tool/started} ((:types c)))) "工具确实开始跑了（卡在闸门上）")
          (finally (deliver gate true)))
        (is (sup/wait-for #(sup/terminal-event ((:events c)))))
        (is (= :run/finished (:type (sup/terminal-event ((:events c))))))
        (is (= "收尾" (sup/text-of ((:events c)))))
        (is (true? (and (instance? CompletableFuture res)
                        (.isDone ^CompletableFuture res))))
        (rt/shutdown! r)))))
