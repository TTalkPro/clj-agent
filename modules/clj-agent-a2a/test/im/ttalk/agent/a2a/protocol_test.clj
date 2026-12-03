(ns im.ttalk.agent.a2a.protocol-test
  "数据模型、错误表、REST 路由、名片、存储的单元测试。"
  (:require [clojure.test :refer [deftest is testing]]
            [im.ttalk.agent.a2a.card :as card]
            [im.ttalk.agent.a2a.convert :as c]
            [im.ttalk.agent.a2a.errors :as e]
            [im.ttalk.agent.a2a.rest :as rest]
            [im.ttalk.agent.a2a.store :as store]
            [im.ttalk.agent.a2a.types :as types]
            [cheshire.core :as json]
            [clojure.string :as str]))

(defn- invalid? [f]
  (try (f) false
       (catch clojure.lang.ExceptionInfo ex (= :invalid-params (:type (e/error-of ex))))))

;; ── types ────────────────────────────────────────────

(deftest task-states-roundtrip
  (doseq [s types/task-states]
    (is (= s (types/str->state (types/state->str s)))))
  (is (= "TASK_STATE_INPUT_REQUIRED" (types/state->str :input-required)))
  (is (nil? (types/str->state "completed")))
  (is (nil? (types/str->state "TASK_STATE_UNSPECIFIED")))
  (is (types/terminal? :rejected))
  (is (not (types/terminal? :input-required)))
  (is (types/interrupted? :auth-required)))

(deftest timestamps
  (let [ms 1764671400123]
    (is (= "2025-12-02T10:30:00.123Z" (types/ms->iso ms)))
    (is (= ms (types/iso->ms (types/ms->iso ms))))
    (is (= ms (types/iso->ms "2025-12-02T18:30:00.123+08:00")))
    (is (nil? (types/iso->ms "yesterday")))))

;; ── convert ──────────────────────────────────────────

(deftest decode-message-strips-unknown-fields
  (is (= {"messageId" "m1" "role" "ROLE_USER" "parts" [{"text" "hi"}] "extensions" ["urn:x"]}
         (c/decode-message {"messageId" "m1" "role" "ROLE_USER"
                            "parts" [{"text" "hi" "kind" "text"}] "extensions" ["urn:x"] "bogus" 1}))))

