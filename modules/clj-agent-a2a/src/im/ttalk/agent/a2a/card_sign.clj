(ns im.ttalk.agent.a2a.card-sign
  "Agent Card 签名（规范 §8.4）：载荷 = 名片去掉 `signatures`、去掉 proto3 缺省值字段后按 JCS（RFC 8785）规范化；
   签名 = JWS（RFC 7515）分离载荷，受保护头含 `alg` `kid` `typ: JOSE`（可选 `jku`）；名片上的签名对象是
   `{\"protected\" \"signature\"}`（base64url 无填充）。

   算法：ES256（P-256，`SHA256withECDSAinP1363Format` 直接出 R‖S）、RS256、EdDSA（Ed25519）。
   密钥：java.security 的 PrivateKey / PublicKey、KeyPair、PEM（PKCS#8 `PRIVATE KEY` / SPKI `PUBLIC KEY`）、
   JWK map（EC P-256、OKP Ed25519、RSA）。

   ```clojure
   (def signed (card-sign/sign card {:key private-key :kid \"2026-12\"}))
   (card-sign/verify signed {\"2026-12\" public-key})   ;; => true / 抛 ex-info
   ```"
  (:require [clojure.string :as str]
            [im.ttalk.agent.a2a.errors :as errors]
            [cheshire.core :as json])
  (:import (java.math BigDecimal BigInteger)
           (java.nio.charset StandardCharsets)
           (java.security AlgorithmParameters KeyFactory KeyPair PrivateKey PublicKey Signature)
           (java.security.interfaces ECPrivateKey EdECPrivateKey RSAPrivateKey)
           (java.security.spec ECGenParameterSpec ECParameterSpec ECPoint ECPrivateKeySpec ECPublicKeySpec
                               PKCS8EncodedKeySpec RSAPrivateCrtKeySpec RSAPublicKeySpec X509EncodedKeySpec)
           (java.util Base64)))

(set! *warn-on-reflection* true)

;; ── base64url ─────────────────────────────────────────

(defn- b64 ^String [^bytes bs] (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bs))
(defn- unb64 ^bytes [^String s] (.decode (Base64/getUrlDecoder) (str/replace s "=" "")))
(defn- utf8 ^bytes [^String s] (.getBytes s StandardCharsets/UTF_8))

;; ── JCS（RFC 8785）────────────────────────────────────

