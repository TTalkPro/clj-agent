(ns im.ttalk.agent.mcp.pool-test
  "SA-08：MCP 连接池——不可达冷却 + 客户端作用域。"
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [im.ttalk.agent.mcp.protocol :as p]
            [im.ttalk.agent.mcp.tools :as mt]))

(defn- server
  "可开关的假 server：`up?` 为假时传输层直接抛（= 连不上）。"
  [up? log tools]
  (fn [msg]
    (when-not @up? (throw (java.net.ConnectException. "Connection refused")))
    (swap! log conj (get msg "method"))
    {"jsonrpc" "2.0" "id" (get msg "id")
     "result" (case (get msg "method")
                "server/discover" {"supportedVersions" [p/version-2026-07] "capabilities" {"tools" {}}}
                "tools/list" {"tools" tools}
                "tools/call" {"content" [{"type" "text" "text" (str "ok:" (get-in msg ["params" "name"]))}]}
                {})}))

(def ^:private a-tools [{"name" "a_tool" "description" "A" "inputSchema" {"type" "object"}}])
(def ^:private b-tools [{"name" "b_tool" "description" "B" "inputSchema" {"type" "object"}}])

(deftest cooldown-test
  (let [now (atom 0)
        a-up (atom true) b-up (atom false)
        pool (mt/server-pool [{:server-id "a" :transport (server a-up (atom []) a-tools)}
                              {:server-id "b" :transport (server b-up (atom []) b-tools)}]
                             :cooldown-ms 10000 :clock #(deref now))]
    (testing "起来时 b 挂着：只有 a 的工具，b 进冷却"
      (is (= ["a_tool"] (mapv :name (mt/pool-tools pool))))
      (is (false? (get-in (mt/pool-status pool) ["b" :up?]))))
    (testing "冷却期内 b 不重试；过了冷却 b 起来了就接入"
      (reset! b-up true)
      (reset! now 5000)
      (is (= ["a_tool"] (mapv :name (mt/pool-tools pool))))
      (reset! now 10001)
      (is (= ["a_tool" "b_tool"] (mapv :name (mt/pool-tools pool)))))
    (testing "运行中 a 挂了：调用失败一次 → 冷却；冷却中快速失败、不碰网络；工具从可用列表消失"
      (let [a-tool (first (filter #(= "a_tool" (:name %)) (mt/pool-tools pool)))]
        (is (= "ok:a_tool" ((:handler a-tool) {} {})))
        (reset! a-up false)
        (is (thrown? Exception ((:handler a-tool) {} {})))
        (is (not (mt/available? pool "a_tool")))
        (is (mt/available? pool "b_tool"))
        (is (mt/available? pool "not_a_pool_tool") "池外工具一律可用")
        (is (= #{"b_tool"} (mt/available-tool-names pool)))
        (let [t (try ((:handler a-tool) {} {}) nil (catch Exception t t))]
          (is (:mcp/cooling (ex-data t)))
          (is (str/includes? (.getMessage ^Exception t) "暂时不可达")))
        (testing "冷却过了、server 回来了 → 调用恢复"
          (reset! a-up true)
          (swap! now + 10001)
          (is (= "ok:a_tool" ((:handler a-tool) {} {})))
          (is (mt/available? pool "a_tool")))))
    (mt/close-pool! pool)))

(deftest client-scope-test
  (testing ":per-call：每次调用都重新握手"
    (let [log (atom [])
          pool (mt/server-pool [{:server-id "a" :transport (server (atom true) log a-tools)}] :client-scope :per-call)
          t (first (mt/pool-tools pool))]
      ((:handler t) {} {})
      ((:handler t) {} {})
      (is (= 3 (count (filter #{"server/discover"} @log))) "list 一次 + 两次调用各一次")))
  (testing ":shared：一个客户端复用"
    (let [log (atom [])
          pool (mt/server-pool [{:server-id "a" :transport (server (atom true) log a-tools)}])
          t (first (mt/pool-tools pool))]
      ((:handler t) {} {})
      ((:handler t) {} {})
      (is (= 1 (count (filter #{"server/discover"} @log))))))
  (testing "自定义作用域"
    (let [made (atom 0)
          log (atom [])
          pool (mt/server-pool [{:server-id "a" :transport (server (atom true) log a-tools)}]
                               :client-scope (fn [spec] (swap! made inc)
                                               ((requiring-resolve 'im.ttalk.agent.mcp.client/client) spec)))
          t (first (mt/pool-tools pool))]
      ((:handler t) {} {})
      (is (= 2 @made)))))
