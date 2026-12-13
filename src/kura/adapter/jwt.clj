(ns kura.adapter.jwt
  "Who sent a request: the tenant a Bearer access token names, the scopes it grants and the
  caller it names, once the token is checked. The token
  is a JWT from an OAuth 2.0 authorization server, got by the client credentials grant. Its
  signature is checked against the server's published keys (JWKS), and its issuer, audience and
  expiry against the configuration. The tenant is the value of one claim, named in the
  configuration, which only the authorization server writes. The scopes are those of the `scope`
  claim, a space-separated string (RFC 8693, RFC 9068). The caller is the `sub` claim (RFC 9068:
  with the client credentials grant, the client's id), kept with every write it makes."
  (:require [clojure.string :as str]
            [integrant.core :as ig])
  (:import (com.nimbusds.jose JOSEException JWSAlgorithm KeySourceException)
           (com.nimbusds.jose.jwk.source JWKSource JWKSourceBuilder)
           (com.nimbusds.jose.proc BadJOSEException JWSVerificationKeySelector)
           (com.nimbusds.jwt JWTClaimsSet$Builder)
           (com.nimbusds.jwt.proc DefaultJWTClaimsVerifier DefaultJWTProcessor)
           (com.nimbusds.jose.util DefaultResourceRetriever)
           (java.net URI)
           (java.text ParseException)))

(def ^:private who?
  "A `sub` claim's rule (issue 24): 1 to 255 printable ASCII characters, the space included, as for
  an Idempotency-Key; it is stored with each write and printed in the request log."
  (partial re-matches #"[\x20-\x7E]{1,255}"))

(defn verifier
  "A function from a token to its caller, {:tenant :scopes :who}, or nil when the token is not good (malformed,
  unsigned, signed with another algorithm or key, from another issuer, for another audience,
  expired, without an expiry), or when its `:tenant-claim` is missing or not one non-empty
  string, or its `sub` claim is missing or breaks `who?`; a list names no tenant, so a
  credential opens one at most. :who is the `sub` claim. :scopes is the set of the
  `scope` claim's space-separated words; empty when it is missing or not a string, so such a token
  may read but not record. Nothing about a refused token
  is printed or kept. `:tenant-claim` is the claim's name as the issuer writes it, such as
  \"tenant\" or a namespaced \"https://kura.example/tenant\". `:jwks` is the URL of the issuer's key set, or a `JWKSource` (tests give their
  own key); `:jwks-timeout-ms`, optional, bounds connecting to it and reading it (default
  2000). A key set that cannot be fetched is the issuer's failure, not the caller's: it throws
  an ex-info whose :type is :kura/unavailable, with the cause, which the HTTP adapter answers 503
  without knowing this library. The key set is fetched on the first token, not at start."
  [{:keys [issuer audience jwks tenant-claim jwks-timeout-ms] :or {jwks-timeout-ms 2000}}]
  (let [key-source (if (string? jwks)
                     ;; connect and read timeouts of 2 s by default, not Nimbus's 500 ms: an
                     ;; issuer's first answer, which makes its keys, was seen to take 730 ms
                     (.build (JWKSourceBuilder/create (.toURL (URI. jwks))
                                                      (DefaultResourceRetriever. jwks-timeout-ms jwks-timeout-ms
                                                                                 JWKSourceBuilder/DEFAULT_HTTP_SIZE_LIMIT)))
                     jwks)
        processor (doto (DefaultJWTProcessor.)
                    ;; RS256 alone: never `none`, and never HMAC, which
                    ;; would take the published public key as its shared secret
                    (.setJWSKeySelector (JWSVerificationKeySelector. JWSAlgorithm/RS256 ^JWKSource key-source))
                    ;; the audience must be among the token's; issuer exact; exp and the tenant required,
                    ;; and exp and nbf checked against the clock with Nimbus's 60-second skew
                    (.setJWTClaimsSetVerifier (DefaultJWTClaimsVerifier. #{audience}
                                                                         (.build (.issuer (JWTClaimsSet$Builder.) issuer))
                                                                         #{"exp" "sub" tenant-claim} nil)))]
    (fn [^String token]
      (try (let [claims (.process processor token nil)
                 tenant (.getClaim claims ^String tenant-claim)
                 scope (.getClaim claims "scope")
                 who (.getClaim claims "sub")]
             (when (and (string? tenant) (seq tenant) (string? who) (who? who))
               ;; shortcut: a scope claim that is a list (the `scp` list some issuers write) grants nothing; read it if an issuer needs it
               {:tenant tenant :scopes (if (string? scope) (set (remove str/blank? (str/split scope #" "))) #{})
                :who who}))
           (catch KeySourceException e
             (throw (ex-info "The token issuer's key set cannot be fetched" {:type :kura/unavailable} e)))
           ;; the exception is dropped unread: its message may quote the token's claims
           (catch ParseException _ nil)
           (catch BadJOSEException _ nil)
           (catch JOSEException _ nil)))))

(defmethod ig/init-key ::verifier [_ opts] (verifier opts))

;; the tenant claim's name, once in the configuration, for whatever else must write or read it;
;; a map, as every key of the configuration is one
(defmethod ig/init-key ::tenant-claim [_ {:keys [name]}] name)
