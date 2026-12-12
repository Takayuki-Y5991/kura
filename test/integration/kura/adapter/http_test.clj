(ns kura.adapter.http-test
  "The central question over HTTP, asked of the story of `kura.slice-test` and answered with its
  hand-computed figures: through the Ring handler, and through a real socket. Two tenants
  with a customer c1 each get their own figures; a tenant is found, never created, by asking."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [integrant.core :as ig]
            [kura.adapter.http :as http]
            [kura.core :as core]
            [kura.core-test :as core-test]
            [kura.demo :as demo]
            [kura.port :as port]
            [kura.slice-test :refer [date issued-10-nov issued-31-oct]]
            [kura.system :as system])
  (:import (java.net ConnectException URI)
           (java.net.http HttpClient HttpRequest HttpResponse$BodyHandlers)))

(defn- story
  "A new store whose tenant birch holds S1 of `kura.slice-test` (`demo/short-story`): c1 on Basic
  from 1 October, moved to Pro from 15 October on 10 November."
  []
  (doto (system/tenants) (-> (core/create-tenant! "birch") demo/short-story)))

(defn- read-json [s] (json/parse-string s true))
;; the expected figures as they come back through JSON: keywords as strings
(defn- as-json [x] (read-json (json/generate-string x)))

(defn- answer [handler request] (update (handler request) :body read-json))
(defn- ask
  ([handler customer query] (ask handler "birch" customer query))
  ([handler tenant customer query]
   (answer handler {:request-method :get :uri (str "/tenants/" tenant "/customers/" customer "/owed")
                    :query-string query})))

(def ^:private october-on-10-nov "start=2026-10-01&end=2026-11-01&known-on=2026-11-10")

