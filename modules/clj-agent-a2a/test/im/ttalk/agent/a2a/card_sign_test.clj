(ns im.ttalk.agent.a2a.card-sign-test
  "名片签名：JCS 规范化与 JWS 签名 / 验签。"
  (:require [clojure.test :refer [deftest is testing]]
            [im.ttalk.agent.a2a.card :as card]
            [im.ttalk.agent.a2a.card-sign :as sign]
            [cheshire.core :as json])
  (:import (java.security KeyPair KeyPairGenerator)
           (java.security.interfaces ECPrivateKey ECPublicKey)
           (java.security.spec ECGenParameterSpec)
           (java.util Base64)))

(deftest jcs-basics
  (is (= "{\"a\":[1,true,null],\"b\":\"x\"}" (sign/canonicalize {"b" "x" "a" [1 true nil]})))
  (testing "键按 UTF-16 码元序：\\r < € < 😀"
    (is (= "{\"\\r\":3,\"€\":2,\"😀\":1}" (sign/canonicalize {"😀" 1 "€" 2 "\r" 3}))))
  (is (= "\"a\\\"b\\\\c\\n\\u001f\"" (sign/canonicalize (str "a\"b\\c\n" (char 31)))))
  (is (= "\"é\"" (sign/canonicalize "é"))))

(deftest jcs-numbers
  ;; RFC 8785 附录 B 的部分样例
  (doseq [[v want] [[0.0 "0"] [-0.0 "0"] [1.0 "1"] [-1.5 "-1.5"] [1.0e21 "1e+21"] [1.0e20 "100000000000000000000"]
                    [1.0e-7 "1e-7"] [0.000001 "0.000001"] [9007199254740992.0 "9007199254740992"]
                    [295147905179352830000.0 "295147905179352830000"] [5.0e-324 "5e-324"]
                    [1.7976931348623157e308 "1.7976931348623157e+308"] [333333333.3333333 "333333333.3333333"]
                    [0.1 "0.1"] [123 "123"]]]
    (is (= want (sign/canonicalize v)) (str v))))

(defn- card* [] (card/generate {:name "Echo" :description "Echoes" :url "https://agent.example.com/a2a"}))

(defn- keypair ^KeyPair [alg]
  (case alg
    "ES256" (.generateKeyPair (doto (KeyPairGenerator/getInstance "EC") (.initialize (ECGenParameterSpec. "secp256r1"))))
    "RS256" (.generateKeyPair (doto (KeyPairGenerator/getInstance "RSA") (.initialize 2048)))
    "EdDSA" (.generateKeyPair (KeyPairGenerator/getInstance "Ed25519"))))

(defn- header-of [signed]
  (json/parse-string (String. (.decode (Base64/getUrlDecoder) ^String (get-in signed ["signatures" 0 "protected"])) "UTF-8")))

(deftest sign-verify-roundtrip
  (doseq [alg ["ES256" "RS256" "EdDSA"]]
    (let [kp (keypair alg)
          signed (sign/sign (card*) {:key (.getPrivate kp) :kid "k1"})]
      (is (= {"alg" alg "kid" "k1" "typ" "JOSE"} (header-of signed)) alg)
      (is (sign/verify signed {"k1" (.getPublic kp)}) alg)
      (testing "经 JSON 往返仍可验（载荷是规范化后的，与键序无关）"
        (is (sign/verify (json/parse-string (json/generate-string signed)) (fn [kid _] (when (= kid "k1") (.getPublic kp))))))
      (is (not (sign/verify (assoc signed "description" "evil") {"k1" (.getPublic kp)})) "篡改即失败")
      (is (= :unknown-kid (-> (sign/verify-result signed {"other" (.getPublic kp)}) :results first :reason))))))

(deftest key-rotation
  (let [k1 (keypair "ES256") k2 (keypair "EdDSA")
        s2 (-> (card*) (sign/sign {:key k1 :kid "old"}) (sign/sign {:key k2 :kid "new"}))]
    (is (= 2 (count (get s2 "signatures"))))
    (is (sign/verify s2 {"new" k2}))
    (is (sign/verify s2 {"old" k1}))))

(defn- b64u [^bytes bs] (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bs))

(defn- unsigned32 ^bytes [^java.math.BigInteger n]
  (let [bs (.toByteArray n)
        out (byte-array 32)
        len (min 32 (alength bs))]
    (System/arraycopy bs (- (alength bs) len) out (- 32 len) len)
    out))

(deftest pem-and-jwk-keys
  (let [kp (keypair "ES256")
        pem (str "-----BEGIN PRIVATE KEY-----\n"
                 (.encodeToString (Base64/getMimeEncoder) (.getEncoded (.getPrivate kp)))
                 "\n-----END PRIVATE KEY-----\n")
        pub-pem (str "-----BEGIN PUBLIC KEY-----\n"
                     (.encodeToString (Base64/getMimeEncoder) (.getEncoded (.getPublic kp)))
                     "\n-----END PUBLIC KEY-----\n")
        w (.getW ^ECPublicKey (.getPublic kp))
        jwk {"kty" "EC" "crv" "P-256"
             "x" (b64u (unsigned32 (.getAffineX w))) "y" (b64u (unsigned32 (.getAffineY w)))}
        signed (sign/sign (card*) {:key pem :kid "pem"})]
    (is (sign/verify signed {"pem" jwk}))
    (let [signed2 (sign/sign (card*) {:key (assoc jwk "d" (b64u (unsigned32 (.getS ^ECPrivateKey (.getPrivate kp)))))
                                      :kid "jwk"})]
      (is (sign/verify signed2 {"jwk" pub-pem})))))

(deftest generate-with-sign-option
  (let [kp (keypair "ES256")
        cd (card/generate {:name "A" :description "d" :url "u" :sign {:key (.getPrivate kp) :kid "k"}})]
    (is (sign/verify cd {"k" (.getPublic kp)}))))

(deftest unsigned
  (is (false? (sign/verify (card*) {})))
  (is (false? (:signed? (sign/verify-result (card*) {})))))
