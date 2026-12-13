(ns kura.adapter.jwt-test
  "The token checks, on tokens signed in the test with a key pair made here: no issuer, no Docker;
  one key set is served on loopback by this JVM. Also the tokens and the verifier the HTTP tests
  use."
  (:require [clojure.test :refer [deftest is testing]]
            [kura.adapter.jwt :as jwt])
  (:import (com.nimbusds.jose JWSAlgorithm JWSHeader$Builder KeySourceException)
           (com.nimbusds.jose.crypto MACSigner RSASSASigner)
           (com.nimbusds.jose.jwk JWKSet RSAKey)
           (com.nimbusds.jose.jwk.gen RSAKeyGenerator)
           (com.nimbusds.jose.jwk.source ImmutableJWKSet JWKSource)
           (com.nimbusds.jwt JWTClaimsSet PlainJWT SignedJWT)
           (com.sun.net.httpserver HttpHandler HttpServer)
           (java.net InetSocketAddress)))

(def issuer "https://issuer.test/")
(def audience "kura")

(defn- rsa-key ^RSAKey [] (.generate (.keyID (RSAKeyGenerator. 2048) "test-key")))
(def ^:private the-key (rsa-key))
;; another key pair under the same key id, as a forger would publish it
(def ^:private other-key (rsa-key))

(def ^:private trusted (ImmutableJWKSet. (JWKSet. (.toPublicJWK the-key))))

(defn verifier
  "The verifier, trusting the public half of the test key, reading the tenant from the claim
  \"tenant\" or the one given."
  ([] (verifier "tenant"))
  ([tenant-claim] (jwt/verifier {:issuer issuer :audience audience :jwks trusted :tenant-claim tenant-claim})))

(defn- now [] (quot (System/currentTimeMillis) 1000))

(defn claims
  "Good claims for the tenant, in the claim \"tenant\", as an issuer writes them for a client
  credentials token."
  [tenant]
  {"iss" issuer "aud" [audience] "sub" "client-1" "client_id" "client-1" "tenant" tenant
   "iat" (now) "nbf" (now) "exp" (+ (now) 3600)})

(defn signed
  "The claims as a JWT signed with RS256 by the test key, or by the given one."
  ([claims] (signed claims the-key))
  ([claims ^RSAKey key]
   (.serialize (doto (SignedJWT. (.build (.keyID (JWSHeader$Builder. JWSAlgorithm/RS256) (.getKeyID key)))
                                 (JWTClaimsSet/parse ^java.util.Map claims))
                 (.sign (RSASSASigner. key))))))

(defn token
  "A good token for the tenant, with the scope claim given, if any."
  ([tenant] (signed (claims tenant)))
  ([tenant scope] (signed (assoc (claims tenant) "scope" scope))))

(defn bad-tokens
  "Tokens for the tenant that are not good, by what is wrong with each."
  [tenant]
  (let [good (claims tenant)]
    {"malformed" "not-a-jwt"
     "three dots of nothing" ".."
     "a good token cut short" (subs (token tenant) 0 100)
     "signed by another key under the same key id" (signed good other-key)
     "expired beyond the clock skew" (signed (assoc good "exp" (- (now) 120)))
     "without an expiry" (signed (dissoc good "exp"))
     "not valid yet" (signed (assoc good "nbf" (+ (now) 600)))
     "from another issuer" (signed (assoc good "iss" "https://elsewhere.test/"))
     "for another audience" (signed (assoc good "aud" ["billing"]))
     "for no audience" (signed (assoc good "aud" []))
     "alg none" (.serialize (PlainJWT. (JWTClaimsSet/parse ^java.util.Map good)))
     "alg none with a signature part" (str (.serialize (PlainJWT. (JWTClaimsSet/parse ^java.util.Map good))) "x")
     ;; the classic confusion: HS256 keyed with the published public key, which anyone has
     "HS256 keyed with the public key" (.serialize (doto (SignedJWT. (.build (.keyID (JWSHeader$Builder. JWSAlgorithm/HS256) "test-key"))
                                                                    (JWTClaimsSet/parse ^java.util.Map good))
                                                     (.sign (MACSigner. (.getEncoded (.toRSAPublicKey the-key))))))
     "RS512 by the right key" (.serialize (doto (SignedJWT. (.build (.keyID (JWSHeader$Builder. JWSAlgorithm/RS512) "test-key"))
                                                            (JWTClaimsSet/parse ^java.util.Map good))
                                            (.sign (RSASSASigner. the-key))))
     "the tenant as a list of one" (signed (assoc good "tenant" [tenant]))
     ;; issue 24: the caller is the sub claim, kept with each write and printed in the request log
     "without a sub" (signed (dissoc good "sub"))
     "an empty sub" (signed (assoc good "sub" ""))
     "a sub of 256 characters" (signed (assoc good "sub" (apply str (repeat 256 "a"))))
     "a sub with a line break" (signed (assoc good "sub" "client-1\nforged"))
     "a sub outside printable ASCII" (signed (assoc good "sub" "クライアント"))}))

(defn- tenant-of [token] (:tenant ((verifier) token)))

