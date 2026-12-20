(ns im.ttalk.agent.tool-test
  "deftool 宏：参数默认值与 schema 单测"
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest testing is]]
            [malli.core :as m]
            [im.ttalk.agent.tool :as tool :refer [deftool]]
            [im.ttalk.agent.tool-schema :as ts]))

(deftool round-num
  "舍入到指定精度"
  [[x :number "值"]
   [precision :int "精度" :default 2]]
  {:x x :precision precision})

(deftool greet-ctx
  "带 context 与默认值"
  [[name :string "名字"]
   [greeting :string "问候语" :default "你好"]]
  {:context true}
  {:msg (str greeting "," name) :ctx ctx})

(deftest default-value-applied-when-omitted
  (testing "LLM 省略带 :default 的参数时取默认值，而非 nil（回归 BUG4）"
    ;; 修复前：解构无 :or，precision 为 nil
    (is (= {:x 3.14 :precision 2} (round-num {:x 3.14})))
    (is (= {:x 3.14 :precision 5} (round-num {:x 3.14 :precision 5})))))

(deftest default-value-applied-context-tool
  (testing "context 工具的默认值同样生效"
    (is (= "你好,张三" (:msg (greet-ctx {:name "张三"} {}))))
    (is (= "Hi,张三" (:msg (greet-ctx {:name "张三" :greeting "Hi"} {}))))))