(deftest decode-message-rejects
  (doseq [bad [{"role" "ROLE_USER" "parts" [{"text" "x"}]}
               {"messageId" "m" "role" "ROLE_USER" "parts" []}
               {"messageId" "m" "role" "user" "parts" [{"text" "x"}]}
               {"messageId" "m" "role" "ROLE_USER" "parts" [{"text" "x" "url" "u"}]}
               {"messageId" "m" "role" "ROLE_USER" "parts" [{"raw" "%%%"}]}
               "not a map"]]
    (is (invalid? #(c/decode-message bad)) (pr-str bad))))

(deftest decode-parts
  (is (= {"raw" "AQID" "mediaType" "image/png" "filename" "a.png"}
         (c/decode-part {"raw" "AQID" "mediaType" "image/png" "filename" "a.png"})))
  (is (= {"data" {"k" 1}} (c/decode-part {"data" {"k" 1}}))))

(deftest decode-send-request
  (let [r (c/decode-send-request {"message" (c/text-message :user "x")
                                  "configuration" {"historyLength" 3 "returnImmediately" true
                                                   "acceptedOutputModes" ["text/plain"]}
                                  "tenant" "acme"})]
    (is (= 3 (:history-length r)))
    (is (true? (:return-immediately? r)))
    (is (= "acme" (:tenant r))))
  (is (invalid? #(c/decode-send-request {"message" (c/text-message :user "x")
                                         "configuration" {"historyLength" -1}}))))

(deftest encode-task
  (let [rec {:id "t1" :context-id "c1" :state :completed :status-timestamp 0
             :history [{"n" 1} {"n" 2} {"n" 3}] :artifacts [{"artifactId" "a" "parts" []}] :metadata {}}
        full (c/encode-task rec)]
    (is (= "TASK_STATE_COMPLETED" (get-in full ["status" "state"])))
    (is (= "1970-01-01T00:00:00.000Z" (get-in full ["status" "timestamp"])))
    (is (= 3 (count (get full "history"))))
    (is (not (contains? full "metadata")))
    (let [trim (c/encode-task rec {:history-length 2 :include-artifacts? false})]
      (is (= [{"n" 2} {"n" 3}] (get trim "history")))
      (is (not (contains? trim "artifacts"))))
    (is (not (contains? (c/encode-task rec {:history-length 0}) "history")))))

(deftest stream-wrappers
  (let [ev (c/artifact-update {:task-id "t" :context-id "c" :artifact {} :append? true})]
    (is (= {"taskId" "t" "contextId" "c" "artifact" {} "append" true} ev))
    (is (contains? (c/stream-response :artifact-update ev) "artifactUpdate"))))

;; ── errors ───────────────────────────────────────────

(deftest jsonrpc-error-shape
  (let [obj (e/jsonrpc-error-object (e/error :task-not-found "Task not found" {:taskId "t1"}))
        [info] (get obj "data")]
    (is (= -32001 (get obj "code")))
    (is (= "type.googleapis.com/google.rpc.ErrorInfo" (get info "@type")))
    (is (= "TASK_NOT_FOUND" (get info "reason")))
    (is (= "a2a-protocol.org" (get info "domain")))
    (is (= {"taskId" "t1"} (get info "metadata")))
    (is (= {:type :task-not-found :message "Task not found" :metadata {"taskId" "t1"}}
           (e/from-jsonrpc (json/parse-string (json/generate-string obj)))))))

(deftest http-error-shape
  (let [err (e/error :task-not-cancelable "no")
        body (e/http-body err)]
    (is (= 400 (e/http-status :task-not-cancelable)))
    (is (= "FAILED_PRECONDITION" (get-in body ["error" "status"])))
    (testing "同为 400，靠 ErrorInfo.reason 区分"
      (is (= :task-not-cancelable (:type (e/from-http 400 body)))))
    (is (= :task-not-found (:type (e/from-http 404 "x"))))))

(deftest error-table
  (doseq [[t code] [[:task-not-found -32001] [:task-not-cancelable -32002] [:push-notification-not-supported -32003]
                    [:unsupported-operation -32004] [:content-type-not-supported -32005]
                    [:invalid-agent-response -32006] [:extended-agent-card-not-configured -32007]
                    [:extension-support-required -32008] [:version-not-supported -32009]]]
    (is (= code (e/jsonrpc-code t)))
    (is (= t (:type (e/from-jsonrpc {"code" code "message" ""}))))))

;; ── REST 路由 ────────────────────────────────────────

(defn- route [m p] (rest/route m (vec (remove str/blank? (str/split p #"/")))))

(deftest rest-routes
  (is (= [:ok :send-message {}] (route "POST" "/message:send")))
  (is (= [:ok :send-streaming-message {}] (route "POST" "/message:stream")))
  (is (= [:ok :get-task {"id" "t1"}] (route "GET" "/tasks/t1")))
  (is (= [:ok :list-tasks {}] (route "GET" "/tasks")))
  (is (= [:ok :cancel-task {"id" "t1"}] (route "POST" "/tasks/t1:cancel")))
  (is (= [:ok :subscribe-to-task {"id" "t1"}] (route "POST" "/tasks/t1:subscribe")))
  (is (= [:ok :subscribe-to-task {"id" "t1"}] (route "GET" "/tasks/t1:subscribe")))
  (is (= [:ok :create-push-config {"taskId" "t1"}] (route "POST" "/tasks/t1/pushNotificationConfigs")))
  (is (= [:ok :delete-push-config {"taskId" "t1" "id" "c"}] (route "DELETE" "/tasks/t1/pushNotificationConfigs/c")))
  (is (= [:ok :get-extended-agent-card {}] (route "GET" "/extendedAgentCard")))
  (is (= [:ok :get-task {"id" "t1" "tenant" "acme"}] (route "GET" "/acme/tasks/t1")))
  (is (= [:ok :list-tasks {"tenant" "acme"}] (route "GET" "/acme/tasks")))
  (is (= [:method-not-allowed] (route "GET" "/message:send")))
  (is (= [:method-not-allowed] (route "DELETE" "/tasks/t1")))
  (is (= [:not-found] (route "GET" "/nothing"))))

(deftest rest-path-for-roundtrip
  (doseq [[op params] [[:get-task {"id" "t1"}]
                       [:cancel-task {"id" "t1" "tenant" "acme"}]
                       [:get-push-config {"taskId" "t1" "id" "c1"}]
                       [:list-tasks {}]]]
    (let [[m p] (rest/path-for op params)]
      (is (= [:ok op params] (route m p))))))

;; ── 名片 ─────────────────────────────────────────────

(deftest card-generate
  (let [cd (card/generate {:name "A" :description "d"
                           :interfaces [{:url "https://h/a2a" :binding :jsonrpc}
                                        {:url "https://h/rest" :binding :http-json :tenant "t"}]
                           :extensions [{:uri "urn:ext:a" :required? true} {:uri "urn:ext:b"}]
                           :provider {:organization "Org" :url "https://org"}
                           :skills [{:id "s" :name "S" :description "skill" :tags ["x"]}]})
        [i1 i2] (get cd "supportedInterfaces")]
    (is (= "JSONRPC" (get i1 "protocolBinding")))
    (is (= "1.0" (get i1 "protocolVersion")))
    (is (= "HTTP+JSON" (get i2 "protocolBinding")))
    (is (= "t" (get i2 "tenant")))
    (is (= ["urn:ext:a"] (card/required-extensions cd)))
    (is (not (contains? cd "url")))
    (is (= cd (card/decode (json/generate-string cd))))
    (is (= :bad-card (e/kind (try (card/generate {:name "x" :description "y"}) (catch Exception ex ex)))))))

(deftest card-select-interface
  (let [cd {"supportedInterfaces" [{"url" "g" "protocolBinding" "GRPC" "protocolVersion" "1.0"}
                                   {"url" "old" "protocolBinding" "JSONRPC" "protocolVersion" "0.3"}
                                   {"url" "r" "protocolBinding" "HTTP+JSON" "protocolVersion" "1.0.2"}
                                   {"url" "j" "protocolBinding" "JSONRPC" "protocolVersion" "1.0"}]}]
    (is (= "r" (get (card/select-interface cd {}) "url")))
    (is (= "j" (get (card/select-interface cd {:bindings [:jsonrpc]}) "url")))
    (is (= :no-compatible-interface (e/kind (try (card/select-interface cd {:versions ["2.0"]}) (catch Exception ex ex)))))))

(deftest card-etag-stable
  (let [cd (card/generate {:name "A" :description "d" :url "u"})]
    (is (= (card/etag cd) (card/etag cd)))
    (is (not= (card/etag cd) (card/etag (assoc cd "version" "2"))))))

;; ── 存储 ─────────────────────────────────────────────

(defn- rec [id ctx state ts]
  {:id id :context-id ctx :owner "o" :tenant nil :state state :status-message nil :status-timestamp ts
   :history [] :artifacts [] :metadata {} :created-at ts :updated-at ts})

(defn- q [extra]
  (merge {:owner "o" :tenant nil :context-id nil :state nil :since nil :offset 0 :limit 10} extra))

(deftest memory-store-query
  (let [s (store/in-memory-store)]
    (doseq [i (range 1 6)]
      (store/put-task! s (rec (str "t" i) (if (even? i) "even" "odd") (if (= i 3) :completed :working) i)))
    (store/put-task! s (assoc (rec "other" "odd" :working 9) :owner "x"))
    (is (= ["t5" "t4" "t3" "t2" "t1"] (mapv :id (:tasks (store/list-tasks s (q {}))))))
    (is (= 3 (:total (store/list-tasks s (q {:context-id "odd" :limit 2})))))
    (is (= ["t3"] (mapv :id (:tasks (store/list-tasks s (q {:state :completed}))))))
    (is (= 2 (:total (store/list-tasks s (q {:since 4})))))
    (is (= ["t2"] (mapv :id (:tasks (store/list-tasks s (q {:offset 3 :limit 1}))))))
    (is (nil? (store/get-task s "nope")))))

(deftest memory-store-push-configs
  (let [s (store/in-memory-store)]
    (store/put-task! s (rec "t" "c" :working 1))
    (store/put-push-config! s "t" {"id" "b" "url" "u1"})
    (store/put-push-config! s "t" {"id" "a" "url" "u2"})
    (store/put-push-config! s "t" {"id" "b" "url" "u3"})
    (is (= ["u3" "u2"] (mapv #(get % "url") (store/list-push-configs s "t"))) "覆盖不改变顺序")
    (store/delete-push-config! s "t" "a")
    (is (= 1 (count (store/list-push-configs s "t"))))
    (store/delete-task! s "t")
    (is (= [] (store/list-push-configs s "t")) "删任务连带删配置")))

(deftest memory-store-ttl-and-max
  (let [s (store/in-memory-store {:ttl-ms 1000 :max-tasks 2})
        now (types/now-ms)]
    (store/put-task! s (rec "old" "c" :completed (- now 5000)))
    (is (nil? (store/get-task s "old")))
    (store/put-task! s (rec "a" "c" :completed (- now 10)))
    (store/put-task! s (rec "b" "c" :working now))
    (store/put-task! s (rec "c" "c" :working now))
    (is (nil? (store/get-task s "a")) "超限淘汰最早到终态的任务")
    (is (some? (store/get-task s "b")))))

(deftest record-json-roundtrip
  (let [r (assoc (rec "t" "c" :input-required 123) :tenant "acme" :history [{"messageId" "m"}])
        j (store/record->json r)]
    (is (= "TASK_STATE_INPUT_REQUIRED" (get j "state")))
    (is (= r (store/json->record (json/parse-string (json/generate-string j)))))))
