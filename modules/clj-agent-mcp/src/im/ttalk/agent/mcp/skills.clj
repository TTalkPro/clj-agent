(ns im.ttalk.agent.mcp.skills
  "Skills 扩展（`io.modelcontextprotocol/skills`，SEP-2640）的**纯数据**那一半：
   skill 的规范化、`SKILL.md` 的 frontmatter、清单项、`skills/*` 与目录读取的结果、
   以及宿主侧必须做的校验（digest / size / frontmatter / 清单外文件 / 上限）。

   零 I/O、不认识 server 也不认识 client —— 两侧都 require 它：
   `mcp.server` 用它回答 `skills/list` / `skills/get` / `resources/directory/read`，
   并让 skill 文件走标准的 `resources/read`；`mcp.client` 用它核对读回来的字节。
   手写 web 端点（不走 `server/handle-message`）的宿主也可以只用这个命名空间。

   ## 规范要点（`ext-skills` 仓库 `specification/beta/skills.mdx` 为准，SEP 是历史稿）

   - skill 是一棵文件：`skill://<skill-path>/SKILL.md` 加若干附属文件；`<skill-path>`
     的**最后一段必须等于** frontmatter 的 `name`。
   - `SKILL.md` 必须以 YAML frontmatter 开头，至少有 `name` 与 `description`。
   - 清单项 `{uri, frontmatter, resources}`：`resources` 要么是**完整**的文件表
     （每个文件恰好一次，**含 `SKILL.md` 自己**，每项 `{uri, digest, size}`），
     要么是字符串 `\"dynamic\"`（发布不了稳定摘要时）。
   - `digest` = `sha256:` + 64 位小写十六进制，`size` = 同一份原始字节的长度。
   - 目录是 `inode/directory` 资源，URI 不带尾斜杠；`resources/directory/read` 只列直接子项。
   - 上限：每个 skill 512 个文件、合计 16 MiB。

   ## frontmatter 的 YAML

   本模块不带 YAML 依赖。**写**的时候把值写成 JSON（YAML 1.2 是 JSON 的超集，
   双引号字符串 / 流式 map / 流式 list 都是合法 YAML），所以我们产出的 `SKILL.md`
   任何 YAML 解析器都读得回来。**读**别人的 `SKILL.md` 用内置的子集解析器
   （顶层与嵌套的 `key: value`、块 list、`|` / `>` 块标量、引号标量、JSON 流式值）；
   子集之外的写法**抛异常而不是猜**。要完整 YAML 就给 `:parse-yaml`
   （`(fn [yaml-text] map)`）换成真解析器。"
  (:require [cheshire.core :as json]
            [clojure.string :as str])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.util Base64)))

(set! *warn-on-reflection* true)

;;; ============================================================
;;; 常量
;;; ============================================================

(def extension-id
  "扩展 id（`capabilities.extensions` 的键）。**斜杠**。"
  "io.modelcontextprotocol/skills")

(def meta-prefix
  "扩展定义的 `_meta` 键前缀。**点**，别和扩展 id 的斜杠搞混。"
  "io.modelcontextprotocol.skills/")

(def skill-file "SKILL.md")
(def directory-mime "inode/directory")
(def dynamic "`resources` 发布不了稳定摘要时的取值。" "dynamic")

(def max-files "每个 skill 的文件数上限（含 SKILL.md）。" 512)
(def max-bytes "每个 skill 的总字节上限（16 MiB，按 `size` 求和）。" 16777216)

(def method-list "skills/list")
(def method-get "skills/get")
(def method-directory-read "resources/directory/read")

;;; ============================================================
;;; 异常
;;; ============================================================

(defn- invalid!
  "定义 / 装配期错误：当场抛，带上够定位的数据。"
  [message data]
  (throw (ex-info message (assoc data :type ::invalid-skill))))

(defn verification-failure
  "宿主侧校验失败（digest / size / frontmatter / 清单外文件 / 超限 / 坏清单项）。
   **不是协议错误**：规范把它们留在宿主内部，等价于「这份内容不能用」。"
  [reason message data]
  (ex-info message (assoc data :type ::verification-failed :reason reason)))

(defn verification-failed?
  [e]
  (= ::verification-failed (:type (ex-data e))))

;;; ============================================================
;;; 名字与路径
;;; ============================================================