(defn- escape-string [^String s]
  (let [sb (StringBuilder. (+ 2 (.length s)))]
    (.append sb \")
    (dotimes [i (.length s)]
      (let [c (.charAt s i)]
        (case c
          \" (.append sb "\\\"")
          \\ (.append sb "\\\\")
          \backspace (.append sb "\\b")
          \tab (.append sb "\\t")
          \newline (.append sb "\\n")
          \formfeed (.append sb "\\f")
          \return (.append sb "\\r")
          (if (< (int c) 0x20)
            (.append sb (format "\\u%04x" (int c)))
            (.append sb c)))))
    (.append sb \")
    (.toString sb)))

(defn- es-number
  "ECMAScript Number::toString（RFC 8785 §3.2.2.3）。JDK 19+ 的 Double.toString 是最短往返，从它拿数字位。"
  ^String [^double d]
  (cond
    (or (Double/isNaN d) (Double/isInfinite d)) (throw (IllegalArgumentException. "JCS: NaN / Infinity"))
    (zero? d) "0"
    (neg? d) (str "-" (es-number (- d)))
    :else
    (let [bd0 (.stripTrailingZeros (BigDecimal. (Double/toString d)))
          ;; Double.toString 至少给两位有效数字；一位也能往返时取一位（ECMAScript 要最短）
          bd (if (= 2 (.precision bd0))
               (let [one (.round bd0 (java.math.MathContext. 1 java.math.RoundingMode/HALF_EVEN))]
                 (if (== d (.doubleValue one)) (.stripTrailingZeros one) bd0))
               bd0)
          digits (.toString (.unscaledValue bd))
          k (count digits)
          n (- (.precision bd) (.scale bd))]            ; 值 = 0.digits × 10^n
      (cond
        (<= k n 21) (str digits (apply str (repeat (- n k) \0)))
        (< 0 n 22) (str (subs digits 0 n) "." (subs digits n))
        (< -6 n 1) (str "0." (apply str (repeat (- n) \0)) digits)
        :else (let [e (dec n)]
                (str (subs digits 0 1) (when (> k 1) (str "." (subs digits 1)))
                     "e" (if (neg? e) "-" "+") (Math/abs (long e))))))))

(defn canonicalize
  "JCS 规范化 ⇒ 串。键按 UTF-16 码元序（String/compareTo 正是这个序）。"
  ^String [x]
  (cond
    (nil? x) "null"
    (true? x) "true"
    (false? x) "false"
    (string? x) (escape-string x)
    (keyword? x) (escape-string (if (namespace x) (str (namespace x) "/" (name x)) (name x)))
    (integer? x) (str x)
    (number? x) (es-number (double x))
    (map? x) (let [ks (sort (map #(if (keyword? %) (name %) (str %)) (keys x)))
                   by (into {} (map (fn [[k v]] [(if (keyword? k) (name k) (str k)) v])) x)]
               (str "{" (str/join "," (map #(str (escape-string %) ":" (canonicalize (by %))) ks)) "}"))
    (sequential? x) (str "[" (str/join "," (map canonicalize x)) "]")
    :else (throw (IllegalArgumentException. (str "JCS: unsupported " (type x))))))

;; ── 去缺省值（proto3 字段存在性）──────────────────────

(def ^:private explicit-presence #{"streaming" "pushNotifications" "extendedAgentCard"})

(defn- strip-defaults [x]
  (cond
    (map? x) (reduce-kv (fn [m k v]
                          (let [v (strip-defaults v)]
                            (if (or (nil? v) (= "" v) (and (sequential? v) (empty? v))
                                    (and (false? v) (not (explicit-presence k))))
                              m
                              (assoc m k v))))
                        {} x)
    (sequential? x) (mapv strip-defaults x)
    :else x))

(defn signing-payload
  "签名载荷（规范化后的串）。"
  ^String [card]
  (canonicalize (strip-defaults (dissoc card "signatures"))))

;; ── 密钥 ──────────────────────────────────────────────

(defn- p256-params ^ECParameterSpec []
  (let [ap (doto (AlgorithmParameters/getInstance "EC") (.init (ECGenParameterSpec. "secp256r1")))]
    (.getParameterSpec ap ECParameterSpec)))

(defn- big ^BigInteger [^String s] (BigInteger. 1 (unb64 s)))

(def ^:private ed25519-pkcs8-prefix (byte-array (map unchecked-byte [0x30 0x2e 0x02 0x01 0x00 0x30 0x05 0x06 0x03 0x2b 0x65 0x70 0x04 0x22 0x04 0x20])))
(def ^:private ed25519-spki-prefix (byte-array (map unchecked-byte [0x30 0x2a 0x30 0x05 0x06 0x03 0x2b 0x65 0x70 0x03 0x21 0x00])))

(defn- concat-bytes ^bytes [^bytes a ^bytes b]
  (let [out (byte-array (+ (alength a) (alength b)))]
    (System/arraycopy a 0 out 0 (alength a))
    (System/arraycopy b 0 out (alength a) (alength b))
    out))

(defn- pem-body ^bytes [^String pem]
  (.decode (Base64/getMimeDecoder)
           (str/replace pem #"-----(BEGIN|END) [A-Z ]+-----|\s" "")))

(defn- pem-type [^String pem] (second (re-find #"-----BEGIN ([A-Z ]+)-----" pem)))

(defn- key-factory-for [^bytes der kinds spec-fn]
  (or (some (fn [^String alg]
              (try (spec-fn (KeyFactory/getInstance alg) der) (catch Exception _ nil)))
            kinds)
      (throw (IllegalArgumentException. "unsupported key"))))

(defn- private-key ^PrivateKey [k]
  (cond
    (instance? PrivateKey k) k
    (instance? KeyPair k) (.getPrivate ^KeyPair k)
    (string? k) (if (= "PRIVATE KEY" (pem-type k))
                  (key-factory-for (pem-body k) ["EC" "RSA" "Ed25519"]
                                   (fn [^KeyFactory kf ^bytes der] (.generatePrivate kf (PKCS8EncodedKeySpec. der))))
                  (throw (IllegalArgumentException. "PEM must be PKCS#8 PRIVATE KEY")))
    (map? k) (case (get k "kty")
               "EC" (.generatePrivate (KeyFactory/getInstance "EC") (ECPrivateKeySpec. (big (get k "d")) (p256-params)))
               "OKP" (.generatePrivate (KeyFactory/getInstance "Ed25519")
                                       (PKCS8EncodedKeySpec. (concat-bytes ed25519-pkcs8-prefix (unb64 (get k "d")))))
               "RSA" (.generatePrivate (KeyFactory/getInstance "RSA")
                                       (RSAPrivateCrtKeySpec. (big (get k "n")) (big (get k "e")) (big (get k "d"))
                                                              (big (get k "p")) (big (get k "q")) (big (get k "dp"))
                                                              (big (get k "dq")) (big (get k "qi"))))
               (throw (IllegalArgumentException. "unsupported JWK")))
    :else (throw (IllegalArgumentException. "invalid private key"))))

(defn- public-key ^PublicKey [k]
  (cond
    (instance? PublicKey k) k
    (instance? KeyPair k) (.getPublic ^KeyPair k)
    (string? k) (if (= "PUBLIC KEY" (pem-type k))
                  (key-factory-for (pem-body k) ["EC" "RSA" "Ed25519"]
                                   (fn [^KeyFactory kf ^bytes der] (.generatePublic kf (X509EncodedKeySpec. der))))
                  (throw (IllegalArgumentException. "PEM must be SPKI PUBLIC KEY")))
    (map? k) (case (get k "kty")
               "EC" (.generatePublic (KeyFactory/getInstance "EC")
                                     (ECPublicKeySpec. (ECPoint. (big (get k "x")) (big (get k "y"))) (p256-params)))
               "OKP" (.generatePublic (KeyFactory/getInstance "Ed25519")
                                      (X509EncodedKeySpec. (concat-bytes ed25519-spki-prefix (unb64 (get k "x")))))
               "RSA" (.generatePublic (KeyFactory/getInstance "RSA")
                                      (RSAPublicKeySpec. (big (get k "n")) (big (get k "e"))))
               (throw (IllegalArgumentException. "unsupported JWK")))
    :else (throw (IllegalArgumentException. "invalid public key"))))

(defn- default-alg [^PrivateKey k]
  (cond (instance? RSAPrivateKey k) "RS256"
        (instance? ECPrivateKey k) "ES256"
        (instance? EdECPrivateKey k) "EdDSA"
        :else (throw (IllegalArgumentException. (str "no default alg for " (.getAlgorithm k))))))

(defn- jca-alg ^String [alg]
  (case alg
    "ES256" "SHA256withECDSAinP1363Format"
    "RS256" "SHA256withRSA"
    "EdDSA" "Ed25519"
    (throw (IllegalArgumentException. (str "unsupported alg " alg)))))

;; ── 签名 / 验签 ───────────────────────────────────────

(defn sign
  "给名片加一个签名（已有签名保留，便于密钥轮换）。cfg：:key（必需）:kid（必需）:alg（缺省按密钥推断）:jku。
   失败 ⇒ ex-info（`errors/kind` = :sign-failed）。"
  [card {:keys [key kid alg jku]}]
  (try
    (let [pk (private-key key)
          alg (or alg (default-alg pk))
          header (cond-> {"alg" alg "kid" (str kid) "typ" "JOSE"} jku (assoc "jku" jku))
          protected (b64 (utf8 (canonicalize header)))
          input (str protected "." (b64 (utf8 (signing-payload card))))
          sig (doto (Signature/getInstance (jca-alg alg)) (.initSign pk) (.update (utf8 input)))]
      (update card "signatures" (fnil conj [])
              {"protected" protected "signature" (b64 (.sign sig))}))
    (catch Exception e
      (throw (errors/lib-error :sign-failed (str "Agent Card 签名失败：" (ex-message e)) nil e)))))

(defn- verify-one [card-payload {:strs [protected signature]} resolve-key]
  (try
    (let [header (json/parse-string (String. (unb64 protected) StandardCharsets/UTF_8))
          kid (get header "kid")
          k (resolve-key kid header)]
      (if (nil? k)
        {:ok? false :kid kid :reason :unknown-kid}
        (let [v (doto (Signature/getInstance (jca-alg (get header "alg")))
                  (.initVerify (public-key k))
                  (.update (utf8 (str protected "." card-payload))))]
          {:ok? (.verify v (unb64 signature)) :kid kid :reason :bad-signature})))
    (catch Exception e {:ok? false :reason :malformed :error (ex-message e)})))

(defn verify-result
  "逐个签名验证 ⇒ `{:valid? 布尔 :results [...]}`。keys：{kid 公钥} 或 (fn [kid header] 公钥-或-nil)。"
  [card keys]
  (let [sigs (get card "signatures")
        resolve-key (if (map? keys) (fn [kid _] (get keys kid)) keys)
        payload (b64 (utf8 (signing-payload card)))
        results (mapv #(verify-one payload % resolve-key) (if (sequential? sigs) sigs []))]
    {:valid? (boolean (some :ok? results)) :results results :signed? (boolean (seq results))}))

(defn verify
  "至少一个签名能用对应公钥验过 ⇒ true；否则 false。"
  [card keys]
  (:valid? (verify-result card keys)))