(defn- figures [invoice] (-> (dissoc invoice :because) (update :lines (partial mapv #(dissoc % :because)))))

(deftest the-route-answers-with-the-hand-computed-figures
  (let [handler (http/handler (story))
        october "start=2026-10-01&end=2026-11-01&known-on="]
    (testing "as known on 10 November, Basic 14 days (1400) + Pro 17 days (3400) + tax 480 = 5280"
      (let [{:keys [status headers body]} (ask handler "c1" (str october "2026-11-10"))]
        (is (= 200 status))
        (is (= "application/json" (headers "Content-Type")))
        (is (= (as-json issued-10-nov) (figures (get-in body [:because :invoice]))))
        (is (= {:total 5280 :action "charge" :due 5280} (select-keys body [:total :action :due])))
        (testing "with the reasons: dates as ISO strings, keywords as strings, no ids"
          (is (= {:plan-change {:plan "pro" :from "2026-10-15" :recorded "2026-11-10"}
                  :price {:plan "pro" :yen 6200 :tax-treatment "exclusive" :from "2026-01-01" :recorded "2026-09-01"}}
                 (get-in body [:because :invoice :lines 1 :because])))
          (is (= {:percent 10 :from "2026-01-01" :recorded "2026-09-01"}
                 (get-in body [:because :invoice :because :tax-rate]))))))
    (testing "the earlier as-known date gives the earlier answer: a full month of Basic, 3410"
      (let [{:keys [status body]} (ask handler "c1" (str october "2026-10-31"))]
        (is (= 200 status))
        (is (= (as-json issued-31-oct) (figures (get-in body [:because :invoice]))))
        (is (= 3410 (:total body)))))))

(deftest a-request-it-cannot-read-is-refused-with-the-parameter-named
  (let [handler (http/handler (story))
        refused (fn [customer query] ((juxt :status (comp :error :body)) (ask handler customer query)))]
    (is (= [400 "start: missing required key"] (refused "c1" "end=2026-11-01&known-on=2026-11-10")))
    (is (= [400 "known-on: should be a date like 2026-10-01"]
           (refused "c1" "start=2026-10-01&end=2026-11-01&known-on=2026-13-01")))
    (is (= [400 "end 2026-10-01 should be after start 2026-10-01"]
           (refused "c1" "start=2026-10-01&end=2026-10-01&known-on=2026-11-10")))
    (testing "a customer not on record, or not yet on record on the as-known date"
      (is (= [404 "no customer \"nobody\" is on record as known on 2026-11-10"]
             (refused "nobody" "start=2026-10-01&end=2026-11-01&known-on=2026-11-10")))
      (is (= [404 "no customer \"c1\" is on record as known on 2026-09-30"]
             (refused "c1" "start=2026-10-01&end=2026-11-01&known-on=2026-09-30"))))
    (testing "an unknown path, and a write"
      (is (= [404 "no such path"] ((juxt :status (comp :error :body)) (answer handler {:request-method :get :uri "/customers"}))))
      (is (= [405 "only GET is answered"]
             ((juxt :status (comp :error :body)) (answer handler {:request-method :post :uri "/tenants/birch/customers/c1/owed"})))))))

(deftest a-failure-after-start-is-answered-500-without-its-cause
  ;; a peer's message can carry the database URI, password included: it must stay on stderr
  (let [ledger (reify port/Ledger (knowledge [_ _ _ _] (throw (IllegalStateException. "storage at datomic:dev://localhost:4334/kura-birch?password=kura-dev is gone"))))
        gone (reify port/Tenants (tenant-names [_] #{"birch"}) (open [_ _] ledger))
        printed (java.io.StringWriter.)
        {:keys [status body]} (binding [*err* printed]
                                (ask (http/handler gone) "c1" "start=2026-10-01&end=2026-11-01&known-on=2026-11-10"))]
    (is (= 500 status))
    (is (= {:error "the service failed to answer; the cause is in its error output"} body))
    (is (str/includes? (str printed) "IllegalStateException: storage at datomic:dev://localhost:4334/") "the cause, on stderr")
    (is (str/includes? (str printed) "\tat ") "with its stack trace"))
  (testing "an Error too, which would otherwise reach the servlet container and its HTML page"
    (let [broken (reify port/Tenants (tenant-names [_] (throw (AssertionError. "broken"))))]
      (is (= [500 "the service failed to answer; the cause is in its error output"]
             (binding [*err* (java.io.StringWriter.)]
               ((juxt :status (comp :error :body)) (ask (http/handler broken) "c1" october-on-10-nov))))))))

(deftest a-ratio-is-never-written-as-a-decimal
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A ratio reached the JSON writer: 1/3"
                        (#'http/to-json {:because {:amount 1/3}}))))

(deftest the-server-answers-on-a-socket-and-frees-it-when-halted
  (let [system (ig/init {::http/server {:tenants (story) :port 0}})
        port (::http/port (::http/server system))
        client (HttpClient/newHttpClient)
        get! #(.send client (.build (HttpRequest/newBuilder
                                     (URI. (str "http://localhost:" port "/tenants/birch/customers/c1/owed"
                                                "?start=2026-10-01&end=2026-11-01&known-on=2026-10-31"))))
                     (HttpResponse$BodyHandlers/ofString))]
    (try
      (let [response (get!)]
        (is (= 200 (.statusCode response)))
        (is (= 3410 (:total (read-json (.body response))))))
      (finally (ig/halt! system)))
    (is (thrown? ConnectException (get!)))))

(defn- raw
  "The status, content type and body of the answer to the request line, sent as it is over a
  socket, so that Jetty, not a client library, judges the path."
  [port request-line]
  (with-open [socket (java.net.Socket. "localhost" (int port))]
    (doto (.getOutputStream socket)
      (.write (.getBytes (str request-line "\r\nHost: localhost\r\nConnection: close\r\n\r\n") "ISO-8859-1"))
      (.flush))
    (let [[head body] (str/split (slurp (.getInputStream socket)) #"\r\n\r\n" 2)]
      [(parse-long (second (str/split head #" ")))
       (second (re-find #"(?im)^Content-Type: (.*)$" head))
       (read-json body)])))

(deftest what-jetty-refuses-itself-is-answered-in-the-same-json-shape
  ;; only a socket shows these: Jetty refuses them before the handler, which the tests above call
  (let [system (ig/init {::http/server {:tenants (story) :port 0}})
        port (::http/port (::http/server system))
        malformed {:error "the request is malformed, such as a path with an encoded slash, a control character, or an empty or dot segment"}]
    (try
      (doseq [path ["/tenants/a%2Fb/customers/c1/owed" "/tenants/birch%0A/customers/c1/owed"
                    "/tenants/birch%00/customers/c1/owed" "/tenants/birch/customers/%2E%2E/owed"
                    "/tenants/birch/customers//owed" "/tenants//customers/c1/owed"]]
        (is (= [400 "application/json" malformed] (raw port (str "GET " path "?" october-on-10-nov " HTTP/1.1"))) path))
      (testing "with no part of the request in the answer"
        (is (= [414 "application/json" {:error "the URI is too long"}]
               (raw port (str "GET /tenants/" (apply str (repeat 20000 "a")) "/customers/c1/owed HTTP/1.1")))))
      (testing "for any method, and for a request Jetty cannot parse at all"
        (is (= [400 "application/json" malformed] (raw port "PUT /tenants/a%2Fb/customers/c1/owed HTTP/1.1")))
        (is (= [400 "application/json" malformed] (raw port "GET /tenants HTTP/1.1\r\nBad Header"))))
      (testing "a literal dot segment reaches the handler, and no route"
        (is (= [404 "application/json" {:error "no such path"}]
               (raw port (str "GET /tenants/birch/customers/../customers/c1/owed?" october-on-10-nov " HTTP/1.1")))))
      (finally (ig/halt! system)))))

(deftest two-tenants-each-answer-from-their-own-ledger
  (let [tenants (doto (story) (-> (core/create-tenant! "acme") demo/story))
        handler (http/handler tenants)
        asked (fn [tenant] (:body (ask handler tenant "c1" october-on-10-nov)))]
    (testing "birch's c1, S1: Basic 14 days (1400) + Pro 17 days (3400) + tax 480 = 5280, none issued"
      (is (= {:total 5280 :action "charge" :due 5280} (select-keys (asked "birch") [:total :action :due])))
      (is (= 5280 (get-in (asked "birch") [:because :invoice :total]))))
    (testing "acme's c1, the demo's story: Basic 31 days 3100 + 310 = 3410, already issued, so nothing to settle"
      (is (= {:total 0 :action "none" :due 0} (select-keys (asked "acme") [:total :action :due])))
      (is (= 3410 (get-in (asked "acme") [:because :invoice :total]))))
    (testing "the credit entries under because come in recording order: made 13 September, used 1 October"
      (is (= [["made" 2626 "2026-09-13"] ["used" 2626 "2026-10-01"]]
             (map (juxt :kind :amount :recorded) (get-in (asked "acme") [:because :credits])))))))

(deftest a-tenant-is-found-never-created-by-asking
  (let [tenants (story)
        handler (http/handler tenants)
        refused (fn [tenant] ((juxt :status (comp :error :body)) (ask handler tenant "c1" october-on-10-nov)))]
    (testing "an unknown tenant is 404, and asking adds no database"
      (is (= [404 "no tenant \"ghost\""] (refused "ghost")))
      (is (= #{"birch"} (port/tenant-names tenants))))
    (testing "a name that is not a tenant name is 400, before it reaches storage"
      (doseq [bad ["Acme" "1acme" "-acme" "acme-" "a" (apply str (repeat 33 "a")) (apply str (repeat 1000 "a"))
                   "ac_me" "a.b" "BIRCH" ".." "%2E%2E"
                   ;; percent-encoded: a slash, a question mark, a newline, a NUL; Jetty refuses all
                   ;; but the question mark with its own 400 page, so the handler holds without it
                   "a%2Fb" "birch%3Fx" "birch%0A" "birch%00"
                   ;; look-alikes: a Cyrillic a, a fullwidth a
                   "%D0%B0cme" "%EF%BD%81cme"]]
        (is (= [400 (str "tenant: " (-> core/Tenant second :error/message))] (refused bad)) bad))
      (testing "an encoded slash stays inside the segment, so the route is the same and the name is refused"
        (is (= 400 (first (refused "x%2F..%2Fbirch")))))
      (testing "the name is checked after decoding: birch with an encoded b is birch"
        (is (= 200 (:status (ask handler "%62irch" "c1" october-on-10-nov)))))
      (testing "and through the core, which every caller passes, a trailing newline too"
        (doseq [bad ["acme\n" "" nil "a/b" "x?password=y" ".." "birch\u0000" "\u0430cme" "ACME" :acme
                     (apply str (repeat 33 "a"))]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Refused tenant" (core/ledger-of tenants bad)))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Refused tenant" (core/create-tenant! tenants bad)))))
      (is (= #{"birch"} (port/tenant-names tenants))))
    (testing "an empty name too, though its segment matches no route, and with an empty id, both"
      (is (= [400 (str "tenant: " (-> core/Tenant second :error/message))] (refused "")))
      (is (= [400 (str "tenant: " (-> core/Tenant second :error/message) "; customer-id: "
                       (-> core/Customer second :error/message))]
             ((juxt :status (comp :error :body)) (ask handler "" "" october-on-10-nov))))
      (testing "but not a path of another shape"
        (is (= [404 "no such path"] ((juxt :status (comp :error :body)) (answer handler {:request-method :get :uri "/tenants//customers//owed/x"}))))))
    (testing "the longest and shortest names pass"
      (is (nil? (core/ledger-of tenants (apply str "a" (repeat 31 "b")))))
      (is (nil? (core/ledger-of tenants "ab"))))))

(deftest creating-a-tenant-again-keeps-its-ledger
  (let [tenants (story)
        again (core/create-tenant! tenants "birch")]
    (is (= #{"birch"} (port/tenant-names tenants)))
    (is (= 5280 (:total (core/owed-as-known again "c1" {:start (date "2026-10-01") :end (date "2026-11-01")}
                                            (date "2026-11-10")))))))

(deftest a-customer-id-that-breaks-the-rule-is-refused
  (let [handler (http/handler (story))
        encode #(str/replace (java.net.URLEncoder/encode ^String % "UTF-8") "+" "%20")
        refused (fn [customer] ((juxt :status (comp :error :body)) (ask handler (encode customer) october-on-10-nov)))]
    (testing "with 400, before it reaches storage, the hostile-looking ones too"
      (doseq [customer (concat (remove empty? core-test/bad-ids)
                               ["c1\"" "\"] [?e :customer/id ?cid] [(ground \"c1\") ?cid" "?x" "_" "[:find ?e :where [?e]]"
                                "c1' OR '1'='1" "#=(java.lang.System/exit 0)"])]
        (is (= [400 (str "customer-id: " (-> core/Customer second :error/message))] (refused customer)) customer)))
    (testing "an empty id too, though its segment matches no route"
      (is (= [400 (str "customer-id: " (-> core/Customer second :error/message))] (refused ""))))
    (testing "every good id is only a customer not on record"
      (doseq [customer core-test/good-ids :when (not= "c1" customer)]
        (is (= 404 (first (refused customer))) customer)))))

(deftest a-hostile-customer-id-is-only-a-value
  ;; the customer id reaches Datomic only as a query input, never as part of a query; these
  ;; follow the rule, so they reach it
  (let [handler (http/handler (story))]
    (doseq [customer ["OR-1.1_--" "c1.." "find.where" "nil"]]
      (is (= [404 (str "no customer " (pr-str customer) " is on record as known on 2026-11-10")]
             ((juxt :status (comp :error :body)) (ask handler customer october-on-10-nov)))
          customer))))

(deftest a-malformed-period-costs-no-storage-call
  (let [asked (atom 0)
        counting (reify port/Tenants (tenant-names [_] (swap! asked inc) #{"birch"}) (open [_ _] (swap! asked inc) nil))]
    (is (= 400 (:status (ask (http/handler counting) "c1" "start=2026-10-01&end=2026-10-01&known-on=2026-11-10"))))
    (is (zero? @asked))))