(deftest schema-marks-default-param-optional
  (testing "带 :default 的参数不在 required 列表中"
    (let [schema (tool/get-schema #'round-num)
          required (get-in schema [:input_schema :required])]
      (is (= ["x"] required))
      (is (contains? (get-in schema [:input_schema :properties]) :precision)))))

(deftool record-codex-event
  "对象参数带嵌套 schema"
  [[event :object "事件本身"
    :properties {:chapter {:type "integer" :description "章节"}
                 :title {:type "string" :description "标题"}}
    :required ["chapter" "title"]
    :additional-properties false]
   [lands :array "落点" :items {:type "string"}]]
  {:event event :lands lands})

(deftest object-param-preserves-nested-schema
  (testing "对象参数的 :properties / :required / :additional-properties 进 schema"
    (let [schema (tool/get-schema #'record-codex-event)]
      (is (= {:type "object"
              :description "事件本身"
              :properties {:chapter {:type "integer" :description "章节"}
                           :title {:type "string" :description "标题"}}
              :required ["chapter" "title"]
              :additionalProperties false}
             (get-in schema [:input_schema :properties :event])))
      (testing "嵌套 required 也参与调用前校验"
        (let [err (:error (tool/invoke #'record-codex-event {:event {} :lands ["a"]}))]
          (is (re-find #"缺少必需参数: event\.chapter" err))
          (is (re-find #"缺少必需参数: event\.title" err)))))))

(deftool wide-tool
  "十个参数的声明顺序必须保留"
  [[p01 :string "01"] [p02 :string "02"] [p03 :string "03"] [p04 :string "04"] [p05 :string "05"]
   [p06 :string "06"] [p07 :string "07"] [p08 :string "08"] [p09 :string "09"] [p10 :string "10"]]
  (str p01 p02 p03 p04 p05 p06 p07 p08 p09 p10))

(deftest property-order-follows-declaration
  (testing "properties 超过 8 个键时仍按声明顺序写出"
    (let [properties (get-in (tool/get-schema #'wide-tool)
                             [:input_schema :properties])]
      (is (= [:p01 :p02 :p03 :p04 :p05 :p06 :p07 :p08 :p09 :p10]
             (keys properties))))))

(deftool nested-object
  "对象参数的属性表写成键值对 vector"
  [[payload :object "载荷"
    :properties [[:chapter {:type "integer" :description "章节"}]
                 [:title {:type "string" :description "标题"}]
                 [:lands {:type "array" :description "落点"
                          :items {:type "string"}}]]
    :required ["chapter"]]
   [note :string "备注"]]
  {:payload payload :note note})

(deftest nested-properties-pairs-vector-keeps-order
  (testing ":properties 写成 [[k schema] …] 键值对 vector 时按声明顺序写出"
    (let [properties (get-in (tool/get-schema #'nested-object)
                             [:input_schema :properties :payload :properties])]
      (is (= [:chapter :title :lands] (keys properties)))
      (is (= "integer" (get-in properties [:chapter :type])))))
  (testing "键值对 vector 形式照样参与嵌套必填校验"
    (is (re-find #"缺少必需参数: payload\.chapter"
                 (:error (tool/invoke #'nested-object {:payload {} :note "n"}))))))

(deftool array-item-objects
  "数组条目里的对象属性表（键值对 vector 要递归到 :items 里）"
  [[ops :array "操作"
    :items {:type "object" :description "单个操作"
            :properties [[:action {:type "string" :description "动作"}]
                         [:target {:type "string" :description "目标"}]
                         [:patch {:type "object" :description "补丁"
                                  :properties [[:start {:type "integer"}]
                                               [:text {:type "string"}]]
                                  :required ["start"]}]
            ]
            :required ["action"]}]
   [why :string "原因"]]
  {:ops ops :why why})

(deftest pairs-vector-reaches-items
  (testing ":items 里数组条目的属性表（键值对 vector）也转成保序 map"
    (let [schema (tool/get-schema #'array-item-objects)
          items (get-in schema [:input_schema :properties :ops :items])]
      (is (= [:action :target :patch]
             (keys (:properties items))))
      (is (= ["action"] (:required items)))
      (testing "更深的嵌套对象同样吃键值对 vector"
        (is (= [:start :text]
               (keys (get-in items [:properties :patch :properties]))))
        (is (= "integer" (get-in items [:properties :patch :properties :start :type]))))))
  (testing ":items 里的嵌套必填照样参与校验"
    (let [err (:error (tool/invoke #'array-item-objects {:ops [{:patch {}}] :why "w"}))]
      (is (re-find #"缺少必需参数: ops\[0\]\.action" err))
      (is (re-find #"缺少必需参数: ops\[0\]\.patch\.start" err)))))

;;; ============================================================
;;; AOT 判据：参数声明顺序在**编译后**仍须一致
;;; ============================================================

(def ^:private aot-probe-src
  "AOT 探针：10 个参数（>8 ⇒ 常量 map 会退化成 hash map）+ 一个键值对 vector 形式的
   嵌套属性表。编译成 class 后加载，才算真正复现 AOT（tools.build 的 compile-clj）。"
  (str "(ns aotprobe1.probe (:require [im.ttalk.agent.tool :refer [deftool]]))\n"
       "(deftool wide \"d\"\n"
       "  [[p0 :string \"0\"] [p1 :string \"1\"] [p2 :string \"2\"] [p3 :string \"3\"] [p4 :string \"4\"]\n"
       "   [p5 :string \"5\"] [p6 :string \"6\"] [p7 :string \"7\"] [p8 :string \"8\"] [p9 :string \"9\"]\n"
       "   [payload :object \"载荷\"\n"
       "    :properties [[:chapter {:type \"integer\"}] [:title {:type \"string\"}]]]\n"
       "   [ops :array \"操作\"\n"
       "    :items {:type \"object\" :properties [[:action {:type \"string\"}] [:target {:type \"string\"}]]}]\n"
       "   ]\n"
       "  p0)\n"))

(def ^:private aot-malli-probe-src
  "AOT 探针（Malli）：声明 :args-schema 的工具，编译后 validator 必须仍可调用。"
  (str "(ns aotprobe2.probe (:require [im.ttalk.agent.tool :refer [deftool]]))\n"
       "(deftool guarded \"g\"\n"
       "  [[n :int \"n\"]]\n"
       "  {:args-schema [:map [:n [:and :int [:> 0]]]]}\n"
       "  n)\n"))

(defn- delete-tree!
  [dir]
  (try
    (doseq [f (reverse (file-seq dir))]
      (.delete (io/file f)))
    (catch Exception _ nil)))

(defn- run-aot-probe
  "把探针**编译成 class** 再加载，返回 {:top-keys […] :nested-keys […] :item-keys […]
   :malli [validator-fn? 非法参数被拒? 合法参数通过?]}。

   走子进程：编译产物必须与源码分开加载（同一 JVM 里 require 会直接吃源码），
   才能复现 AOT 下「常量 map 被重建」的路径。"
  []
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory
                       "clj-agent-aot"
                       (make-array java.nio.file.attribute.FileAttribute 0)))
        src-dir (io/file dir "aotprobe1")
        src-dir2 (io/file dir "aotprobe2")]
    (.mkdirs src-dir)
    (.mkdirs src-dir2)
    (spit (io/file src-dir "probe.clj") aot-probe-src)
    (spit (io/file src-dir2 "probe.clj") aot-malli-probe-src)
    (try
      (let [script (str "(require '[im.ttalk.agent.tool :as tool])\n"
                         "(binding [*compile-path* \"" dir "\"] (compile 'aotprobe1.probe))\n"
                         "(binding [*compile-path* \"" dir "\"] (compile 'aotprobe2.probe))\n"
                         "(require 'aotprobe1.probe)\n"
                         "(require 'aotprobe2.probe)\n"
                         "(let [v (ns-resolve (find-ns 'aotprobe1.probe) 'wide)\n"
                         "      props (get-in (:tool/schema (meta v)) [:input_schema :properties])\n"
                         "      nested (get-in props [:payload :properties])\n"
                         "      item-props (get-in props [:ops :items :properties])]\n"
                         "  (println \"PROBE_TOP\" (pr-str (keys props)))\n"
                         "  (println \"PROBE_NESTED\" (pr-str (keys nested)))\n"
                         "  (println \"PROBE_ITEM\" (pr-str (keys item-props))))\n"
                         "(let [v (ns-resolve (find-ns 'aotprobe2.probe) 'guarded)]\n"
                         "  (println \"PROBE_MALLI\" (pr-str\n"
                         "    [(fn? (:tool/args-validator (meta v)))\n"
                         "     (:success (tool/invoke v {:n 0}))\n"
                         "     (:success (tool/invoke v {:n 1}))])))\n")
            java-bin (str (System/getProperty "java.home") java.io.File/separator "bin"
                          java.io.File/separator "java")
            cp (str dir java.io.File/pathSeparator (System/getProperty "java.class.path"))
            {:keys [exit out err]} (shell/sh java-bin "-cp" cp "clojure.main" "-e" script)
            pick (fn [tag]
                    (some (fn [line]
                            (when (str/starts-with? line (str tag " "))
                              (edn/read-string (subs line (inc (count tag))))))
                          (str/split-lines out)))]
        (when-not (zero? exit)
          (throw (ex-info (str "AOT 探针子进程退出码 " exit "\n" err) {:exit exit :err err})))
        {:top-keys    (vec (pick "PROBE_TOP"))
         :nested-keys (vec (pick "PROBE_NESTED"))
         :item-keys   (vec (pick "PROBE_ITEM"))
         :malli       (vec (pick "PROBE_MALLI"))})
      (finally
        (delete-tree! dir)))))

(deftest schema-order-survives-aot
  (testing "AOT 编译后参数声明顺序仍与源码一致（回归：schema 曾是常量，>8 键即 hash map）"
    (let [{:keys [top-keys nested-keys item-keys malli]} (run-aot-probe)]
      (is (= [:p0 :p1 :p2 :p3 :p4 :p5 :p6 :p7 :p8 :p9 :payload :ops] top-keys))
      (is (= [:chapter :title] nested-keys))
      (testing ":items 里数组条目的属性表在 AOT 下也保序"
        (is (= [:action :target] item-keys)))
      (testing "Malli validator 在加载期编译，AOT 后仍可用且照常拦下非法参数"
        (is (= [true false true] malli))))))

(deftool needs-city
  "查天气（city 必填）"
  [[city :string "城市"]]
  (str city " 晴"))

(deftest invoke-validates-required-args
  (testing "LLM 漏传必填参数时返回明确错误，而非进入函数体 NPE（回归：validate-args 曾是死代码）"
    (let [r (tool/invoke #'needs-city {})]
      (is (false? (:success r)))
      (is (re-find #"缺少必需参数: city" (:error r)))))
  (testing "提供必填参数正常执行"
    (let [r (tool/invoke #'needs-city {:city "北京"})]
      (is (:success r))
      (is (= "北京 晴" (:result r)))))
  (testing "带 :default 的参数省略不算缺参"
    (is (:success (tool/invoke #'round-num {:x 1})))))

(deftool declares-timeout
  "声明超时的工具"
  [[x :string "输入"]]
  {:timeout 500}
  x)

(deftest timeout-option-emits-metadata
  (testing ":timeout 选项生成 :tool/timeout 元数据（回归：曾是死选项——白名单收下、元数据不产、全库零读取）"
    (is (= 500 (:tool/timeout (meta #'declares-timeout))))
    (is (= 500 (tool/timeout-spec #'declares-timeout))))
  (testing "未声明 → nil（invoke-tool 据此回落引擎缺省或不超时）"
    (is (nil? (tool/timeout-spec #'round-num)))
    (is (nil? (tool/timeout-spec #'greet-ctx))))
  (testing "裸 tool/invoke（不经 chat-client）不超时——超时由 chat-client/invoke-tool 强制，
            tool/invoke 是更内层的原语，不消费 :timeout 声明（语义钉子）"
    (let [r (tool/invoke #'declares-timeout {:x "ok"})]
      (is (:success r))
      (is (= "ok" (:result r))))))

;;; ============================================================
;;; :args-schema（Malli）：函数体执行前校验，非法直接回给模型
;;; ============================================================

(def ^:private guarded-calls (atom 0))

(deftool guarded-book
  "订机票"
  [[city :string "城市"]
   [days :int "天数" :default 1]]
  {:args-schema [:map
                 [:city [:and :string [:re #"^[A-Za-z]+$"]]]
                 [:days [:and :int [:> 0] [:<= 30]]]]}
  (swap! guarded-calls inc)
  {:city city :days days})

(deftool guarded-deploy
  "部署"
  [[opts :object "选项"]]
  {:args-schema [:map
                 [:opts [:map
                         [:tags [:vector :string]]
                         [:replicas :int]]]]}
  opts)

(deftool guarded-page
  "翻页"
  [[page :int "页码" :minimum 1]]
  {:args-schema [:map [:page :int]]}
  (str page))

(deftest args-schema-compiles-metadata
  (let [md (meta #'guarded-book)]
    (testing "加载期编译出 validator / explainer，并保留原始 schema"
      (is (fn? (:tool/args-validator md)))
      (is (fn? (:tool/args-explainer md)))
      (is (m/validate (:tool/args-schema md) {:city "pek" :days 2})))
    (testing "带 :default 的参数以 keyword 形式记下（校验前补进去）"
      (is (= {:days 1} (:tool/defaults md))))
    (testing "未声明 :args-schema 的工具同样有运行时 schema（TS-02 单引擎），但不留作者 schema"
      (is (fn? (:tool/args-validator (meta #'needs-city))))
      (is (nil? (:tool/args-schema (meta #'needs-city)))))))

(deftest args-schema-rejects-before-body
  (testing "Malli 不通过 → 函数体不执行，错误带路径、期望与实际值"
    (reset! guarded-calls 0)
    (let [r (tool/invoke #'guarded-book {:city "123" :days 5})]
      (is (false? (:success r)))
      (is (zero? @guarded-calls))
      (is (re-find #"city: should match regex（实为 \"123\"）" (:error r)))
      (is (re-find #"参数校验失败（1 处）" (:error r)))
      (is (re-find #"args-schema" (:error r)))))
  (testing "模型给了数字字符串 → 边界强转成整数后通过，函数体拿到 3（1.0 契约）"
    (reset! guarded-calls 0)
      (let [r (tool/invoke #'guarded-book {:city "pek" :days "3"})]
        (is (:success r))
        (is (= 1 @guarded-calls))
        (is (= {:city "pek" :days 3} (read-string (:result r))))))
  (testing "强转不了的值 → 校验前即拒，报声明类型与实值"
    (reset! guarded-calls 0)
    (let [r (tool/invoke #'guarded-book {:city "pek" :days "3.5"})]
      (is (false? (:success r)))
      (is (zero? @guarded-calls))
      (is (re-find #"days: 应为整数（实为 \"3.5\"）" (:error r)))))
  (testing "缺必填参数"
    (is (re-find #"缺少必需参数: city"
                 (:error (tool/invoke #'guarded-book {:days 2})))))
  (testing "嵌套路径：`opts.tags[1]` 这种模型看得懂的写法"
    (let [r (tool/invoke #'guarded-deploy {:opts {:tags ["a" 1]
                                                  :replicas "2"}})]
      (is (false? (:success r)))
      (is (re-find #"opts\.tags\[1\]: should be a string（实为 1）" (:error r)))
      (is (re-find #"opts\.replicas: should be an integer（实为 \"2\"）" (:error r))))))

(deftest args-schema-passes-through-to-body
  (testing "合法参数正常执行"
    (reset! guarded-calls 0)
    (let [r (tool/invoke #'guarded-book {:city "pek" :days 7})]
      (is (:success r))
      (is (= 1 @guarded-calls))
      (is (= {:city "pek" :days 7} (read-string (:result r))))))
  (testing "带 :default 的参数省略时先补默认值再校验 → schema 里照常写必填即可"
    (let [r (tool/invoke #'guarded-book {:city "pek"})]
      (is (:success r))
      (is (= {:city "pek" :days 1} (read-string (:result r))))))
  (testing "显式 null 视同没给（取默认值）"
    (is (:success (tool/invoke #'guarded-book {:city "pek" :days nil})))))

(deftool guarded-ctx
  "带 context 的受校验工具"
  [[k :string "键"]]
  {:context true
   :args-schema [:map [:k [:re #"^ok"]]]}
  (str k "@" (:user-id ctx)))

(deftest args-schema-with-context-tool
  (testing ":context 工具同样先校验再进函数体"
    (is (false? (:success (tool/invoke #'guarded-ctx {:k "bad"} {:user-id "u"}))))
    (is (= "ok@u" (:result (tool/invoke #'guarded-ctx {:k "ok"} {:user-id "u"}))))))

(deftest args-schema-and-param-declarations-both-apply
  (testing "Malli 通过后仍跑参数声明里的 JSON Schema 约束（AND，不因加了 args-schema 而失效）"
    (let [r (tool/invoke #'guarded-page {:page 0})]
      (is (false? (:success r)))
      (is (re-find #"应 ≥ 1" (:error r)))
      (is (re-find #"参数 schema" (:error r)))))
  (testing "两套都通过才执行"
    (is (:success (tool/invoke #'guarded-page {:page 1})))))

;;; ============================================================
;;; TS-02 差分矩阵：旧 tool-args 判定 → Malli 单引擎判定
;;; ============================================================

(deftool matrix-tool
  "差分矩阵：覆盖 enum / 数值边界 / pattern / 长度 / 元素数 / 嵌套必填"
  [[mode :string "模式" :enum ["fast" "slow"]]
   [count :int "数量" :minimum 1 :maximum 10]
   [ratio :number "比率" :exclusive-minimum 0]
   [code :string "代码" :pattern "^[A-Z]{3}$" :min-length 3 :max-length 3]
   [labels :array "标签" :min-items 1 :max-items 3 :items {:type "string" :minLength 2}]
   [opts :object "选项" :properties {:depth {:type "integer"}} :required ["depth"]]
   [flag :boolean "开关" :default false]]
  {:mode mode :count count :ratio ratio :code code :labels labels :opts opts :flag flag})

(deftest single-engine-verdict-matrix
  (testing "全部合法 → 执行"
    (is (:success (tool/invoke #'matrix-tool
                               {:mode "fast" :count 3 :ratio 0.5 :code "ABC"
                                :labels ["ab"] :opts {:depth 1} :flag true}))))
  (testing "一次报全，带路径（与旧 tool-args 判定一致）"
    (let [err (:error (tool/invoke #'matrix-tool
                                   {:mode "medium" :count 11 :ratio 0 :code "abcd"
                                    :labels ["a" "bb" "cc" "dd"] :opts {}}))]
      (doseq [fragment ["mode: 应为枚举值之一"
                        "count: 应 ≤ 10"
                        "ratio: 应 > 0"
                        "code: 长度应 ≤ 3"
                        "labels: 元素数应 ≤ 3"
                        "缺少必需参数: opts.depth"]]
        (is (clojure.string/includes? err fragment) fragment))))
  (testing "缺必需参数"
    (let [err (:error (tool/invoke #'matrix-tool {}))]
      (is (re-find #"缺少必需参数: mode" err))
      (is (re-find #"缺少必需参数: count" err))))
  (testing "类型不符 → 报声明类型与实值"
    (let [{:keys [error]} (tool/invoke #'matrix-tool {:mode "fast" :count {:x 1}})]
      (is (re-find #"count: 应为整数（实为 \{\:x 1\}）" error))))
  (testing "强转失败只报边界错误（更精确），不与其它错误混报"
    (let [{:keys [error]} (tool/invoke #'matrix-tool {:mode "medium" :count "abc"})]
      (is (re-find #"count: 应为整数（实为 \"abc\"）" error))
      (is (not (re-find #"mode" error)))))
  (testing "强转后 body 拿干净值：数字字符串 / \"true\" / null 取默认 / 未知键保留"
    (let [{:keys [success result]} (tool/invoke
                                     #'matrix-tool
                                     {:mode "fast" :count "3" :flag "true" :ratio "0.5"
                                      :code "ABC" :labels ["ab"] :opts {:depth 1} :extra 1})]
      (is success)
      (is (= {:mode "fast" :count 3 :ratio 0.5 :code "ABC" :labels ["ab"]
              :opts {:depth 1} :flag true}
             (read-string result))))
    (let [{:keys [success result]} (tool/invoke
                                     #'matrix-tool
                                     {:mode "fast" :count 3 :ratio 0.5 :code "ABC"
                                      :labels ["ab"] :opts {:depth 1} :flag nil})]
      (is success)
      (is (false? (:flag (read-string result))))))
  (testing "嵌套也强转（TS-09，原 R-4 消失）：嵌套对象里的数字字符串转成声明类型"
    (let [{:keys [success result error]} (tool/invoke
                                           #'matrix-tool
                                           {:mode "fast" :count 3 :ratio 0.5 :code "ABC"
                                            :labels ["ab"] :opts {:depth "1"} :flag true})]
      (is success error)
      (is (= {:depth 1} (:opts (read-string result))))))
  (testing "嵌套强转失败同样只报强转失败（与顶层同一条规则）"
    (let [{:keys [success error]} (tool/invoke
                                    #'matrix-tool
                                    {:mode "medium" :count 3 :code "ABC"
                                     :labels ["ab"] :opts {:depth "1.5"} :flag true})]
      (is (false? success))
      (is (re-find #"opts\.depth: 应为整数（实为 \"1\.5\"）" error))
      (is (not (re-find #"mode|ratio" error))))))

;;; ============================================================
;;; 2026-12-13：嵌套字符串键、超大整数不抛
;;; ============================================================

(deftool nested-city
  "嵌套对象参数"
  [[o :object "对象" :properties {:city {:type "string"}} :required ["city"]]
   [n :int "次数"]]
  (pr-str {:o o :n n}))

(deftest nested-string-keys-are-normalized
  (testing "直接调用方给嵌套字符串键（没经过 provider 的 keyword 化）⇒ 照样过，工具体拿到 keyword 键"
    (let [r (tool/invoke #'nested-city {:o {"city" "pek"} :n 1})]
      (is (:success r) (:error r))
      (is (= {:o {:city "pek"} :n 1} (read-string (:result r)))))))

(deftest huge-int-does-not-escape-invoke
  (testing "超出 64 位的整数 ⇒ 参数校验失败，⛔ 抛 IllegalArgumentException"
    (doseq [v [(.pow (biginteger 2) 70) "99999999999999999999"]]
      (let [r (tool/invoke #'nested-city {:o {:city "x"} :n v})]
        (is (false? (:success r)))
        (is (re-find #"n: 超出 64 位整数范围" (:error r)) (pr-str v)))))
  (testing "浮点 1e20：超过 2^53 的浮点不收（解码时可能已丢精度），同样不抛"
    (let [r (tool/invoke #'nested-city {:o {:city "x"} :n 1e20})]
      (is (false? (:success r)))
      (is (re-find #"n: 超出可精确表示的整数范围" (:error r))))))

;;; ============================================================
;;; TS-09～TS-13：嵌套强转、:problems、按类型可扩展
;;; ============================================================

(deftool nested-coerce
  "嵌套强转"
  [[ids :array "编号" :items {:type "integer"}]
   [o :object "选项" :properties {:on {:type "boolean"} :w {:type "number"}} :required ["on"]]]
  (pr-str {:ids ids :o o}))

(deftest nested-values-reach-body-coerced
  (let [{:keys [valid args]} (tool/validate-args #'nested-coerce {:ids ["3" 4.0 "1e2"] :o {"on" "true" :w "2.5"}})]
    (is valid)
    (is (= {:ids [3 4 100] :o {:on true :w 2.5}} args))
    (is (every? #(instance? Long %) (:ids args))))
  (is (= {:ids [3] :o {:on false}}
         (read-string (:result (tool/invoke #'nested-coerce {:ids ["3"] :o {:on "false"}}))))))

(deftest invoke-failure-carries-problems
  (let [args {:mode "medium" :count 11 :ratio 0 :code "abcd" :labels ["a" "bb" "cc" "dd"] :opts {}}
        r (tool/invoke #'matrix-tool args)
        {:keys [errors problems]} (tool/validate-args #'matrix-tool args)]
    (is (false? (:success r)))
    (is (= problems (:problems r)))
    (is (= #{::tool/constraint ::tool/missing-key} (set (map :type problems))))
    (testing ":errors 行由 :problems 派生、一一对应；错误文本照旧"
      (is (= errors (mapv ts/problem->line problems)))
      (is (str/includes? (:error r) (str "参数校验失败（" (count problems) " 处）"))))
    (testing "成功时没有 :problems"
      (is (not (contains? (tool/invoke #'needs-city {:city "x"}) :problems))))))

(deftest input-examples-throw-invalid-tool-args
  (let [t (try (tool/tool-meta :bad-ex "x" '[[n :int "n" :minimum 1]] nil nil {:input-examples [{:n 0}]})
               nil
               (catch clojure.lang.ExceptionInfo e e))
        d (ex-data t)]
    (is (= :im.ttalk.agent/invalid-tool-args (:type d)))
    (is (= "bad-ex" (:tool d)))
    (is (= ["n: 应 ≥ 1（实为 0）"] (:errors d)))
    (is (= [::tool/constraint] (mapv :type (:problems d))))))

;; TS-13：宿主为自定义声明类型注册 decoder（测试里注册 :uuid）
(defmethod ts/decode-tool-value :uuid [_ v]
  (or (when (string? v) (parse-uuid v)) v))

(deftool find-by-id
  "按编号查"
  [[id :uuid "编号"]]
  (str (class id)))

(deftest custom-type-decoder
  (let [u "123e4567-e89b-12d3-a456-426614174000"]
    (testing "注册了 decoder 的自定义类型：字符串被转成 java.util.UUID"
      (is (= (parse-uuid u) (:id (:args (tool/validate-args #'find-by-id {:id u})))))
      (is (= "class java.util.UUID" (:result (tool/invoke #'find-by-id {:id u})))))
    (testing "转不了就原样留着（自定义类型不猜校验，运行时 schema 是 :any）"
      (is (= "not-a-uuid" (:id (:args (tool/validate-args #'find-by-id {:id "not-a-uuid"}))))))
    (testing "wire 侧类型按现有映射（未知类型发 string），不在本轮扩展"
      (is (= "string" (get-in (tool/get-schema #'find-by-id) [:input_schema :properties :id :type]))))))