(def ^:private name-re
  ;; Agent Skills 的命名规则：小写字母 / 数字 / 连字符，不以连字符起止，不连着两个连字符
  #"[a-z0-9]+(?:-[a-z0-9]+)*")

(defn valid-name?
  "名字合不合 Agent Skills 的命名规则（≤ 64 字符）。"
  [s]
  (boolean (and (string? s) (<= (count s) 64) (re-matches name-re s))))

(defn- clean-segments
  "相对路径 → 段表。空段 / `.` / `..` / 反斜杠 / 前导斜杠一律拒绝（不替调用方『修』路径）。"
  [^String path what]
  (let [segs (str/split (str path) #"/" -1)]
    (when (or (str/blank? path)
              (some #(or (str/blank? %) (= "." %) (= ".." %) (str/includes? % "\\")) segs))
      (invalid! (str what " 不是一个干净的相对路径") {:path path}))
    segs))

;;; ============================================================
;;; 字节与摘要
;;; ============================================================

(defn utf8-bytes ^bytes [^String s] (.getBytes s StandardCharsets/UTF_8))

(defn sha256-digest
  "原始字节 → `sha256:<64 位小写 hex>`。"
  ^String [^bytes b]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") b)
        sb (StringBuilder. "sha256:")]
    (doseq [x d] (.append sb (format "%02x" (bit-and (int x) 0xff))))
    (str sb)))

(defn- ->bytes
  "文件内容 → 原始字节。字符串按 UTF-8；byte[] 原样。"
  ^bytes [content what]
  (cond (string? content) (utf8-bytes content)
        (bytes? content) content
        :else (invalid! (str what " 的内容必须是字符串或 byte[]") {:content-type (some-> content class str)})))

(def ^:private mime-by-ext
  {"md" "text/markdown" "markdown" "text/markdown" "txt" "text/plain"
   "json" "application/json" "yaml" "application/yaml" "yml" "application/yaml"
   "html" "text/html" "csv" "text/csv" "xml" "application/xml"
   "py" "text/x-python" "sh" "application/x-sh" "js" "text/javascript"
   "png" "image/png" "jpg" "image/jpeg" "jpeg" "image/jpeg" "gif" "image/gif"
   "svg" "image/svg+xml" "pdf" "application/pdf"})

(defn- guess-mime [^String path text?]
  (let [i (.lastIndexOf path ".")
        ext (when (pos? i) (str/lower-case (subs path (inc i))))]
    (or (get mime-by-ext ext)
        (if text? "text/plain" "application/octet-stream"))))

;;; ============================================================
;;; frontmatter：写
;;; ============================================================

(defn- yaml-key ^String [k]
  (let [s (if (keyword? k) (name k) (str k))]
    ;; 普通的键原样写；带特殊字符的键写成 JSON 字符串（同样是合法 YAML）
    (if (re-matches #"[A-Za-z0-9_][A-Za-z0-9_.-]*" s) s (json/generate-string s))))

(defn emit-frontmatter
  "frontmatter map → `---\\n…\\n---\\n`。值一律写成 JSON（合法的 YAML 流式写法）。
   `name` 与 `description` 排最前，其余保持传入顺序。"
  ^String [fm]
  (let [ks (concat (filter #(contains? fm %) ["name" "description"])
                   (remove #{"name" "description"} (keys fm)))]
    (str "---\n"
         (str/join (map (fn [k] (str (yaml-key k) ": " (json/generate-string (get fm k)) "\n")) ks))
         "---\n")))

;;; ============================================================
;;; frontmatter：读（YAML 子集）
;;; ============================================================

(defn split-frontmatter
  "`SKILL.md` 全文 → `[yaml 正文]`；不以 frontmatter 开头 ⇒ nil。
   开头允许 BOM；分隔行是单独一行的 `---`（行尾空白不计）。"
  [^String text]
  (let [text (if (and (pos? (count text)) (= 0xFEFF (int (.charAt text 0)))) (subs text 1) text)
        lines (str/split text #"\r?\n" -1)]
    (when (and (seq lines) (= "---" (str/trimr (first lines))))
      (let [end (first (keep-indexed (fn [i l] (when (and (pos? i) (#{"---" "..."} (str/trimr l))) i)) lines))]
        (when end
          [(str/join "\n" (subvec lines 1 end))
           (str/join "\n" (subvec lines (inc end)))])))))

(defn- unparsed! [message line]
  (throw (ex-info (str "frontmatter 超出内置 YAML 子集：" message)
                  {:type ::frontmatter-unparsed :line line})))

(defn- indent-of ^long [^String l]
  (loop [i 0] (if (and (< i (count l)) (= \space (.charAt l i))) (recur (inc i)) i)))

(defn- blank-or-comment? [^String l]
  (let [t (str/trim l)] (or (empty? t) (str/starts-with? t "#"))))

(defn- strip-comment
  "去掉普通标量后面的 ` # 注释`（`#` 前必须有空白）。"
  ^String [^String s]
  (str/trimr (first (str/split s #"\s+#" 2))))

(defn- scalar
  "行内标量 → 值。引号 / 流式值走 JSON；普通标量认 true / false / null / 数字，其余是字符串。"
  [^String raw line]
  (let [s (str/trim raw)]
    (cond
      (empty? s) nil
      (= \" (.charAt s 0))
      (try (let [v (json/parse-string s)] (if (string? v) v (unparsed! "双引号标量后面有多余内容" line)))
           (catch com.fasterxml.jackson.core.JsonProcessingException _
             (unparsed! "双引号标量里有 JSON 不认识的转义" line)))
      (= \' (.charAt s 0))
      (if (and (> (count s) 1) (= \' (.charAt s (dec (count s)))))
        (str/replace (subs s 1 (dec (count s))) "''" "'")
        (unparsed! "单引号标量没有收尾" line))
      (#{\[ \{} (.charAt s 0))
      (try (json/parse-string s)
           (catch com.fasterxml.jackson.core.JsonProcessingException _
             (unparsed! "流式 list / map 不是 JSON 写法" line)))
      (#{\& \* \! \% \@ \`} (.charAt s 0)) (unparsed! "锚点 / 别名 / 标签" line)
      :else
      (let [t (strip-comment s)]
        (cond
          (#{"true" "True" "TRUE"} t) true
          (#{"false" "False" "FALSE"} t) false
          (#{"null" "Null" "NULL" "~"} t) nil
          (re-matches #"[-+]?(?:0|[1-9][0-9]*)" t) (try (Long/parseLong t) (catch NumberFormatException _ t))
          (re-matches #"[-+]?(?:[0-9]+\.[0-9]*|\.[0-9]+)(?:[eE][-+]?[0-9]+)?" t) (Double/parseDouble t)
          :else t)))))

(defn- block-scalar
  "`|` / `>` 块标量：吃掉比 `indent` 缩进更深的行。→ [值 剩下的行]。"
  [header lines indent line]
  (let [[_ style chomp] (re-matches #"([|>])([-+]?)\s*(?:#.*)?" header)
        _ (when-not style (unparsed! "块标量的缩进指示符" line))
        body (take-while #(or (str/blank? %) (> (indent-of %) indent)) lines)
        rest-lines (drop (count body) lines)
        used (remove str/blank? body)
        base (if (seq used) (apply min (map indent-of used)) 0)
        cut (mapv #(if (str/blank? %) "" (subs % (min base (count %)))) body)
        ;; 末尾的空行由 chomp 决定
        trimmed (vec (reverse (drop-while empty? (reverse cut))))
        text (if (= "|" style)
               (str/join "\n" trimmed)
               ;; 折叠：相邻非空行用空格接；空行变成换行
               (->> (partition-by empty? trimmed)
                    (map (fn [grp] (if (empty? (first grp))
                                     (apply str (repeat (count grp) "\n"))
                                     (str/join " " grp))))
                    (reduce (fn [acc part]
                              (cond (empty? acc) part
                                    (str/starts-with? part "\n") (str acc (subs part 1) "\n")
                                    (str/ends-with? acc "\n") (str acc part)
                                    :else (str acc " " part)))
                            "")))]
    [(case chomp
       "-" text
       "+" (str text (apply str (repeat (inc (- (count cut) (count trimmed))) "\n")))
       (if (empty? text) "" (str text "\n")))
     rest-lines]))

(declare parse-block)

(defn- parse-list
  "块 list：每项以 `- ` 起头、缩进恰为 `indent`。→ [vector 剩下的行]。"
  [lines indent line]
  (loop [lines lines out [] n line]
    (let [lines (drop-while blank-or-comment? lines)
          l (first lines)]
      (if (and l (= indent (indent-of l)) (re-find #"^\s*-(\s|$)" l))
        (let [item (str/replace-first (subs l indent) #"^-\s*" "")]
          (cond
            (empty? item) (unparsed! "list 项里的嵌套块" n)
            (re-matches #"[A-Za-z0-9_\"'][^:]*:\s.*|[A-Za-z0-9_\"'][^:]*:" item)
            (unparsed! "list 项里的 map" n)
            :else (recur (rest lines) (conj out (scalar item n)) (inc n))))
        [out lines]))))

(defn- parse-block
  "一层 map：缩进恰为 `indent` 的 `key: value` 行。→ [map 剩下的行]。保持键的书写顺序。"
  [lines indent line]
  (loop [lines lines out (array-map) n line]
    (let [lines (drop-while blank-or-comment? lines)
          l (first lines)]
      (cond
        (or (nil? l) (< (indent-of l) indent)) [out lines]
        (> (indent-of l) indent) (unparsed! "缩进对不上" n)
        :else
        (let [body (subs l indent)
              [_ k v] (or (re-matches #"(\"(?:[^\"\\]|\\.)*\"|'[^']*'|[^\s:#\[\]{},&*!|>'\"%@`-][^:]*?)\s*:(?:\s+(.*)|\s*)" body)
                          (unparsed! (str "不是 `key: value`:" (str/trim body)) n))
              k (let [k (str/trim k)]
                  (cond (str/starts-with? k "\"") (json/parse-string k)
                        (str/starts-with? k "'") (str/replace (subs k 1 (dec (count k))) "''" "'")
                        :else k))
              v (str/trim (or v ""))
              more (rest lines)]
          (cond
            (contains? out k) (unparsed! (str "重复的键 " k) n)

            (re-matches #"[|>].*" v)
            (let [[text rest-lines] (block-scalar v more indent n)]
              (recur rest-lines (assoc out k text) (inc n)))

            (or (empty? v) (str/starts-with? v "#"))
            (let [more* (drop-while blank-or-comment? more)
                  nxt (first more*)]
              (cond
                ;; 没有更深的内容 ⇒ null
                (or (nil? nxt) (< (indent-of nxt) indent)
                    (and (= (indent-of nxt) indent) (not (re-find #"^\s*-(\s|$)" nxt))))
                (recur more (assoc out k nil) (inc n))
                ;; 块 list（YAML 允许 list 与键同缩进）
                (re-find #"^\s*-(\s|$)" nxt)
                (let [[xs rest-lines] (parse-list more* (indent-of nxt) (inc n))]
                  (recur rest-lines (assoc out k xs) (inc n)))
                :else
                (let [[m rest-lines] (parse-block more* (indent-of nxt) (inc n))]
                  (recur rest-lines (assoc out k m) (inc n)))))

            :else (recur more (assoc out k (scalar v n)) (inc n))))))))

(defn parse-yaml
  "内置的 YAML **子集**解析器（见 ns 头注）：顶层必须是 map。子集之外 ⇒ 抛 `::frontmatter-unparsed`。"
  [^String yaml]
  (let [lines (str/split (str yaml) #"\r?\n" -1)
        [m rest-lines] (parse-block lines 0 1)]
    (when (seq (remove blank-or-comment? rest-lines))
      (unparsed! "顶层不是一张 map" nil))
    m))

(defn parse-frontmatter
  "`SKILL.md` 全文 → frontmatter map（字符串键）；不以 frontmatter 开头 ⇒ nil。
   opts：`:parse-yaml`（缺省内置子集解析器）。"
  ([text] (parse-frontmatter text nil))
  ([text {yaml-fn :parse-yaml}]
   (when-let [[yaml _] (split-frontmatter text)]
     (let [m ((or yaml-fn parse-yaml) yaml)]
       (when-not (map? m)
         (throw (ex-info "frontmatter 不是一张 map" {:type ::frontmatter-unparsed})))
       ;; 统一成字符串键，与 wire 上的 JSON 对象同形
       (into (array-map) (map (fn [[k v]] [(if (keyword? k) (name k) (str k)) v])) m)))))

;;; ============================================================
;;; skill 的规范化
;;; ============================================================

(defn skill-uri
  "`<skill-path>` 与文件相对路径 → URI。scheme 缺省 `skill`。"
  ([skill-path] (skill-uri skill-path skill-file))
  ([skill-path rel] (skill-uri "skill" skill-path rel))
  ([scheme skill-path rel] (str scheme "://" skill-path (when (seq rel) (str "/" rel)))))

(defn skill-root
  "`SKILL.md` 的 URI → skill 根（去掉 `/SKILL.md`）；不是 `SKILL.md` 的 URI ⇒ nil。"
  [uri]
  (when (and (string? uri) (str/ends-with? uri (str "/" skill-file)))
    (subs uri 0 (- (count uri) (inc (count skill-file))))))

(defn resolve-reference
  "`SKILL.md` 里的相对引用 → 绝对 URI（相对 skill 根解析）。"
  [skill-md-uri rel]
  (when-let [root (skill-root skill-md-uri)]
    (str root "/" (str/join "/" (clean-segments rel "引用")))))

(defn- stringify-keys
  "frontmatter 在 wire 上是 JSON 对象：键一律字符串（嵌套也是），顺序保持。"
  [v]
  (cond (map? v) (into (array-map) (map (fn [[k x]] [(if (keyword? k) (name k) (str k)) (stringify-keys x)])) v)
        (sequential? v) (mapv stringify-keys v)
        :else v))

(defn skill
  "skill 定义 → 规范化的 skill 值（装配期校验都在这里；不合规 ⇒ 抛）。

   两种给法：
   - **结构化**：`{:name :description :body}`（+ 可选 `:frontmatter` 额外字段）——
     `SKILL.md` 由我们拼：frontmatter + 空行 + `:body`；
   - **现成文件**：`{:skill-md \"---\\nname: …\"}` —— 原样发，frontmatter 从文本里解析
     （或用 `:frontmatter` 直接给，省掉解析）。

   其余键：
   - `:path`      `<skill-path>`，可多段（`acme/billing/refunds`）；缺省 = name。最后一段必须等于 name
   - `:scheme`    URI scheme，缺省 `skill`
   - `:files`     附属文件 `{\"references/GUIDE.md\" 内容}`；内容是字符串 / byte[]，
                  或 `{:content … :mimeType …}`
   - `:dynamic?`  发布不了稳定摘要 ⇒ 清单里 `resources` 写 `\"dynamic\"`
   - `:_meta`     清单项的 `_meta`（扩展定义的键用 `meta-prefix`）
   - `:allow-oversize?` 超过 512 文件 / 16 MiB 也放行（规范是 SHOULD NOT）

   opts：`:parse-yaml`。"
  ([definition] (skill definition nil))
  ([{:keys [path scheme description body skill-md files dynamic? allow-oversize?] :as d} opts]
   (let [given-fm (some-> (:frontmatter d) stringify-keys)
         fm (if skill-md
              (or given-fm
                  (parse-frontmatter skill-md opts)
                  (invalid! "SKILL.md 必须以 YAML frontmatter 开头" {:name (:name d)}))
              (merge (array-map "name" (:name d) "description" description)
                     (dissoc given-fm "name" "description")))
         nm (get fm "name")
         desc (get fm "description")
         _ (when-not (valid-name? nm)
             (invalid! "skill 的 name 不合 Agent Skills 命名规则（小写字母 / 数字 / 连字符，≤ 64）" {:name nm}))
         _ (when-not (and (string? desc) (not (str/blank? desc)))
             (invalid! "skill 必须有非空的 description" {:name nm}))
         _ (when (and skill-md (:name d) (not= nm (:name d)))
             (invalid! ":name 与 SKILL.md frontmatter 的 name 不一致" {:name (:name d) :frontmatter-name nm}))
         path (or path nm)
         segs (clean-segments path "skill 路径")
         _ (when-not (= nm (last segs))
             (invalid! "skill 路径的最后一段必须等于 name" {:path path :name nm}))
         scheme (or scheme "skill")
         root (skill-uri scheme path nil)
         md (or skill-md (str (emit-frontmatter fm) "\n" (str body)))
         file (fn [rel content]
                (let [spec (if (and (map? content) (contains? content :content)) content {:content content})
                      raw (:content spec)
                      b (->bytes raw rel)]
                  {:uri (str root "/" rel) :rel rel :bytes b :text? (string? raw)
                   :mimeType (or (:mimeType spec) (guess-mime rel (string? raw)))
                   :digest (sha256-digest b) :size (alength b)}))
         extra (mapv (fn [[rel content]]
                       (let [rel (str/join "/" (clean-segments (str rel) "附属文件路径"))]
                         (when (= rel skill-file) (invalid! "SKILL.md 不放在 :files 里" {:name nm}))
                         (file rel content)))
                     (sort-by (comp str key) files))
         all (into [(assoc (file skill-file md) :mimeType "text/markdown")] extra)]
     (when-not (apply distinct? (map :uri all))
       (invalid! "附属文件路径重复" {:name nm}))
     (when (and (not allow-oversize?)
                (or (> (count all) (long max-files)) (> (long (reduce + 0 (map :size all))) (long max-bytes))))
       (invalid! "skill 超过规范上限（512 个文件 / 16 MiB）" {:name nm :files (count all)
                                                              :bytes (reduce + 0 (map :size all))}))
     {:name nm :path path :root root :uri (str root "/" skill-file)
      :frontmatter fm :files all :dynamic? (boolean dynamic?) :_meta (:_meta d)})))

(defn catalog
  "一组定义（或已规范化的 skill）→ 规范化的目录；URI 撞了 ⇒ 抛。保持传入顺序。"
  ([definitions] (catalog definitions nil))
  ([definitions opts]
   (let [skills (mapv #(if (and (map? %) (:root %) (:files %)) % (skill % opts)) definitions)]
     (when (and (seq skills) (not (apply distinct? (map :uri skills))))
       (invalid! "两个 skill 用了同一个 URI" {:uris (mapv :uri skills)}))
     skills)))

;;; ============================================================
;;; wire：清单项与各方法的结果
;;; ============================================================

(def ^:private no-cache {"ttlMs" 0 "cacheScope" "private"})

(defn entry
  "规范化的 skill → 清单项 `{uri, frontmatter, resources}`。"
  [sk]
  (cond-> {"uri" (:uri sk)
           "frontmatter" (:frontmatter sk)
           "resources" (if (:dynamic? sk)
                         dynamic
                         (mapv (fn [f] {"uri" (:uri f) "digest" (:digest f) "size" (:size f)}) (:files sk)))}
    (:_meta sk) (assoc "_meta" (:_meta sk))))

(defn find-skill
  "按 `SKILL.md` 的 URI 找 skill；没有 ⇒ nil。"
  [skills uri]
  (first (filter #(= uri (:uri %)) skills)))

(defn list-result
  "`skills/list` 的结果。清单项是原子的（一个 skill 的 `resources` 不跨页）。
   opts：`:cursor`（上一页给的）`:page-size`（缺省 100）。cursor 认不出 ⇒ nil（调用方回 `-32602`）。
   缺省带「不缓存」的 `ttlMs` / `cacheScope`（规范必填）；modern 的 cache hint 会覆盖它。"
  ([skills] (list-result skills nil))
  ([skills {:keys [cursor page-size] :or {page-size 100}}]
   (let [skills (vec skills)
         offset (cond (nil? cursor) 0
                      (and (string? cursor) (re-matches #"[0-9]{1,9}" cursor)) (Long/parseLong cursor)
                      :else -1)]
     (when (<= 0 offset (count skills))
       (let [end (min (count skills) (+ offset (long page-size)))]
         (cond-> (assoc no-cache "skills" (mapv entry (subvec skills offset end)))
           (< end (count skills)) (assoc "nextCursor" (str end))))))))

(defn get-result
  "`skills/get` 的结果；这个 URI 上没有 skill ⇒ nil（调用方回 `-32602`）。"
  [skills uri]
  (when-let [sk (find-skill skills uri)]
    (assoc no-cache "skill" (entry sk))))

(defn- all-files [skills] (mapcat :files skills))

(defn resources
  "skill 文件作为标准 `Resource`（给 `resources/list` 用）：每个文件一项。"
  [skills]
  (mapv (fn [sk f]
          (cond-> {"uri" (:uri f) "name" (if (= skill-file (:rel f)) (:name sk) (:rel f)) "mimeType" (:mimeType f)}
            (= skill-file (:rel f)) (assoc "description" (get (:frontmatter sk) "description"))))
        (mapcat #(repeat (count (:files %)) %) skills)
        (all-files skills)))

(defn read-result
  "`resources/read` 的结果（skill 文件）；不认识的 URI ⇒ nil。文本给 `text`，二进制给 base64 的 `blob`。"
  [skills uri]
  (when-let [f (first (filter #(= uri (:uri %)) (all-files skills)))]
    {"contents" [(if (:text? f)
                   {"uri" uri "mimeType" (:mimeType f) "text" (String. ^bytes (:bytes f) StandardCharsets/UTF_8)}
                   {"uri" uri "mimeType" (:mimeType f) "blob" (.encodeToString (Base64/getEncoder) ^bytes (:bytes f))})]}))

(defn- last-segment [^String uri] (subs uri (inc (.lastIndexOf uri "/"))))

(defn directory-result
  "`resources/directory/read` 的结果：只列**直接**子项（文件与子目录），不递归。
   URI 不存在或不是目录 ⇒ nil（调用方回 `-32602`）。目录 = 任何文件 URI 的真前缀路径，不带尾斜杠。"
  [skills uri]
  (when (and (string? uri) (not (str/ends-with? uri "/")))
    (let [prefix (str uri "/")
          under (filter #(str/starts-with? (:uri %) prefix) (all-files skills))]
      (when (seq under)
        (let [children (reduce (fn [acc f]
                                 (let [tail (subs (:uri f) (count prefix))
                                       i (.indexOf ^String tail "/")]
                                   (if (neg? i)
                                     (assoc acc (:uri f) {"uri" (:uri f) "name" tail "mimeType" (:mimeType f)})
                                     (let [dir (str prefix (subs tail 0 i))]
                                       (assoc acc dir {"uri" dir "name" (last-segment dir) "mimeType" directory-mime})))))
                               (sorted-map) under)]
          (assoc no-cache "resources" (vec (vals children))))))))

(defn file-uri?
  "这个 URI 是不是目录里某个 skill 的文件。"
  [skills uri]
  (boolean (some #(= uri (:uri %)) (all-files skills))))

(defn extension-settings
  "对外声明的扩展设置。我们对所有目录都答得了 `resources/directory/read`。"
  []
  {"directoryRead" true})

;;; ============================================================
;;; 宿主侧校验
;;; ============================================================

(defn validate-entry
  "清单项的形状校验：过了原样返回，不过 ⇒ 抛校验失败（规范：这样的项宿主 MUST NOT 加载）。"
  [e]
  (let [uri (get e "uri")
        fm (get e "frontmatter")
        rs (get e "resources")
        bad (fn [reason message] (throw (verification-failure reason message {:uri uri})))]
    (when-not (and (string? uri) (skill-root uri)) (bad :bad-entry "清单项的 uri 不是 SKILL.md 的 URI"))
    (when-not (and (map? fm) (string? (get fm "name")) (string? (get fm "description")))
      (bad :bad-entry "清单项的 frontmatter 缺 name / description"))
    (when-not (= (get fm "name") (last-segment (skill-root uri)))
      (bad :bad-entry "skill 路径的最后一段与 frontmatter 的 name 不一致"))
    (cond
      (= dynamic rs) e
      (not (sequential? rs)) (bad :bad-entry "清单项没有 resources（数组或 \"dynamic\"）")
      :else
      (let [root (str (skill-root uri) "/")]
        (doseq [r rs]
          (when-not (and (map? r) (string? (get r "uri")) (integer? (get r "size")) (not (neg? (long (get r "size"))))
                         (string? (get r "digest")) (re-matches #"sha256:[0-9a-f]{64}" (get r "digest")))
            (bad :bad-entry "resources 的项必须是 {uri, digest sha256:<64 hex>, size}"))
          (when-not (str/starts-with? (get r "uri") root)
            (bad :bad-entry "resources 里有 skill 目录之外的文件")))
        (when-not (apply distinct? (map #(get % "uri") rs)) (bad :bad-entry "resources 里同一个文件出现了两次"))
        (when-not (some #(= uri (get % "uri")) rs) (bad :bad-entry "resources 里没有 SKILL.md 自己"))
        e))))

(defn dynamic? [e] (= dynamic (get e "resources")))

(defn check-limits
  "上限：宿主必须支持到 512 个文件 / 16 MiB，超过的可以拒。opts `:max-files` / `:max-bytes` 放宽。
   `\"dynamic\"` 的项没有清单可量，这里不拦（读的时候按实际取回的字节算）。"
  ([e] (check-limits e nil))
  ([e {limit-files :max-files limit-bytes :max-bytes}]
   (when-not (dynamic? e)
     (let [rs (get e "resources")
           total (reduce + 0 (map #(long (get % "size")) rs))]
       (when (> (count rs) (long (or limit-files max-files)))
         (throw (verification-failure :too-many-files "skill 的文件数超过上限" {:uri (get e "uri") :files (count rs)})))
       (when (> (long total) (long (or limit-bytes max-bytes)))
         (throw (verification-failure :too-large "skill 的总大小超过上限" {:uri (get e "uri") :bytes total})))))
   e))

(defn content-bytes
  "`resources/read` 结果里的一块 content → 原始字节（`text` 按 UTF-8，`blob` 解 base64）。"
  ^bytes [content]
  (cond (string? (get content "text")) (utf8-bytes (get content "text"))
        (string? (get content "blob")) (.decode (Base64/getDecoder) ^String (get content "blob"))
        :else (throw (verification-failure :no-content "resources/read 的结果里没有 text / blob" {:uri (get content "uri")}))))

(defn verify-file
  "核对读回来的字节：URI 必须在清单里，`size` 与 `digest` 都要对上。对上返回字节，否则抛。
   `\"dynamic\"` 的项无从核对：只确认 URI 在 skill 目录之内。"
  ^bytes [e uri ^bytes b]
  (if (dynamic? e)
    (if (str/starts-with? (str uri) (str (skill-root (get e "uri")) "/"))
      b
      (throw (verification-failure :unlisted-file "这个文件不在 skill 的目录里" {:uri uri})))
    (let [r (first (filter #(= uri (get % "uri")) (get e "resources")))]
      (cond
        (nil? r) (throw (verification-failure :unlisted-file "这个文件不在清单里" {:uri uri}))
        (not= (long (get r "size")) (alength b))
        (throw (verification-failure :size-mismatch "字节数与清单不一致" {:uri uri :expected (get r "size") :actual (alength b)}))
        (not= (get r "digest") (sha256-digest b))
        (throw (verification-failure :digest-mismatch "SHA-256 与清单不一致" {:uri uri}))
        :else b))))

(defn- comparable
  "frontmatter 逐字段比较用的规范形：键统一成字符串，list 统一成 vector，整数统一成 long。"
  [v]
  (cond (map? v) (into {} (map (fn [[k x]] [(if (keyword? k) (name k) (str k)) (comparable x)])) v)
        (sequential? v) (mapv comparable v)
        (integer? v) (long v)
        :else v))

(defn verify-frontmatter
  "取回的 `SKILL.md` 的 frontmatter 必须与清单项的 `frontmatter` **逐字段相等**，否则抛。
   解析不了（超出内置子集、又没给 `:parse-yaml`）同样按校验失败处理：读不懂就不加载。"
  ([e skill-md] (verify-frontmatter e skill-md nil))
  ([e ^String skill-md opts]
   (let [fm (try (parse-frontmatter skill-md opts)
                 (catch clojure.lang.ExceptionInfo ex
                   (if (= ::frontmatter-unparsed (:type (ex-data ex)))
                     (throw (verification-failure :frontmatter-unparsed (ex-message ex) {:uri (get e "uri")}))
                     (throw ex))))]
     (cond
       (nil? fm) (throw (verification-failure :no-frontmatter "SKILL.md 不是以 frontmatter 开头" {:uri (get e "uri")}))
       (not= (comparable fm) (comparable (get e "frontmatter")))
       (throw (verification-failure :frontmatter-mismatch "SKILL.md 的 frontmatter 与清单不一致"
                                    {:uri (get e "uri")
                                     :fields (vec (sort (filter #(not= (get (comparable fm) %) (get (comparable (get e "frontmatter")) %))
                                                                (distinct (concat (keys (comparable fm))
                                                                                  (keys (comparable (get e "frontmatter"))))))))}))
       :else fm))))