(deftest a-good-token-names-its-tenant
  (is (= {:tenant "acme" :scopes #{} :who "client-1"} ((verifier) (token "acme"))) "the caller is the sub claim")
  (is (= (apply str (repeat 255 "~")) (:who ((verifier) (signed (assoc (claims "acme") "sub" (apply str (repeat 255 "~"))))))) "up to 255 characters")
  (is (= "a b" (:who ((verifier) (signed (assoc (claims "acme") "sub" "a b"))))) "the space included")
  ;; Nimbus reads a sub written as a number as its digits; only the issuer writes it, so it is taken
  (is (= "42" (:who ((verifier) (signed (assoc (claims "acme") "sub" 42))))) "a number, as its digits")
  (testing "whatever the scope, and within the clock skew of its expiry"
    (is (= "acme" (tenant-of (signed (assoc (claims "acme") "scope" "ledger:read tenant:birch")))))
    (is (= "acme" (tenant-of (signed (assoc (claims "acme") "exp" (- (now) 10))))))))

(deftest a-good-token-grants-the-words-of-its-scope-claim
  (doseq [[scope scopes] {"ledger:write ledger:backdate" #{"ledger:write" "ledger:backdate"}
                          "  ledger:write  " #{"ledger:write"}
                          "" #{}
                          ;; Hydra's default list form, and other types, grant nothing
                          ["ledger:write"] #{}
                          42 #{}}]
    (is (= {:tenant "acme" :scopes scopes :who "client-1"} ((verifier) (signed (assoc (claims "acme") "scope" scope)))) (pr-str scope))))

(deftest a-token-that-is-not-good-names-no-tenant
  (doseq [[what bad] (bad-tokens "acme")]
    (is (nil? ((verifier) bad)) what)))

(deftest a-token-opens-the-one-tenant-of-its-claim-or-none
  (testing "the claim missing, empty, a list, or not a string"
    (is (nil? ((verifier) (signed (dissoc (claims "acme") "tenant")))) "missing")
    (doseq [value ["" [] ["acme"] ["acme" "birch"] 42 true {"name" "acme"} nil]]
      (is (nil? ((verifier) (signed (assoc (claims "acme") "tenant" value)))) (pr-str value))))
  (testing "a scope naming a tenant opens nothing: the tenant is read from its claim alone"
    (is (nil? ((verifier) (signed (-> (claims "acme") (dissoc "tenant") (assoc "scope" "tenant:acme")))))))
  (testing "the claim's name comes from the configuration, a namespaced one too"
    (let [namespaced (-> (claims "acme") (dissoc "tenant") (assoc "https://kura.example/tenant" "acme"))]
      (is (= "acme" (:tenant ((verifier "https://kura.example/tenant") (signed namespaced)))))
      (is (nil? ((verifier) (signed namespaced))) "and only that name")
      (is (= "acme" (:tenant ((verifier "urn:kura:tenant") (signed (assoc (claims "birch") "urn:kura:tenant" "acme")))))))))

(def key-set-down
  "A key source that cannot be read, as when the issuer is unreachable."
  (reify JWKSource (get [_ _ _] (throw (KeySourceException. "the issuer is unreachable")))))

(deftest a-key-set-that-cannot-be-read-is-a-failure-not-a-refusal
  ;; the issuer down is the issuer's failure (503), not the caller's token (401); said without Nimbus
  (let [thrown (try ((jwt/verifier {:issuer issuer :audience audience :jwks key-set-down :tenant-claim "tenant"}) (token "acme"))
                    (catch clojure.lang.ExceptionInfo e e))]
    (is (= {:type :kura/unavailable} (ex-data thrown)))
    (is (instance? KeySourceException (ex-cause thrown)) "the cause kept, for the error output")
    (is (not (re-find #"eyJ" (str (ex-message thrown) (ex-message (ex-cause thrown))))) "no token in the messages")))

(deftest a-key-set-slower-than-the-timeout-is-unavailable
  ;; the key set served by URL, as in the configuration, answering after 300 ms
  (let [server (doto (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
                 (.createContext "/jwks.json"
                                 (reify HttpHandler
                                   (handle [_ exchange]
                                     (Thread/sleep 300)
                                     (let [body (.getBytes (str (JWKSet. (.toPublicJWK the-key))) "UTF-8")]
                                       (.sendResponseHeaders exchange 200 (count body))
                                       (with-open [out (.getResponseBody exchange)] (.write out body))))))
                 (.start))
        verifier-with (fn [opts] (jwt/verifier (merge {:issuer issuer :audience audience :tenant-claim "tenant"
                                                       :jwks (str "http://127.0.0.1:" (.getPort (.getAddress server)) "/jwks.json")}
                                                      opts)))]
    (try
      (is (= "acme" (:tenant ((verifier-with {}) (token "acme")))) "the default, 2000 ms, waits for it")
      (is (= {:type :kura/unavailable}
             (try ((verifier-with {:jwks-timeout-ms 100}) (token "acme")) (catch clojure.lang.ExceptionInfo e (ex-data e))))
          "100 ms does not")
      (finally (.stop server 0)))))
