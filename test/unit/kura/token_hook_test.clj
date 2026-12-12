(ns kura.token-hook-test
  "The dev token hook against a fake Hydra admin API, both on loopback in this JVM: no Docker. A
  token is issued only for 200; every other answer makes Hydra refuse it."
  (:require [clojure.test :refer [deftest is testing]]
            [kura.token-hook :as hook])
  (:import (com.sun.net.httpserver HttpHandler HttpServer)
           (java.net InetSocketAddress URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)))

(def ^:private clients
  "The admin API's answer for each client id, as Hydra writes it; a missing id is 404."
  {"acme-backend" "{\"client_id\":\"acme-backend\",\"metadata\":{\"tenant\":\"acme\"}}"
   "no-metadata" "{\"client_id\":\"no-metadata\"}"
   "empty-metadata" "{\"client_id\":\"empty-metadata\",\"metadata\":{}}"
   "empty-tenant" "{\"client_id\":\"empty-tenant\",\"metadata\":{\"tenant\":\"\"}}"
   "null-tenant" "{\"client_id\":\"null-tenant\",\"metadata\":{\"tenant\":null}}"
   "list-tenant" "{\"client_id\":\"list-tenant\",\"metadata\":{\"tenant\":[\"acme\"]}}"
   "two-tenants" "{\"client_id\":\"two-tenants\",\"metadata\":{\"tenant\":[\"acme\",\"birch\"]}}"
   "number-tenant" "{\"client_id\":\"number-tenant\",\"metadata\":{\"tenant\":42}}"
   "map-tenant" "{\"client_id\":\"map-tenant\",\"metadata\":{\"tenant\":{\"name\":\"acme\"}}}"})

(defn- fake-admin
  "A fake admin API on a free loopback port, counting its calls into the atom."
  ^HttpServer [calls]
  (doto (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
    (.createContext "/admin/clients/"
                    (reify HttpHandler
                      (handle [_ exchange]
                        (swap! calls inc)
                        (let [id (subs (.getPath (.getRequestURI exchange)) (count "/admin/clients/"))
                              body (some-> (clients id) (.getBytes "UTF-8"))]
                          (.sendResponseHeaders exchange (if body 200 404) (if body (count body) -1))
                          (with-open [out (.getResponseBody exchange)] (some->> body (.write out)))))))
    (.start)))

(defn- url [^HttpServer server path] (str "http://127.0.0.1:" (.getPort (.getAddress server)) path))

(defn- post
  "The hook's status and body for the body posted with the key (none when nil)."
  [hook key ^String body]
  (let [response (.send (HttpClient/newHttpClient)
                        (.build (cond-> (.POST (HttpRequest/newBuilder (URI. (url hook "/token-hook")))
                                               (HttpRequest$BodyPublishers/ofString body))
                                  key (.header "X-Hook-Key" key)))
                        (HttpResponse$BodyHandlers/ofString))]
    [(.statusCode response) (.body response)]))

(defn- hook-request [client-id] (str "{\"session\":{},\"request\":{\"client_id\":" client-id ",\"grant_types\":[\"client_credentials\"]}}"))

(defmacro ^:private with-hook [[hook calls admin-url claim] & body]
  `(let [~calls (atom 0)
         admin# (fake-admin ~calls)
         ~hook (hook/start {:host "127.0.0.1" :port 0 :admin (or ~admin-url (url admin# "")) :claim ~claim
                            :key (char-array "the-shared-key")})]
     (try ~@body (finally (.stop ~hook 0) (.stop admin# 0)))))

(deftest the-tenant-comes-from-the-clients-metadata
  (with-hook [h calls nil "tenant"]
    (is (= [200 "{\"session\":{\"access_token\":{\"tenant\":\"acme\"}}}"]
           (post h "the-shared-key" (hook-request "\"acme-backend\""))))
    (is (= 1 @calls)))
  (testing "under the configured claim name, a namespaced one too"
    (with-hook [h _ nil "https://kura.example/tenant"]
      (is (= [200 "{\"session\":{\"access_token\":{\"https://kura.example/tenant\":\"acme\"}}}"]
             (post h "the-shared-key" (hook-request "\"acme-backend\"")))))))

(deftest no-single-tenant-or-any-failure-issues-no-token
  (with-hook [h _ nil "tenant"]
    (testing "403, Hydra's access_denied: no tenant in the metadata that is one non-empty string, or no such client"
      (doseq [id ["no-metadata" "empty-metadata" "empty-tenant" "null-tenant" "list-tenant" "two-tenants"
                  "number-tenant" "map-tenant" "nobody" "acme-backend/../no-metadata"]]
        (is (= 403 (first (post h "the-shared-key" (hook-request (str "\"" id "\""))))) id)))
    (testing "and for a hook request without a client id that is a string, an empty body too"
      (doseq [body ["" "{}" "{\"request\":{}}" (hook-request "null") (hook-request "42") (hook-request "[\"acme-backend\"]")]]
        (is (= 403 (first (post h "the-shared-key" body))) body)))
    (testing "500, Hydra's server_error: a body that is not JSON"
      (doseq [body ["not json" "{\"request\":"]]
        (is (= 500 (first (post h "the-shared-key" body))) body))))
  (testing "500: the admin API down"
    (with-hook [h _ "http://127.0.0.1:1" "tenant"]
      (is (= 500 (first (post h "the-shared-key" (hook-request "\"acme-backend\""))))))))

(deftest without-the-key-the-hook-refuses-and-asks-nothing
  (with-hook [h calls nil "tenant"]
    ;; a trailing space is not tried: HTTP trims it from a header's value
    (doseq [key [nil "" "the-shared-ke" "THE-SHARED-KEY" "the-shared-keyx" "x"]]
      (is (= [401 ""] (post h key (hook-request "\"acme-backend\""))) (pr-str key)))
    (is (zero? @calls) "the admin API is not called")))
