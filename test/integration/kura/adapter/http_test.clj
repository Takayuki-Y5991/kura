(ns kura.adapter.http-test
  "A tenant's ledger over HTTP, asked of the story of `kura.slice-test` and answered with its
  hand-computed figures: through the Ring handler, and through a real socket. Two tenants with
  the same customer id each get their own figures; the tenant is the token's alone, and is found,
  never created, by asking. Every request but the refused ones carries a token for birch, signed
  by the key of `kura.adapter.jwt-test`, with the scopes its test needs. Writes are recorded on
  today by a fixed clock: 20 November 2026, in UTC. A customer's history is told to ledger:audit
  alone."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.walk :as walk]
            [integrant.core :as ig]
            [kura.adapter.http :as http]
            [kura.adapter.jwt :as jwt]
            [kura.adapter.jwt-test :as jwt-test]
            [kura.core :as core]
            [kura.core-test :as core-test]
            [kura.demo :as demo]
            [kura.port :as port]
            [kura.slice-test :refer [date issued-10-nov issued-31-oct]]
            [kura.system :as system])
  (:import (java.net ConnectException URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)
           (java.security SecureRandom)
           (java.time Clock Instant LocalDate ZoneOffset)))

(def ^:private c1
  "The customer of the stories here, in the form the service makes."
  "cus_01JF3QA5K9D7G2H4B6C8E0S1TZ")

(defn- story
  "A new store whose tenant birch holds S1 of `kura.slice-test` (`demo/short-story`): c1 on Basic
  from 1 October, moved to Pro from 15 October on 10 November."
  []
  (let [tenants (system/tenants)]
    (binding [demo/customer c1] (demo/short-story (core/create-tenant! tenants "birch")))
    tenants))

(defn- with-acme
  "The tenants, with acme added, holding the demo's story for a customer of the same id as birch's."
  [tenants]
  (binding [demo/customer c1] (demo/story (core/create-tenant! tenants "acme")))
  tenants)

(def ^:private today "2026-11-20")
(defn- clock-at [instant] (Clock/fixed (Instant/parse instant) ZoneOffset/UTC))
(def ^:private fixed-clock (clock-at "2026-11-20T12:00:00Z"))

(defn- read-json [s] (json/parse-string s true))
;; the expected figures as they come back through JSON: keywords as strings
(defn- as-json [x] (read-json (json/generate-string x)))

(defn- handler-of
  ([tenants] (handler-of tenants {}))
  ([tenants opts]
   (http/handler (merge {:tenants tenants :caller-of (jwt-test/verifier) :clock fixed-clock
                         :new-id #(core/new-customer-id fixed-clock (SecureRandom.))}
                        opts))))

(defn- answer [handler request] (update (handler request) :body read-json))
(defn- request
  "The GET of the owed route for the customer, with the token as Bearer, if any."
  [token customer query]
  {:request-method :get :uri (str "/customers/" customer "/owed") :query-string query
   :headers (if token {"authorization" (str "Bearer " token)} {})})
(defn- ask
  "Asks with a token for birch, or with the token given."
  ([handler customer query] (ask handler (jwt-test/token "birch") customer query))
  ([handler token customer query] (answer handler (request token customer query))))
(defn- status+error [response] ((juxt :status (comp :error :body)) response))
(defn- body-of
  "A body as Ring gives it: a stream of the map as JSON, or of a string as it is."
  [body]
  (java.io.ByteArrayInputStream. (.getBytes ^String (if (string? body) body (json/generate-string body)) "UTF-8")))

(def ^:private october-on-10-nov "start=2026-10-01&end=2026-11-01&known-on=2026-11-10")

(defn- figures [invoice] (-> (dissoc invoice :because) (update :lines (partial mapv #(dissoc % :because)))))

(deftest the-route-answers-with-the-hand-computed-figures
  (let [handler (handler-of (story))
        october "start=2026-10-01&end=2026-11-01&known-on="]
    (testing "as known on 10 November, Basic 14 days (1400) + Pro 17 days (3400) + tax 480 = 5280"
      (let [{:keys [status headers body]} (ask handler c1 (str october "2026-11-10"))]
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
      (let [{:keys [status body]} (ask handler c1 (str october "2026-10-31"))]
        (is (= 200 status))
        (is (= (as-json issued-31-oct) (figures (get-in body [:because :invoice]))))
        (is (= 3410 (:total body)))))
    (testing "reading needs no scope"
      (is (= 200 (:status (ask handler (jwt-test/token "birch" "") c1 october-on-10-nov)))))))

(defn- counting
  "The tenants, counting every call to storage into the atom."
  [tenants asked]
  (reify port/Tenants
    (tenant-names [_] (swap! asked inc) (port/tenant-names tenants))
    (open [_ tenant] (swap! asked inc) (port/open tenants tenant))))

(def ^:private nobody "cus_01JF3QZZZZZZZZZZZZZZZZZZZZ")

(deftest a-request-it-cannot-read-is-refused-with-the-parameter-named
  (let [handler (handler-of (story))
        refused (fn [customer query] (status+error (ask handler customer query)))]
    (is (= [400 "start: missing required key"] (refused c1 "end=2026-11-01&known-on=2026-11-10")))
    (is (= [400 "known-on: should be a date like 2026-10-01"]
           (refused c1 "start=2026-10-01&end=2026-11-01&known-on=2026-13-01")))
    (testing "a period that is not one whole month from any day, before any storage call"
      (let [asked (atom 0)
            counted (handler-of (counting (story) asked))]
        (doseq [[start end] [["2026-10-01" "2026-10-01"] ["2026-10-01" "2026-10-31"] ["2026-10-01" "2026-11-15"]
                             ["2026-10-15" "2026-11-14"] ["2026-01-31" "2026-03-03"]]]
          (is (= [400 (str "Refused {:start " start ", :end " end "}: a period is {:start :end}, one whole month from any day,"
                           " its end the same day of the next month")]
                 (status+error (ask counted c1 (str "start=" start "&end=" end "&known-on=2026-11-10"))))))
        (is (zero? @asked)))
      (is (= 200 (first (refused c1 "start=2026-10-15&end=2026-11-15&known-on=2026-11-10"))) "a month from any day")
      (is (= 200 (first (refused c1 "start=2026-01-31&end=2026-02-28&known-on=2026-11-10"))) "31 January to 28 February"))
    (testing "a customer not on record, or not yet on record on the as-known date"
      (is (= [404 (str "no customer \"" nobody "\" is on record as known on 2026-11-10")]
             (refused nobody october-on-10-nov)))
      (is (= [404 (str "no customer \"" c1 "\" is on record as known on 2026-09-30")]
             (refused c1 "start=2026-10-01&end=2026-11-01&known-on=2026-09-30"))))
    (testing "an unknown path, and a method a path does not answer"
      (is (= [404 "no such path"] (status+error (answer handler {:request-method :get :uri "/tenants/birch/customers/c1/owed"}))))
      (doseq [[method uri] [[:post (str "/customers/" c1 "/owed")] [:get "/customers"] [:get (str "/customers/" c1 "/facts")]
                            [:delete "/customers"]]]
        (is (= [405 "this method is not answered on this path"] (status+error (answer handler {:request-method method :uri uri})))
            (str method " " uri))))))

(deftest a-failure-after-start-is-answered-500-without-its-cause
  ;; a peer's message can carry the database URI, password included: it must stay on stderr
  (let [ledger (reify port/Ledger (knowledge [_ _ _ _] (throw (IllegalStateException. "storage at datomic:dev://localhost:4334/kura-birch?password=kura-dev is gone")))
                 (acting-as [this _] this))
        gone (reify port/Tenants (tenant-names [_] #{"birch"}) (open [_ _] ledger))
        printed (java.io.StringWriter.)
        {:keys [status body]} (binding [*err* printed]
                                (ask (handler-of gone) c1 "start=2026-10-01&end=2026-11-01&known-on=2026-11-10"))]
    (is (= 500 status))
    (is (= {:error "the service failed to answer; the cause is in its error output"} body))
    (is (str/includes? (str printed) "IllegalStateException: storage at datomic:dev://localhost:4334/") "the cause, on stderr")
    (is (str/includes? (str printed) "\tat ") "with its stack trace"))
  (testing "an ex-info from elsewhere is a failure, whatever its data: only the core's refusals have a status"
    (let [foreign (reify port/Tenants (tenant-names [_] (throw (ex-info "conflict in a library" {:kind :conflict :type :conflict}))))]
      (is (= 500 (binding [*err* (java.io.StringWriter.)] (:status (ask (handler-of foreign) c1 october-on-10-nov)))))))
  (testing "an Error too, which would otherwise reach the servlet container and its HTML page"
    (let [broken (reify port/Tenants (tenant-names [_] (throw (AssertionError. "broken"))))]
      (is (= [500 "the service failed to answer; the cause is in its error output"]
             (binding [*err* (java.io.StringWriter.)]
               (status+error (ask (handler-of broken) c1 october-on-10-nov))))))))

(deftest a-ratio-is-never-written-as-a-decimal
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A ratio reached the JSON writer: 1/3"
                        (#'http/to-json {:because {:amount 1/3}}))))

(defn- server
  "The server on a free port, its request log's lines given to log, by default dropped."
  ([tenants] (server tenants (fn [_])))
  ([tenants log] (ig/init {::http/server {:tenants tenants :caller-of (jwt-test/verifier) :port 0 :log log}})))

(deftest the-server-answers-on-a-socket-and-frees-it-when-halted
  (let [system (server (story))
        port (::http/port (::http/server system))
        client (HttpClient/newHttpClient)
        send! #(.send client (cond-> %2 %1 (.header "Authorization" (str "Bearer " %1)) true .build)
                      (HttpResponse$BodyHandlers/ofString))
        get! #(send! % (HttpRequest/newBuilder (URI. (str "http://localhost:" port "/customers/" c1 "/owed"
                                                          "?start=2026-10-01&end=2026-11-01&known-on=2026-10-31"))))]
    (try
      (let [response (get! (jwt-test/token "birch"))]
        (is (= 200 (.statusCode response)))
        (is (= 3410 (:total (read-json (.body response))))))
      (testing "and without a token, 401 with the challenge"
        (let [response (get! nil)]
          (is (= 401 (.statusCode response)))
          (is (= "Bearer" (.orElse (.firstValue (.headers response) "WWW-Authenticate") nil)))
          (is (= {:error "a Bearer access token is required"} (read-json (.body response))))))
      (testing "a sign-up on the server's own clock, today in UTC, under a new id"
        (let [today (str (LocalDate/now ZoneOffset/UTC))
              response (send! (jwt-test/token "birch" "ledger:write")
                              (.POST (HttpRequest/newBuilder (URI. (str "http://localhost:" port "/customers")))
                                     (HttpRequest$BodyPublishers/ofString (json/generate-string {:plan "basic" :from today}))))
              body (read-json (.body response))]
          (is (= 201 (.statusCode response)))
          (is (re-matches #"cus_[0-9A-Z]{26}" (:customer-id body)))
          (is (= today (:recorded-on body)))))
      (finally (ig/halt! system)))
    (is (thrown? ConnectException (get! nil)))))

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
  (let [system (server (story))
        port (::http/port (::http/server system))
        malformed {:error "the request is malformed, such as a path with an encoded slash, a control character, or an empty or dot segment"}]
    (try
      (doseq [path ["/customers/a%2Fb/owed" "/customers/c1%0A/owed" "/customers/c1%00/owed"
                    "/customers/%2E%2E/owed" "/customers//owed"]]
        (is (= [400 "application/json" malformed] (raw port (str "GET " path "?" october-on-10-nov " HTTP/1.1"))) path))
      (testing "with no part of the request in the answer"
        (is (= [414 "application/json" {:error "the URI is too long"}]
               (raw port (str "GET /customers/" (apply str (repeat 20000 "a")) "/owed HTTP/1.1")))))
      (testing "for any method, and for a request Jetty cannot parse at all"
        (is (= [400 "application/json" malformed] (raw port "PUT /customers/a%2Fb/owed HTTP/1.1")))
        (is (= [400 "application/json" malformed] (raw port "GET /customers HTTP/1.1\r\nBad Header"))))
      (testing "a literal dot segment reaches the handler, and no route"
        (is (= [404 "application/json" {:error "no such path"}]
               (raw port (str "GET /customers/../customers/" c1 "/owed?" october-on-10-nov " HTTP/1.1")))))
      (finally (ig/halt! system)))))

(deftest two-tenants-each-answer-from-their-own-ledger
  (let [handler (handler-of (with-acme (story)))
        asked (fn [tenant] (:body (ask handler (jwt-test/token tenant) c1 october-on-10-nov)))]
    (testing "birch's c1, S1: Basic 14 days (1400) + Pro 17 days (3400) + tax 480 = 5280, none issued"
      (is (= {:total 5280 :action "charge" :due 5280} (select-keys (asked "birch") [:total :action :due])))
      (is (= 5280 (get-in (asked "birch") [:because :invoice :total]))))
    (testing "acme's c1, the demo's story: Basic 31 days 3100 + 310 = 3410, already issued, so nothing to settle"
      (is (= {:total 0 :action "none" :due 0} (select-keys (asked "acme") [:total :action :due])))
      (is (= 3410 (get-in (asked "acme") [:because :invoice :total]))))
    (testing "the credit entries under because come in recording order: made 13 September, used 1 October"
      (is (= [["made" 2626 "2026-09-13"] ["used" 2626 "2026-10-01"]]
             (map (juxt :kind :amount :recorded) (get-in (asked "acme") [:because :credits])))))))

(deftest a-good-token-for-a-tenant-not-here-is-403-and-creates-none
  (let [tenants (story)
        handler (handler-of tenants)
        refused [403 "the access token names a tenant this service does not have"]]
    (testing "for a read and for a write, the same answer"
      (is (= refused (status+error (ask handler (jwt-test/token "ghost") c1 october-on-10-nov))))
      (is (= refused (status+error (answer handler {:request-method :post :uri "/customers"
                                                    :headers {"authorization" (str "Bearer " (jwt-test/token "ghost" "ledger:write"))}
                                                    :body (body-of {:plan "basic" :from today})})))))
    (testing "a tenant claim that breaks the name rule names no tenant either, and reaches no storage"
      (let [asked (atom 0)]
        (doseq [claim ["Birch" "a" "birch\n" "x?password=y"]]
          (is (= refused (status+error (ask (handler-of (counting tenants asked)) (jwt-test/token claim) c1 october-on-10-nov)))
              claim))
        (is (zero? @asked))))
    (is (= #{"birch"} (port/tenant-names tenants)) "asking adds no database")
    (testing "and through the core, which every caller passes, a name that breaks the rule is refused"
      (doseq [bad ["acme\n" "" nil "a/b" "x?password=y" ".." "birch\u0000" "аcme" "ACME" :acme
                   (apply str (repeat 33 "a"))]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Refused tenant" (core/ledger-of tenants bad)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Refused tenant" (core/create-tenant! tenants bad))))
      (is (= #{"birch"} (port/tenant-names tenants))))
    (testing "the longest and shortest names pass"
      (is (nil? (core/ledger-of tenants (apply str "a" (repeat 31 "b")))))
      (is (nil? (core/ledger-of tenants "ab"))))))

(deftest creating-a-tenant-again-keeps-its-ledger
  (let [tenants (story)
        again (core/create-tenant! tenants "birch")]
    (is (= #{"birch"} (port/tenant-names tenants)))
    (is (= 5280 (:total (core/owed-as-known again c1 {:start (date "2026-10-01") :end (date "2026-11-01")}
                                            (date "2026-11-10")))))))

(deftest a-customer-id-is-cus-and-a-ulid-on-every-route
  (let [handler (handler-of (story))
        token (jwt-test/token "birch" "ledger:write ledger:backdate")
        encode #(str/replace (java.net.URLEncoder/encode ^String % "UTF-8") "+" "%20")
        message (str "customer-id: " (-> core/CustomerId second :error/message))
        refused (fn [customer]
                  [(status+error (ask handler (encode customer) october-on-10-nov))
                   (status+error (answer handler {:request-method :post :uri (str "/customers/" (encode customer) "/facts")
                                                  :headers {"authorization" (str "Bearer " token)}
                                                  :body (body-of {:fact "cancellation" :from today :reason "customer-request"})}))
                   (status+error (answer handler {:request-method :get :uri (str "/customers/" (encode customer) "/history")
                                                  :headers {"authorization" (str "Bearer " (jwt-test/token "birch" "ledger:audit"))}}))
                   (status+error (answer handler {:request-method :post :uri (str "/customers/" (encode customer) "/issued")
                                                  :headers {"authorization" (str "Bearer " (jwt-test/token "birch" "ledger:issue"))}
                                                  :body (body-of {:start "2026-10-01" :end "2026-11-01"})}))])]
    (testing "with 400, before it reaches storage: ids the core takes, lower case, I L O U, a first digit over 7"
      (doseq [customer (concat (remove empty? core-test/bad-ids) (remove #(re-matches (last core/CustomerId) %) core-test/good-ids)
                               ["cus_01jf3qa5k9d7g2h4b6c8e0s1tz" "cus_01JF3QA5K9D7G2H4B6C8E0S1TI" "cus_81JF3QA5K9D7G2H4B6C8E0S1TZ"
                                "cus_01JF3QA5K9D7G2H4B6C8E0S1T" "cus_01JF3QA5K9D7G2H4B6C8E0S1TZZ" "CUS_01JF3QA5K9D7G2H4B6C8E0S1TZ"
                                "cus_01JF3QA5K9D7G2H4B6C8E0S1TZ\n" "\"] [?e :customer/id ?cid]" "#=(java.lang.System/exit 0)"])]
        (is (= [[400 message] [400 message] [400 message] [400 message]] (refused customer)) customer)))
    (testing "an empty id too, though its segment matches no route"
      (is (= [[400 message] [400 message] [400 message] [400 message]] (refused ""))))
    (testing "an id of the form, not on record, is only a customer not on record"
      (is (= 404 (ffirst (refused nobody)))))))

(deftest a-malformed-period-costs-no-storage-call
  (let [asked (atom 0)
        counting (reify port/Tenants (tenant-names [_] (swap! asked inc) #{"birch"}) (open [_ _] (swap! asked inc) nil))]
    (is (= 400 (:status (ask (handler-of counting) c1 "start=2026-10-01&end=2026-10-01&known-on=2026-11-10"))))
    (is (zero? @asked))))

;; who sent the request

(deftest a-request-without-a-token-is-401-and-costs-no-storage-call
  (let [asked (atom 0)
        handler (handler-of (counting (story) asked))
        required {:status 401 :headers {"Content-Type" "application/json" "WWW-Authenticate" "Bearer"}
                  :body {:error "a Bearer access token is required"}}]
    (doseq [authorization [nil "" "Bearer" "Bearer " "Basic YWNtZTpzZWNyZXQ=" (jwt-test/token "birch")]]
      (is (= required (answer handler (cond-> (request nil c1 october-on-10-nov)
                                        authorization (assoc-in [:headers "authorization"] authorization))))
          (pr-str authorization)))
    (testing "before the parameters are read: a malformed request without a token is 401 too, a write too"
      (is (= 401 (:status (ask handler nil "c 1" "start=x"))))
      (is (= 401 (:status (answer handler {:request-method :post :uri "/customers" :body (body-of "not json")})))))
    (is (zero? @asked))))

(deftest a-token-that-is-not-good-is-401-says-not-why-and-is-never-printed
  (let [asked (atom 0)
        handler (handler-of (counting (story) asked))]
    (doseq [[what token] (jwt-test/bad-tokens "birch")]
      (let [out (java.io.StringWriter.)
            response (binding [*out* out *err* out] (handler (request token c1 october-on-10-nov)))]
        (is (= {:status 401 :headers {"Content-Type" "application/json" "WWW-Authenticate" "Bearer"}
                :body "{\"error\":\"the access token is not valid\"}"}
               response)
            what)
        (is (= "" (str out)) (str what ": nothing printed, so no token in a log"))))
    (is (zero? @asked))
    (testing "the bearer scheme is case-insensitive, and a token naming no tenant or two is not good"
      (is (= 200 (:status (handler (assoc-in (request nil c1 october-on-10-nov)
                                             [:headers "authorization"] (str "bearer " (jwt-test/token "birch")))))))
      (doseq [tenant ["" ["birch" "acme"]]]
        (is (= 401 (:status (ask handler (jwt-test/signed (assoc (jwt-test/claims "birch") "tenant" tenant))
                                 c1 october-on-10-nov)))
            (pr-str tenant))))))

(deftest an-issuer-whose-key-set-cannot-be-fetched-is-503
  (let [asked (atom 0)
        handler (http/handler {:tenants (counting (story) asked)
                               :caller-of (jwt/verifier {:issuer jwt-test/issuer :audience jwt-test/audience
                                                         :jwks jwt-test/key-set-down :tenant-claim "tenant"})})
        token (jwt-test/token "birch")]
    (doseq [[method uri] [[:get (str "/customers/" c1 "/owed")] [:post (str "/customers/" c1 "/facts")]
                          [:post "/customers"] [:post (str "/customers/" c1 "/issued")] [:post "/rules"]]]
      (let [err (java.io.StringWriter.)
            response (binding [*err* err] (handler (assoc (request token c1 october-on-10-nov) :request-method method :uri uri)))]
        (is (= {:status 503 :headers {"Content-Type" "application/json"}
                :body "{\"error\":\"a service this one depends on is unavailable; try again later\"}"}
               response)
            (str method " " uri))
        (is (str/includes? (str err) "KeySourceException: the issuer is unreachable") "the cause, on stderr")
        (is (not (str/includes? (str err) token)) "and no token")))
    (is (zero? @asked))))

(deftest the-tenant-comes-from-the-token-alone
  (let [handler (handler-of (with-acme (story)))
        birch (jwt-test/claims "birch")
        total (fn [token & {:keys [headers query]}]
                (:total (:body (answer handler (-> (request token c1 (str october-on-10-nov query))
                                                   (update :headers merge headers))))))]
    (testing "the same customer id answers each tenant's own figures: birch 5280, acme 0"
      (is (= 5280 (total (jwt-test/token "birch"))))
      (is (= 0 (total (jwt-test/token "acme")))))
    (testing "a birch token, with acme written wherever a caller can write it, reads birch"
      (is (= 5280 (total (jwt-test/token "birch") :headers {"x-tenant" "acme" "tenant" "acme" "x-forwarded-user" "acme"})))
      (is (= 5280 (total (jwt-test/token "birch") :query "&tenant=acme&caller=acme&kura.adapter.http/caller=acme")))
      (testing "or in claims of the token other than its tenant claim"
        (is (= 5280 (total (jwt-test/signed (assoc birch "scope" "tenant:acme" "sub" "acme" "client_id" "acme"
                                                   "ext" {"tenant" "acme"} "https://kura.example/tenant" "acme"
                                                   "aud" ["kura" "acme"])))))))
    (testing "two tokens in one Authorization header open nothing"
      (is (= 401 (:status (answer handler (request (str (jwt-test/token "birch") ", Bearer " (jwt-test/token "acme")) c1 october-on-10-nov))))))
    (testing "a caller set on the request before the check is replaced by the token's"
      (is (= 5280 (:total (:body (answer handler (assoc (request (jwt-test/token "birch") c1 october-on-10-nov)
                                                        ::http/caller {:tenant "acme" :scopes #{}})))))))))

;; writes

(defn- post-request
  "A POST of the body (a map, written as JSON, or a string as it is) to the path, with a token for
  birch with the scope given."
  [scope path body]
  {:request-method :post :uri path
   :headers {"authorization" (str "Bearer " (jwt-test/token "birch" scope))}
   :body (body-of body)})
(defn- post [handler scope path body] (answer handler (post-request scope path body)))

(def ^:private writer "ledger:write")
(def ^:private backdater "ledger:write ledger:backdate")
(defn- facts-of [customer] (str "/customers/" customer "/facts"))

(defn- owed-lines
  "The plans and days of the customer's invoice for the period, as known on today."
  [handler customer start end]
  (let [{:keys [status body]} (ask handler customer (str "start=" start "&end=" end "&known-on=" today))]
    (is (= 200 status))
    (mapv (juxt :plan :days) (get-in body [:because :invoice :lines]))))

(deftest a-sign-up-makes-a-customer-under-a-new-id
  (let [handler (handler-of (story))
        {:keys [status body]} (post handler writer "/customers" {:plan "basic" :from today})]
    (is (= 201 status))
    (is (re-matches #"cus_[0-7][0-9A-HJKMNP-TV-Z]{25}" (:customer-id body)))
    (is (= today (:recorded-on body)) "recorded on today by the server's clock")
    (testing "and owed answers the plan's charge: a full month of Basic, 3100 + 310 tax"
      (let [{:keys [status body]} (ask handler (:customer-id body) (str "start=" today "&end=2026-12-20&known-on=" today))]
        (is (= 200 status))
        (is (= {:total 3410 :action "charge" :due 3410} (select-keys body [:total :action :due])))))
    (testing "two sign-ups, two customers"
      (is (not= (:customer-id body) (:customer-id (:body (post handler writer "/customers" {:plan "basic" :from today}))))))
    (testing "a first day before today needs ledger:backdate too"
      (is (= 201 (:status (post handler backdater "/customers" {:plan "pro" :from "2026-11-01"})))))))

(deftest a-later-fact-is-recorded-and-owed-reflects-it-at-once
  (let [handler (handler-of (story))
        recorded (fn [scope fact] (let [{:keys [status body]} (post handler scope (facts-of c1) fact)]
                                    (is (= 200 status) (pr-str body))
                                    body))]
    (is (= [["pro" 30]] (owed-lines handler c1 "2026-11-01" "2026-12-01")))
    (testing "a plan change from today"
      (is (= {:recorded-on today :fact {:fact "plan-change" :plan "basic" :from today :customer c1}}
             (recorded writer {:fact "plan-change" :plan "basic" :from today})))
      (is (= [["pro" 19] ["basic" 11]] (owed-lines handler c1 "2026-11-01" "2026-12-01"))))
    (testing "the same natural key corrects it"
      (recorded writer {:fact "plan-change" :plan "pro" :from today})
      (is (= [["pro" 19] ["pro" 11]] (owed-lines handler c1 "2026-11-01" "2026-12-01"))))
    (testing "a moved plan change, backdated: Pro from 20 October, not 15"
      (recorded backdater {:fact "plan-change-moved" :from "2026-10-15" :to "2026-10-20"})
      (is (= [["basic" 19] ["pro" 12]] (owed-lines handler c1 "2026-10-01" "2026-11-01"))))
    (testing "a discount, from December: half of 6200 + tax"
      (recorded writer {:fact "discount" :percent 50 :from "2026-12-01" :until "2027-01-01"})
      (is (= 3410 (:total (:body (ask handler c1 (str "start=2026-12-01&end=2027-01-01&known-on=" today)))))))
    (testing "a cancellation from 25 November: November is kept whole, December has nothing to bill"
      (recorded writer {:fact "cancellation" :from "2026-11-25" :reason "customer-request"})
      (is (= [["pro" 19] ["pro" 11]] (owed-lines handler c1 "2026-11-01" "2026-12-01")))
      (is (= [] (owed-lines handler c1 "2026-12-01" "2027-01-01"))))))

(deftest a-cancelled-customer-returns-by-a-new-sign-up-under-a-new-id
  (let [handler (handler-of (story))]
    (is (= 200 (:status (post handler writer (facts-of c1) {:fact "cancellation" :from today :reason "customer-request"}))))
    (testing "a plan change for the cancelled id is refused"
      (is (= [409 (str "Refused {:fact :plan-change, :plan :pro, :from " today ", :customer \"" c1 "\"}: " c1
                       " is cancelled from " today ", and a cancellation is final: a plan change, or either day of a move,"
                       " is dated before it; withdraw the cancellation if the customer goes on without a gap,"
                       " or sign them up again as a new customer")]
             (status+error (post handler writer (facts-of c1) {:fact "plan-change" :plan "pro" :from today})))))
    (testing "a sign-up makes a new id, billed in full; the old id owes nothing from today"
      (let [{:keys [status body]} (post handler writer "/customers" {:plan "pro" :from today})]
        (is (= 201 status))
        (is (not= c1 (:customer-id body)))
        (is (= [["pro" 30]] (owed-lines handler (:customer-id body) today "2026-12-20")))
        (is (= 6820 (:total (:body (ask handler (:customer-id body) (str "start=" today "&end=2026-12-20&known-on=" today))))))
        (is (= [] (owed-lines handler c1 today "2026-12-20")))
        (is (= [] (owed-lines handler c1 "2026-12-20" "2027-01-20")))))))

(deftest a-withdrawn-cancellation-lets-the-same-id-go-on
  (let [handler (handler-of (story))]
    (is (= 200 (:status (post handler writer (facts-of c1) {:fact "cancellation" :from today :reason "customer-request"}))))
    (is (= [] (owed-lines handler c1 today "2026-12-20")))
    (is (= {:recorded-on today :fact {:fact "cancellation-withdrawn" :from today :customer c1}}
           (:body (post handler writer (facts-of c1) {:fact "cancellation-withdrawn" :from today}))))
    (testing "sent again: 409, no cancellation is on its day any more"
      (is (= [409 (str "Refused {:fact :cancellation-withdrawn, :from " today ", :customer \"" c1 "\"}: " c1
                       " has no cancellation from " today " to withdraw")]
             (status+error (post handler writer (facts-of c1) {:fact "cancellation-withdrawn" :from today})))))
    (testing "a plan change for the id is taken, and owed reflects it: Pro in full, 6200 + 620"
      (is (= 200 (:status (post handler writer (facts-of c1) {:fact "plan-change" :plan "pro" :from today}))))
      (is (= [["pro" 30]] (owed-lines handler c1 today "2026-12-20")))
      (is (= 6820 (:total (:body (ask handler c1 (str "start=" today "&end=2026-12-20&known-on=" today)))))))))

(deftest the-recorded-date-is-today-in-utc
  ;; 23:30 UTC on the 19th is 08:30 on the 20th in Tokyo: the service's today is still the 19th
  (let [handler (handler-of (story) {:clock (clock-at "2026-11-19T23:30:00Z")})]
    (is (= "2026-11-19" (:recorded-on (:body (post handler writer (facts-of c1) {:fact "plan-change" :plan "basic" :from "2026-11-19"})))))
    (testing "so the 19th is not yet the past: ledger:write alone may record it, and the 18th needs ledger:backdate"
      (is (= 403 (:status (post handler writer (facts-of c1) {:fact "plan-change" :plan "basic" :from "2026-11-18"})))))))

(deftest recording-needs-its-scopes-before-any-storage-call
  (let [asked (atom 0)
        handler (handler-of (counting (story) asked))
        refused (fn [scope path body] (status+error (post handler scope path body)))]
    (testing "ledger:write for any fact"
      (doseq [scope ["" "ledger:read" "ledger:backdate" "ledger:writer"]]
        (is (= [403 (str "the caller lacks the scope ledger:write to record this fact on " today)]
               (refused scope "/customers" {:plan "basic" :from today}))
            scope)
        (is (= 403 (first (refused scope (facts-of c1) {:fact "cancellation" :from "2026-12-01" :reason "customer-request"}))))))
    (testing "ledger:backdate as well for a fact reaching before today, a move's :to too"
      (is (= [403 (str "the caller lacks the scope ledger:backdate to record this fact on " today)]
             (refused writer "/customers" {:plan "basic" :from "2026-11-19"})))
      (is (= [403 (str "the caller lacks the scope ledger:backdate and ledger:write to record this fact on " today)]
             (refused "" (facts-of c1) {:fact "discount" :percent 10 :from "2026-11-01" :until "2026-12-01"})))
      (is (= 403 (first (refused writer (facts-of c1) {:fact "plan-change-moved" :from "2026-12-01" :to "2026-11-01"}))))
      (is (= 403 (first (refused writer (facts-of c1) {:fact "cancellation-withdrawn" :from "2026-11-19"})))
          "a withdrawal of a cancellation already in effect"))
    (is (zero? @asked))))

(deftest a-body-that-is-not-a-fact-of-the-allowed-kinds-is-400
  (let [handler (handler-of (story))
        refused (fn [path body] (status+error (post handler backdater path body)))]
    (testing "longer than 16384 bytes: 413, before it is parsed"
      (is (= [413 "the body is longer than 16384 bytes"]
             (refused "/customers" (str "{\"plan\": \"basic\", \"from\": \"" today "\", \"x\": \"" (apply str (repeat 16400 "a")) "\"}"))))
      (is (= 400 (first (refused "/customers" (str "{\"x\": \"" (apply str (repeat 16000 "a")) "\"}"))))
          "and a long one within it is read"))
    (testing "whatever its content type: curl's -d sends a JSON body as a form"
      (is (= 201 (:status (answer handler (assoc-in (post-request writer "/customers" {:plan "basic" :from today})
                                                    [:headers "content-type"] "application/x-www-form-urlencoded"))))))
    (testing "not a JSON object"
      (doseq [body ["" "not json" "[1,2]" "\"basic\"" "{\"plan\": "]]
        (is (= [400 "the body should be a JSON object"] (refused "/customers" body)) body)))
    (testing "with the core's message"
      (is (re-find #"^Refused .*:plan \[\"missing required key\"\]" (second (refused "/customers" {:from today}))))
      (is (re-find #"^Refused .*:from \[\"should be a java.time.LocalDate\"\]" (second (refused "/customers" {:plan "basic" :from "20 November"}))))
      (is (re-find #"the customer's id is made here" (second (refused "/customers" {:plan "basic" :from today :customer c1}))))
      (doseq [fact [{:fact "price" :plan "basic" :yen 1 :from today :tax-treatment "exclusive"}
                    {:fact "sign-up" :plan "basic" :from today}
                    {:fact "plan-change" :plan "basic" :from today :customer c1}
                    {:plan "basic" :from today}]]
        (is (re-find #"a later fact is a map whose :fact is one of \[:plan-change :plan-change-moved :cancellation :cancellation-withdrawn :discount\]"
                     (second (refused (facts-of c1) fact)))
            (pr-str fact)))
      (is (re-find #":reason \[\"should be either :customer-request, :policy-violation or :payment-failed\"\]"
                   (second (refused (facts-of c1) {:fact "cancellation" :from today :reason "moved-away"}))))
      (is (re-find #":until 2026-12-01 is not after :from 2026-12-01"
                   (second (refused (facts-of c1) {:fact "discount" :percent 10 :from "2026-12-01" :until "2026-12-01"})))))
    (is (every? #(= 400 (first %)) [(refused (facts-of c1) {:fact "discount" :percent 1.5 :from today :until "2027-01-01"})]))))

(deftest a-fact-about-a-customer-not-on-record-is-404
  (let [handler (handler-of (story))]
    (doseq [fact [{:fact "plan-change" :plan "pro" :from today}
                  {:fact "plan-change-moved" :from today :to "2026-12-01"}
                  {:fact "cancellation" :from today :reason "customer-request"}
                  {:fact "cancellation-withdrawn" :from today}
                  {:fact "discount" :percent 10 :from today :until "2027-01-01"}]]
      (is (= [404 (str "no customer \"" nobody "\" is on record; record a :sign-up first")]
             (update (status+error (post handler writer (facts-of nobody) fact)) 1 #(second (re-find #": (no customer .*)$" %))))
          (:fact fact)))))

(deftest a-fact-that-contradicts-the-record-is-409
  (let [tenants (story)
        handler (handler-of tenants)
        refused (fn [fact] (status+error (post handler backdater (facts-of c1) fact)))]
    ;; October issued to c1 on 15 November, before today
    (core/issue! (core/ledger-of tenants "birch") (date "2026-11-15") c1 {:start (date "2026-10-01") :end (date "2026-11-01")})
    (testing "a cancellation that would empty an issued period"
      (let [[status message] (refused {:fact "cancellation" :from "2026-10-01" :reason "customer-request"})]
        (is (= 409 status))
        (is (re-find #"periods from \(2026-10-01\) are already issued to cus_" message))))
    (testing "a discount that would change one"
      (let [[status message] (refused {:fact "discount" :percent 10 :from "2026-10-01" :until "2026-11-01"})]
        (is (= 409 status))
        (is (re-find #"it would change the discount of periods from \(2026-10-01\)" message))))
    (testing "a move onto a day taken, or of a plan change not on record"
      (is (= 409 (first (refused {:fact "plan-change-moved" :from "2026-10-15" :to "2026-10-01"}))))
      (is (= 409 (first (refused {:fact "plan-change-moved" :from "2026-10-16" :to "2026-12-01"})))))
    (testing "a sign-up on a day taken, when the new id is one on record"
      (let [[status message] (status+error (post (handler-of tenants {:new-id (constantly c1)}) backdater "/customers"
                                                 {:plan "pro" :from "2026-10-01"}))]
        (is (= 409 status))
        (is (re-find #"already has a plan change from 2026-10-01" message))))))

;; a sign-up sent again under an Idempotency-Key

(defn- sign-up-with
  "The answer to a sign-up of the body with the Idempotency-Key, if any, as the tenant's caller with
  the scope given."
  [handler {:keys [tenant scope key] :or {tenant "birch" scope writer}} body]
  (answer handler (cond-> {:request-method :post :uri "/customers"
                           :headers {"authorization" (str "Bearer " (jwt-test/token tenant scope))}
                           :body (body-of body)}
                    key (assoc-in [:headers "idempotency-key"] key))))

(defn- counted-ids
  "A generator of ids cus_01JF3R00000000000000000001, ...02 and so on."
  []
  (let [n (atom 0)] #(format "cus_01JF3R%020d" (swap! n inc))))
(defn- nth-id [n] (format "cus_01JF3R%020d" n))

(deftest a-sign-up-sent-again-under-its-key-is-answered-as-the-first-time
  (let [tenants (story)
        handler (handler-of tenants {:new-id (counted-ids)})
        basic {:plan "basic" :from today}
        first-time (sign-up-with handler {:key "order-42"} basic)
        ledger (core/ledger-of tenants "birch")]
    (is (= 201 (:status first-time)))
    (is (= {:customer-id (nth-id 1) :recorded-on today} (:body first-time)))
    (testing "201 again, with the same id and recorded date"
      (is (= first-time (sign-up-with handler {:key "order-42"} basic))))
    (testing "one customer: the id made for the second is not on record"
      (is (core/on-record? ledger (nth-id 1) (date today)))
      (is (not (core/on-record? ledger (nth-id 2) (date today)))))
    (testing "the next UTC day too, with the first day's date, though its first day is now before today"
      (let [tomorrow (handler-of tenants {:new-id (counted-ids) :clock (clock-at "2026-11-21T00:00:01Z")})]
        (is (= first-time (sign-up-with tomorrow {:key "order-42"} basic)) "ledger:write alone")
        (is (= first-time (sign-up-with tomorrow {:key "order-42" :scope backdater} basic)))))))

(deftest the-same-key-with-another-sign-up-is-409-and-records-nothing
  (let [tenants (story)
        handler (handler-of tenants {:new-id (counted-ids)})
        ledger (core/ledger-of tenants "birch")]
    (sign-up-with handler {:key "order-42"} {:plan "basic" :from today})
    (doseq [[n other] [[2 {:plan "pro" :from today}] [3 {:plan "basic" :from "2026-11-21"}]]]
      (let [{:keys [status body]} (sign-up-with handler {:key "order-42"} other)]
        (is (= 409 status) (pr-str other))
        (is (re-find #"the idempotency key was used for another sign-up, \{:plan :basic, :from 2026-11-20\}" (:error body)))
        (is (not (core/on-record? ledger (nth-id n) (date "2026-11-21"))) "nothing recorded")))))

(deftest a-retry-is-compared-with-what-was-first-sent-not-with-the-ledger-now
  (let [handler (handler-of (story) {:new-id (counted-ids)})
        basic {:plan "basic" :from today}
        first-time (sign-up-with handler {:key "order-42"} basic)
        id (get-in first-time [:body :customer-id])]
    ;; the plan of the sign-up corrected: a plan change with its natural key
    (is (= 200 (:status (post handler writer (facts-of id) {:fact "plan-change" :plan "pro" :from today}))))
    (is (= [["pro" 30]] (owed-lines handler id today "2026-12-20")))
    (testing "a late retry of the original sign-up is still the first answer, and the correction stands"
      (is (= first-time (sign-up-with handler {:key "order-42"} basic)))
      (is (= [["pro" 30]] (owed-lines handler id today "2026-12-20"))))))

(deftest a-key-belongs-to-one-tenant
  (let [handler (handler-of (with-acme (story)) {:new-id (counted-ids)})
        birch (sign-up-with handler {:key "order-42"} {:plan "basic" :from today})
        acme (sign-up-with handler {:tenant "acme" :key "order-42"} {:plan "pro" :from today})]
    (is (= [201 201] (map :status [birch acme])))
    (is (= [(nth-id 1) (nth-id 2)] (map (comp :customer-id :body) [birch acme])) "a new sign-up under acme")))

(deftest the-key-is-optional-and-follows-its-rule
  (let [tenants (story)
        handler (handler-of tenants {:new-id (counted-ids)})
        basic {:plan "basic" :from today}]
    (testing "without it, each sign-up is a new customer"
      (is (= [(nth-id 1) (nth-id 2)] (map #(get-in (sign-up-with handler {} %) [:body :customer-id]) [basic basic]))))
    (testing "1 to 255 printable ASCII characters, a space too"
      (doseq [key ["a" "order 42" "~!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}" (apply str (repeat 255 "k"))]]
        (is (= 201 (:status (sign-up-with handler {:key key} basic))) key)))
    (testing "anything else is 400, before any storage call"
      (let [asked (atom 0)
            counted (handler-of (counting tenants asked))]
        (doseq [key ["" (apply str (repeat 256 "k")) "ключ" "order\t42" "order\u000042" "café"]]
          (is (= [400 "the Idempotency-Key header should be 1 to 255 printable ASCII characters"]
                 (status+error (sign-up-with counted {:key key} basic)))
              (pr-str key)))
        (is (zero? @asked))))))

(deftest a-key-spares-the-backdate-scope-only-for-a-sign-up-already-recorded
  ;; author, 2026-12-13: a retry across UTC midnight is answered as the first time
  (let [tenants (story)
        new-id (counted-ids)
        tomorrow (handler-of tenants {:new-id new-id :clock (clock-at "2026-11-21T00:00:01Z")})
        ledger (core/ledger-of tenants "birch")
        first-time (sign-up-with (handler-of tenants {:new-id new-id}) {:key "order-42"} {:plan "basic" :from today})]
    (testing "a new sign-up reaching before today under an unused key still needs ledger:backdate, and records nothing"
      (is (= [403 "the caller lacks the scope ledger:backdate to record this fact on 2026-11-21"]
             (status+error (sign-up-with tomorrow {:key "order-43"} {:plan "basic" :from today}))))
      (is (= (nth-id 1) (get-in first-time [:body :customer-id])))
      (is (not (core/on-record? ledger (nth-id 2) (date "2026-11-21"))))
      (is (nil? (port/sign-up-under ledger "order-43")) "the key stays unused"))
    (testing "other details under a used key are 409 for a caller without ledger:backdate"
      (is (= 409 (:status (sign-up-with tomorrow {:key "order-42"} {:plan "pro" :from today}))))
      (is (= 409 (:status (sign-up-with tomorrow {:key "order-42"} {:plan "basic" :from "2026-11-19"})))))
    (testing "without ledger:write, 403 before any storage call, key or not"
      (let [asked (atom 0)
            counted (handler-of (counting tenants asked) {:clock (clock-at "2026-11-21T00:00:01Z")})]
        (doseq [key ["order-42" "order-44" nil]]
          (is (= [403 "the caller lacks the scope ledger:write to record this fact on 2026-11-21"]
                 (status+error (sign-up-with counted {:key key :scope "ledger:backdate"} {:plan "basic" :from "2026-11-21"})))
              (pr-str key)))
        (is (zero? @asked))))
    (testing "a tenant that does not exist is 403, key or not"
      (is (= 403 (:status (sign-up-with tomorrow {:tenant "nowhere" :key "order-42"} {:plan "basic" :from "2026-11-21"})))))))

;; issuing over HTTP

(def ^:private issuer "ledger:issue")
(defn- issued-of [customer] (str "/customers/" customer "/issued"))
(def ^:private october-period {:start "2026-10-01" :end "2026-11-01"})
(defn- owed-of
  "The answer of owed for October, as known on the date."
  [handler customer known-on]
  (:body (ask handler customer (str "start=2026-10-01&end=2026-11-01&known-on=" known-on))))

(deftest issuing-a-month-answers-what-was-issued-and-owed-then-shows-it
  (let [tenants (story)
        handler (handler-of tenants)
        before (owed-of handler c1 today)
        {:keys [status body]} (post handler issuer (issued-of c1) october-period)]
    (is (= 201 status))
    (is (= today (:recorded-on body)) "recorded on today by the server's clock")
    (testing "what was issued is the adjustment owed showed: Basic 14 days and Pro 17, 3410 + 10% of the rest"
      (is (= before (:issued body)))
      (is (= ["charge" 5280] ((juxt :action :total) (:issued body)))))
    (testing "owed as known today now has nothing to settle, and shows what was issued"
      (let [after (owed-of handler c1 today)]
        (is (= ["none" 0] ((juxt :action :due) after)))
        (is (= [5280] (map :total (get-in after [:because :issued]))))))
    (testing "asked as known on the day of issue at any later time, after a later correction, the same invoice (S7)"
      (let [later (handler-of tenants {:clock (clock-at "2026-11-25T12:00:00Z")})]
        (is (= 200 (:status (post later backdater (facts-of c1) {:fact "plan-change-moved" :from "2026-10-15" :to "2026-10-20"}))))
        (is (= (get-in before [:because :invoice]) (get-in (owed-of later c1 today) [:because :invoice])))
        (is (not= (get-in before [:because :invoice]) (get-in (owed-of later c1 "2026-11-25") [:because :invoice])))))
    (testing "a repeat meets nothing to issue: 409, nothing recorded twice"
      (let [[status message] (status+error (post handler issuer (issued-of c1) october-period))]
        (is (= 409 status))
        (is (re-find #"^Nothing to issue: cus_\w+'s period from 2026-10-01 is settled as known on 2026-11-20" message))
        (is (= [5280] (map :total (get-in (owed-of handler c1 today) [:because :issued]))))))))

(defn- central-story
  "Sign up, issue the month, record a backdated plan change, see the adjustment, issue it, with
  `send` a function of the token's scope, the method, the path and the body (or the query), and
  the days: the first of the month and a later day in it. Returns the answers in order."
  [send first-day later-day]
  (let [sign-up (send "ledger:write ledger:backdate" :post "/customers" {:plan "basic" :from first-day})
        id (get-in sign-up [:body :customer-id])
        month {:start first-day :end (str (.plusMonths (LocalDate/parse first-day) 1))}
        owed #(send "" :get (str "/customers/" id "/owed") (str "start=" (:start month) "&end=" (:end month) "&known-on=" later-day))]
    [sign-up
     (send issuer :post (issued-of id) month)
     (send "ledger:write ledger:backdate" :post (facts-of id) {:fact "plan-change" :plan "pro" :from later-day})
     (owed)
     (send issuer :post (issued-of id) month)
     (owed)]))

(deftest the-central-story-over-http
  ;; November, after the story's last recorded day (10 November) and not after the real today;
  ;; one handler per day, so the clock moves on
  (let [tenants (story)
        send (fn [day] (fn [scope method path body]
                         (answer (handler-of tenants {:clock (clock-at (str day "T12:00:00Z"))})
                                 (if (= :get method)
                                   {:request-method :get :uri path :query-string body
                                    :headers {"authorization" (str "Bearer " (jwt-test/token "birch" scope))}}
                                   (post-request scope path body)))))
        november {:start "2026-11-01" :end "2026-12-01"}
        ;; signed up from the 1st and issued on the 11th; on the 20th a plan change backdated to the 15th
        on-11th (send "2026-11-11")
        sign-up (on-11th backdater :post "/customers" {:plan "basic" :from "2026-11-01"})
        id (get-in sign-up [:body :customer-id])
        first-issue (on-11th issuer :post (issued-of id) november)
        on-20th (send "2026-11-20")
        change (on-20th backdater :post (facts-of id) {:fact "plan-change" :plan "pro" :from "2026-11-15"})
        owed #(on-20th "" :get (str "/customers/" id "/owed") "start=2026-11-01&end=2026-12-01&known-on=2026-11-20")
        adjustment (owed)
        issued (on-20th issuer :post (issued-of id) november)]
    (is (= [201 201 200 200 201] (map :status [sign-up first-issue change adjustment issued])))
    (is (= ["charge" 3410] ((juxt :action :total) (get-in first-issue [:body :issued]))))
    ;; Basic 14 of 30 days 1447 and Pro 16 days 3307, tax 145 + 331 per line: 4754 and 5230, less 3100 and 3410
    (testing "owed shows the adjustment: Pro from the 15th"
      (is (= ["charge" 1654 1820] ((juxt :action :subtotal :total) (:body adjustment)))))
    (testing "issued again, the adjustment is on record"
      (is (= (:body adjustment) (get-in issued [:body :issued])))
      (is (= ["none" 0] ((juxt :action :due) (:body (owed)))))
      (is (= [3410 1820] (map :total (get-in (owed) [:body :because :issued])))))))

(deftest the-central-story-on-a-socket
  ;; the server's own clock: this month, signed up on its first day, changed today
  (let [system (server (story))
        port (::http/port (::http/server system))
        client (HttpClient/newHttpClient)
        send (fn [scope method path body]
               (let [uri (URI. (str "http://localhost:" port path (when (= :get method) (str "?" body))))
                     builder (cond-> (.header (HttpRequest/newBuilder uri) "Authorization" (str "Bearer " (jwt-test/token "birch" scope)))
                               (= :post method) (.POST (HttpRequest$BodyPublishers/ofString (json/generate-string body))))
                     response (.send client (.build builder) (HttpResponse$BodyHandlers/ofString))]
                 {:status (.statusCode response) :body (read-json (.body response))}))
        today (LocalDate/now ZoneOffset/UTC)]
    (try
      (let [[sign-up first-issue change owed issued after] (central-story send (str (.withDayOfMonth today 1)) (str today))]
        (is (= [201 201 200 200 201 200] (map :status [sign-up first-issue change owed issued after])))
        (is (= "charge" (get-in owed [:body :action])))
        (is (= (:body owed) (get-in issued [:body :issued])))
        (is (= "none" (get-in after [:body :action]))))
      (finally (ig/halt! system)))))

(deftest issuing-needs-ledger-issue-and-no-other
  (let [tenants (story)
        asked (atom 0)
        handler (handler-of (counting tenants asked))]
    (doseq [scope ["" "ledger:write" "ledger:write ledger:backdate"]]
      (is (= [403 "the caller lacks the scope ledger:issue to issue on 2026-11-20"]
             (status+error (post handler scope (issued-of c1) october-period)))
          scope))
    (testing "and ledger:issue alone cannot record a fact"
      (is (= 403 (:status (post handler issuer (facts-of c1) {:fact "plan-change" :plan "pro" :from today}))))
      (is (= 403 (:status (post handler issuer "/customers" {:plan "basic" :from today})))))
    (is (zero? @asked) "before any storage call")))

(deftest issuing-refusals
  (let [tenants (story)
        handler (handler-of tenants)
        issue #(post handler issuer (issued-of c1) %)]
    (testing "a body that names no period one whole month long: 400, before the scopes and storage"
      (let [asked (atom 0)
            counted (handler-of (counting tenants asked))]
        (doseq [body [{} {:start "2026-10-01"} {:start "2026-10-01" :end "2026-11-15"} {:start "2026-10-01" :end "2026-10-31"}
                      {:start "2026-10-01" :end "2026-12-01"} {:start "2026-01-31" :end "2026-03-03"}
                      {:start "October" :end "2026-11-01"} {:start "2026-10-01" :end "2026-11-01" :customer "c1"} "[]"]]
          (is (= 400 (:status (post counted "" (issued-of c1) body))) (pr-str body)))
        (is (zero? @asked))))
    (testing "then the scope, then the customer: 404"
      (is (= 403 (:status (post handler "" (issued-of nobody) october-period))))
      (is (= [404 (str "no customer \"" nobody "\" is on record as known on 2026-11-20")]
             (status+error (post handler issuer (issued-of nobody) october-period)))))
    (testing "a month from any day is issued"
      (is (= 201 (:status (issue {:start "2026-10-15" :end "2026-11-15"})))))
    (testing "a period overlapping one issued, other than the same one: 409, nothing recorded"
      (doseq [period [october-period {:start "2026-11-01" :end "2026-12-01"} {:start "2026-11-14" :end "2026-12-14"}]]
        (let [[status message] (status+error (issue period))]
          (is (= 409 status) (pr-str period))
          (is (re-find #"it overlaps the period from 2026-10-15 already issued" message))))
      (is (= #{(date "2026-10-15")} (port/issued-periods (core/ledger-of tenants "birch") c1 (date today)))))
    (testing "the periods next to it are not overlaps"
      (is (= 201 (:status (issue {:start "2026-09-15" :end "2026-10-15"}))) "the one before: nothing on record, a record of zero")
      (is (= 201 (:status (issue {:start "2026-11-15" :end "2026-12-15"}))) "the one after"))
    (testing "the same period again: nothing to issue, 409"
      (is (re-find #"^Nothing to issue" (second (status+error (issue {:start "2026-10-15" :end "2026-11-15"}))))))))

(deftest issuing-refusals-of-the-core
  (let [tenants (story)
        handler (handler-of tenants)]
    (testing "an overpayment with no policy in force: 409, nothing recorded"
      ;; October issued with Pro from the 15th, then the change moved to the 25th: overpaid; birch has no policy
      (is (= 201 (:status (post handler issuer (issued-of c1) october-period))))
      (is (= 200 (:status (post handler backdater (facts-of c1) {:fact "plan-change-moved" :from "2026-10-15" :to "2026-10-25"}))))
      (let [[status message] (status+error (post handler issuer (issued-of c1) october-period))]
        (is (= 409 status))
        (is (re-find #"is overpaid, but no overpayment policy is in force" message)))
      (is (= [5280] (map :total (get-in (owed-of handler c1 today) [:because :issued])))))))

(deftest a-period-with-lines-that-comes-to-zero-is-issued-as-a-record-of-zero
  (let [handler (handler-of (story))]
    (is (= 200 (:status (post handler backdater (facts-of c1) {:fact "discount" :percent 100 :from "2026-10-01" :until "2026-11-01"}))))
    (let [{:keys [status body]} (post handler issuer (issued-of c1) october-period)]
      (is (= 201 status))
      (is (= ["none" 0] ((juxt :action :total) (:issued body))))
      (is (seq (get-in body [:issued :because :invoice :lines])) "with its lines"))
    (is (= [0] (map :total (get-in (owed-of handler c1 today) [:because :issued]))) "on record")
    (is (re-find #"^Nothing to issue" (second (status+error (post handler issuer (issued-of c1) october-period)))))))

(defn- slowed
  "The tenants, whose ledgers take 200 ms to answer what they know, so two requests both ask
  before either issues, unless something holds one back."
  [tenants]
  (reify port/Tenants
    (tenant-names [_] (port/tenant-names tenants))
    (open [_ tenant]
      ((fn slow [l]
         (reify port/Ledger
           (knowledge [_ c s k] (Thread/sleep 200) (port/knowledge l c s k))
           (record! [_ on facts] (port/record! l on facts))
           (record-issued! [_ on c s a d] (port/record-issued! l on c s a d))
           (issued-periods [_ c k] (port/issued-periods l c k))
           (alone [_ f] (port/alone l f))
           (sign-up-under [_ k] (port/sign-up-under l k))
           (record-sign-up! [_ on fact k d] (port/record-sign-up! l on fact k d))
           (acting-as [_ who] (slow (port/acting-as l who)))))
       (port/open tenants tenant)))))

(deftest a-month-issued-twice-at-once-is-issued-once
  (let [tenants (story)
        handler (handler-of (slowed tenants))
        answers (mapv deref [(future (post handler issuer (issued-of c1) october-period))
                             (future (post handler issuer (issued-of c1) october-period))])]
    (is (= [201 409] (sort (map :status answers))))
    (is (= #{(date "2026-10-01")} (port/issued-periods (core/ledger-of tenants "birch") c1 (date today))))))

;; tenant-wide rules over HTTP

(def ^:private ruler "ledger:rules")
(def ^:private back-ruler "ledger:rules ledger:backdate")
(defn- empty-store
  "A new store whose tenant birch has an empty ledger."
  []
  (doto (system/tenants) (core/create-tenant! "birch")))
(defn- on-day [tenants day] (handler-of tenants {:clock (clock-at (str day "T12:00:00Z"))}))
(defn- owed-for [handler customer start end known-on]
  (ask handler customer (str "start=" start "&end=" end "&known-on=" known-on)))
(def ^:private basic-price {:fact "price" :plan "basic" :yen 3100 :from today :tax-treatment "exclusive"})
(def ^:private ten-percent {:fact "tax-rate" :percent 10 :from today})

(deftest from-an-empty-ledger-to-an-invoice
  (let [tenants (empty-store)
        handler (on-day tenants today)
        price (post handler ruler "/rules" basic-price)
        tax (post handler ruler "/rules" ten-percent)
        sign-up (post handler writer "/customers" {:plan "basic" :from today})
        id (get-in sign-up [:body :customer-id])
        owed (owed-for handler id today "2026-12-20" today)
        issued (post handler issuer (issued-of id) {:start today :end "2026-12-20"})]
    (is (= [200 200 201 200 201] (map :status [price tax sign-up owed issued])))
    (testing "the answer is the rule as recorded"
      (is (= {:recorded-on today :rule basic-price} (:body price)))
      (is (= {:recorded-on today :rule ten-percent} (:body tax))))
    (is (= ["charge" 3410] ((juxt :action :total) (:body owed))))
    (is (= (:body owed) (get-in issued [:body :issued])))
    (testing "a rise from a future day leaves the period issued as it was, and prices the next (S3)"
      (is (= 200 (:status (post handler ruler "/rules" (assoc basic-price :yen 3500 :from "2026-12-20")))))
      (is (= ["none" 0] ((juxt :action :due) (:body (owed-for handler id today "2026-12-20" today)))))
      (is (= 3850 (get-in (owed-for handler id "2026-12-20" "2027-01-20" today) [:body :total]))))
    (testing "a price corrected for a past day shows as an adjustment on the issued period, which is then issued"
      (let [later (on-day tenants "2026-11-25")]
        (is (= 403 (:status (post later ruler "/rules" (assoc basic-price :yen 3200)))) "a past day needs ledger:backdate")
        (is (= 200 (:status (post later back-ruler "/rules" (assoc basic-price :yen 3200)))))
        (let [adjustment (owed-for later id today "2026-12-20" "2026-11-25")]
          (is (= ["charge" 100 110] ((juxt :action :subtotal :total) (:body adjustment))))
          (is (= (:body adjustment) (get-in (post later issuer (issued-of id) {:start today :end "2026-12-20"}) [:body :issued]))))
        (testing "as known on the day of the first issue, still 3,410"
          (is (= 3410 (get-in (owed-for later id today "2026-12-20" today) [:body :because :invoice :total]))))))))

(deftest from-an-empty-ledger-to-an-invoice-on-a-socket
  (let [system (server (empty-store))
        port (::http/port (::http/server system))
        client (HttpClient/newHttpClient)
        send (fn [scope method path body]
               (let [uri (URI. (str "http://localhost:" port path (when (= :get method) (str "?" body))))
                     builder (cond-> (.header (HttpRequest/newBuilder uri) "Authorization" (str "Bearer " (jwt-test/token "birch" scope)))
                               (= :post method) (.POST (HttpRequest$BodyPublishers/ofString (json/generate-string body))))
                     response (.send client (.build builder) (HttpResponse$BodyHandlers/ofString))]
                 {:status (.statusCode response) :body (read-json (.body response))}))
        today (LocalDate/now ZoneOffset/UTC)
        next-month (.plusMonths today 1)]
    (try
      (let [price (send ruler :post "/rules" (assoc basic-price :from (str today)))
            tax (send ruler :post "/rules" (assoc ten-percent :from (str today)))
            sign-up (send writer :post "/customers" {:plan "basic" :from (str today)})
            id (get-in sign-up [:body :customer-id])
            owed (send "" :get (str "/customers/" id "/owed") (str "start=" today "&end=" next-month "&known-on=" today))
            issued (send issuer :post (issued-of id) {:start (str today) :end (str next-month)})]
        (is (= [200 200 201 200 201] (map :status [price tax sign-up owed issued])))
        (is (= 3410 (get-in owed [:body :total])))
        (is (= (:body owed) (get-in issued [:body :issued]))))
      (finally (ig/halt! system)))))

(deftest recording-a-rule-needs-ledger-rules-and-no-other
  (let [asked (atom 0)
        handler (handler-of (counting (empty-store) asked))]
    (doseq [scope ["" writer issuer "ledger:write ledger:backdate ledger:issue"]]
      (is (= [403 "the caller lacks the scope ledger:rules to record this rule on 2026-11-20"]
             (status+error (post handler scope "/rules" basic-price)))
          scope))
    (is (= [403 "the caller lacks the scope ledger:backdate to record this rule on 2026-11-20"]
           (status+error (post handler ruler "/rules" (assoc ten-percent :from "2026-01-01")))))
    (testing "ledger:rules cannot sign up, record a customer's fact or issue"
      (is (= 403 (:status (post handler ruler "/customers" {:plan "basic" :from today}))))
      (is (= 403 (:status (post handler ruler (facts-of c1) {:fact "plan-change" :plan "pro" :from today}))))
      (is (= 403 (:status (post handler ruler (issued-of c1) october-period)))))
    (is (zero? @asked) "before any storage call")))

(deftest a-rule-out-of-bounds-is-400-and-nothing-is-recorded
  (let [tenants (empty-store)
        handler (on-day tenants today)]
    (doseq [[rule message] [[(assoc basic-price :yen -1) "yen: should be a whole number of yen from 0 to 1,000,000,000"]
                            [(assoc basic-price :yen 1000000001) "yen: should be a whole number of yen from 0 to 1,000,000,000"]
                            [(assoc basic-price :yen Long/MAX_VALUE) "yen: should be a whole number of yen from 0 to 1,000,000,000"]
                            [(assoc basic-price :yen 3100.5) "yen: should be a whole number of yen from 0 to 1,000,000,000"]
                            [(assoc basic-price :yen "3100") "yen: should be a whole number of yen from 0 to 1,000,000,000"]
                            [(assoc ten-percent :percent 101) "percent: should be a whole percent from 0 to 100"]
                            [(assoc ten-percent :percent -1) "percent: should be a whole percent from 0 to 100"]
                            [(assoc basic-price :plan "Pro") "plan: should be a plan name"]
                            [(assoc basic-price :plan "a/b") "plan: should be a plan name"]
                            [(assoc basic-price :plan "") "plan: should be a plan name"]
                            [(assoc basic-price :plan " x") "plan: should be a plan name"]
                            [(assoc basic-price :plan (apply str "p" (repeat 32 "x"))) "plan: should be a plan name"]
                            [(assoc basic-price :tax-treatment "other") "tax-treatment: should be either :exclusive or :inclusive"]
                            [(assoc basic-price :colour "red") "colour: disallowed key"]
                            [(dissoc basic-price :yen) "yen: missing required key"]
                            [{:fact "policy" :plan "basic" :on-overpayment "keep" :from today} "on-overpayment: should be either :refund or :carry-credit"]
                            [{:fact "retries" :days [3 1] :from today} "days: should rise, each day later than the one before"]
                            [{:fact "retries" :days [1 1] :from today} "days: should rise, each day later than the one before"]
                            [{:fact "retries" :days [0] :from today} "days: should be at least 1"]
                            [{:fact "retries" :days [61] :from today} "days: should be at most 60"]
                            [{:fact "retries" :days (vec (range 1 12)) :from today} "days: should have at most 10 elements"]
                            [{:fact "retries" :days "1,3" :from today} "days: invalid type"]]]
      (let [[status error] (status+error (post handler ruler "/rules" rule))]
        (is (= 400 status) (pr-str rule))
        (is (str/includes? error (str "[\"" (second (str/split message #": " 2)))) (pr-str [rule error]))))
    (testing "zero yen and zero or a hundred percent are rules; nothing out of bounds was recorded"
      (is (= 200 (:status (post handler ruler "/rules" (assoc basic-price :yen 0)))))
      (is (= 200 (:status (post handler ruler "/rules" (assoc ten-percent :percent 0)))))
      (is (= 200 (:status (post handler ruler "/rules" (assoc ten-percent :percent 100 :from "2026-12-01")))))
      (is (= 200 (:status (post handler ruler "/rules" (assoc basic-price :plan "max" :yen 1000000000)))))
      (is (= #{[:basic 0] [:max 1000000000]} (set (map (juxt :plan :yen) (:prices (port/knowledge (core/ledger-of tenants "birch") "c1" (date today) (date today))))))))
    (testing "the plan name binds sign-ups and plan changes too"
      (doseq [plan ["Pro" "a/b" "" " x"]]
        (is (re-find #":plan \[\"should be a plan name" (second (status+error (post handler writer "/customers" {:plan plan :from today})))) plan))
      (let [id (get-in (post handler writer "/customers" {:plan "basic" :from today}) [:body :customer-id])]
        (doseq [plan ["Pro" "a/b"]]
          (is (re-find #":plan \[\"should be a plan name" (second (status+error (post handler writer (facts-of id) {:fact "plan-change" :plan plan :from today}))))
              plan))))))

(deftest a-ledger-that-lacks-a-rule-answers-plainly
  ;; a customer cannot be on a plan with no price on its first day, so a missing
  ;; price is met by a period that starts before both, and a missing tax rate as before
  (let [tenants (empty-store)
        handler (on-day tenants today)
        _ (post handler ruler "/rules" basic-price)
        id (get-in (post handler writer "/customers" {:plan "basic" :from today}) [:body :customer-id])
        asked #(status+error (owed-for handler id % (str (.plusMonths (LocalDate/parse %) 1)) today))]
    (is (= [409 "No price for plan :basic is in force on 2026-11-01; record one taking effect on or before it first"]
           (asked "2026-11-01")))
    (is (= 409 (:status (post handler issuer (issued-of id) {:start "2026-11-01" :end "2026-12-01"}))))
    (is (= [409 "No tax rate is in force on 2026-11-20; record one taking effect on or before it first"] (asked today)))
    (is (= 409 (:status (post handler issuer (issued-of id) {:start today :end "2026-12-20"}))))
    (post handler ruler "/rules" ten-percent)
    (is (= 200 (first (asked today))))))

(deftest each-route-refuses-the-others-kinds
  (let [handler (handler-of (story))
        both "ledger:write ledger:rules ledger:backdate"]
    (testing "the customer-fact route refuses a rule"
      (is (re-find #"a later fact is a map whose :fact is one of"
                   (second (status+error (post handler both (facts-of c1) (dissoc basic-price :plan :yen :tax-treatment))))))
      (is (= 400 (:status (post handler both (facts-of c1) (dissoc ten-percent :customer))))))
    (testing "the rule route refuses a customer's fact, a sign-up and an issue"
      (doseq [fact [{:fact "plan-change" :customer c1 :plan "pro" :from today}
                    {:fact "sign-up" :customer c1 :plan "pro" :from today}
                    {:fact "cancellation" :customer c1 :from today :reason "customer-request"}
                    {:fact "issue" :start today :end "2026-12-20"}]]
        (is (= [400 true] (update (status+error (post handler both "/rules" fact)) 1 #(boolean (re-find #"a rule is a map whose :fact is one of" %))))
            (:fact fact))))))

;; no customer on a plan without a price

(deftest a-plan-without-a-price-takes-no-customer-over-http
  (let [tenants (story)
        handler (handler-of tenants)
        ledger (core/ledger-of tenants "birch")
        message "No price for plan :team is in force on 2026-11-20; record one taking effect on or before it first"]
    (testing "a sign-up: 409 naming the plan and the day"
      (let [[status error] (status+error (post handler writer "/customers" {:plan "team" :from today}))]
        (is (= 409 status))
        (is (str/ends-with? error message))))
    (testing "a plan change, and a move of one to a day before its plan's price"
      (let [[status error] (status+error (post handler writer (facts-of c1) {:fact "plan-change" :plan "team" :from today}))]
        (is (= 409 status))
        (is (str/ends-with? error message)))
      (is (= 200 (:status (post handler ruler "/rules" (assoc basic-price :plan "team" :yen 9000 :from "2026-12-01")))))
      (is (= 200 (:status (post handler writer (facts-of c1) {:fact "plan-change" :plan "team" :from "2026-12-01"}))))
      (let [[status error] (status+error (post handler writer (facts-of c1) {:fact "plan-change-moved" :from "2026-12-01" :to today}))]
        (is (= 409 status))
        (is (str/ends-with? error message)))
      (is (= [:basic :pro :team] (map :plan (sort-by :from (:changes (port/knowledge ledger c1 (date "2026-12-01") (date today))))))
          "the change stays on 1 December"))
    (testing "with the price on record from the day, the sign-up is recorded"
      (is (= 200 (:status (post handler ruler "/rules" (assoc basic-price :plan "team" :yen 9000)))))
      (is (= 201 (:status (post handler writer "/customers" {:plan "team" :from today})))))))

;; who made each write, and a request log

(defn- as
  "A request with a token for birch naming the caller who, with the scope given: a POST of the
  body to the path, or a GET of the path when the body is a query string."
  [who scope path body]
  (let [token (jwt-test/signed (assoc (jwt-test/claims "birch") "sub" who "scope" scope))]
    (if (string? body)
      {:request-method :get :uri path :query-string body :headers {"authorization" (str "Bearer " token)}}
      {:request-method :post :uri path :headers {"authorization" (str "Bearer " token)} :body (body-of body)})))

(deftest every-write-over-http-shows-its-caller-in-owed
  (let [handler (on-day (empty-store) today)
        send (fn [who scope path body] (answer handler (as who scope path body)))
        period {:start today :end "2026-12-20"}
        owed #(:body (send "reader" "" (str "/customers/" %1 "/owed") (str "start=" today "&end=2026-12-20&known-on=" today)))]
    (send "rules-desk" ruler "/rules" basic-price)
    (send "rules-desk" ruler "/rules" ten-percent)
    (send "rules-desk" ruler "/rules" {:fact "policy" :plan "basic" :on-overpayment "carry-credit" :from today})
    (let [id (get-in (send "front-desk" writer "/customers" {:plan "basic" :from today}) [:body :customer-id])]
      (send "support" writer (facts-of id) {:fact "discount" :percent 10 :from today :until "2026-12-20"})
      (is (= 201 (:status (send "billing" issuer (issued-of id) period))))
      (testing "a rule, a sign-up, a later fact and an issue, each with its caller beside its recorded date"
        (let [{{:keys [invoice issued]} :because} (owed id)
              [{line :because}] (:lines invoice)]
          (is (= {:plan "basic" :from today :recorded today :recorded-by "front-desk"} (:plan-change line)))
          (is (= {:plan "basic" :yen 3100 :tax-treatment "exclusive" :from today :recorded today :recorded-by "rules-desk"} (:price line)))
          (is (= "rules-desk" (get-in invoice [:because :tax-rate :recorded-by])))
          (is (= {:percent 10 :from today :until "2026-12-20" :recorded today :recorded-by "support"} (get-in invoice [:because :discount])))
          (is (= ["billing"] (map :recorded-by issued)))))
      (testing "a correction shows who corrected; what was issued keeps who issued it, and the price as it stood"
        (send "auditor" ruler "/rules" (assoc basic-price :yen 3000))
        (let [{{:keys [invoice issued]} :because} (owed id)]
          (is (= "auditor" (get-in invoice [:lines 0 :because :price :recorded-by])))
          (is (= ["billing" "rules-desk"] [(:recorded-by (first issued)) (get-in (first issued) [:lines 0 :because :price :recorded-by])]))))
      (testing "an adjustment issued later by another caller: each issue keeps its issuer"
        (is (= 201 (:status (send "billing-2" issuer (issued-of id) period))))
        (is (= ["billing" "billing-2"] (map :recorded-by (get-in (owed id) [:because :issued]))))
        (is (= ["billing-2"] (map :recorded-by (get-in (owed id) [:because :credits]))) "and the credit it made")))))

(deftest a-sign-up-answered-again-under-its-key-shows-the-first-caller
  (let [tenants (story)
        handler (handler-of tenants)
        send (fn [who] (answer handler (assoc-in (as who writer "/customers" {:plan "basic" :from today})
                                                 [:headers "idempotency-key"] "k-24")))
        first-time (send "first")]
    (is (= (:body first-time) (:body (send "second"))))
    (is (= ["first"] (map :recorded-by (:changes (port/knowledge (core/ledger-of tenants "birch") (get-in first-time [:body :customer-id])
                                                                 (date today) (date today))))))))

(deftest a-write-by-code-that-holds-the-ledger-shows-no-one
  ;; the demo's story is recorded by code, not over HTTP: nothing under because names anyone
  (let [answer (:body (ask (handler-of (story)) c1 october-on-10-nov))
        found (atom [])]
    (walk/postwalk #(do (when (and (map? %) (contains? % :recorded-by)) (swap! found conj %)) %) answer)
    (is (seq (get-in answer [:because :invoice :lines])))
    (is (empty? @found))))

(deftest a-month-follows-the-customers-anchor-day
  (let [tenants (empty-store)
        ledger (core/ledger-of tenants "birch")
        handler (on-day tenants "2026-09-01")
        m "cus_01JF3QA5K9D7G2H4B6C8E0S1M1" f "cus_01JF3QA5K9D7G2H4B6C8E0S1F1"
        owed #(status+error (ask handler m (str "start=" %1 "&end=" %2 "&known-on=2026-09-01")))]
    (core/record! ledger (date "2026-09-01")
                  [{:fact :price :plan :basic :yen 3100 :from (date "2026-01-01") :tax-treatment :exclusive}
                   {:fact :tax-rate :percent 10 :from (date "2026-01-01")}
                   {:fact :sign-up :customer m :plan :basic :from (date "2026-01-31")}])
    (is (= [200 nil] (owed "2026-02-28" "2026-03-31")) "an anchor of 31 returns to the month's end")
    (testing "28 February to 28 March: one month from any day before storage, not for this customer"
      (is (= [400 "Refused {:start 2026-02-28, :end 2026-03-28}: one month from 2026-02-28 ends on 2026-03-31 for this customer, whose anchor day is 31"]
             (owed "2026-02-28" "2026-03-28"))))
    (testing "issuing takes the same rule"
      (is (= 400 (:status (post handler issuer (issued-of m) {:start "2026-02-28" :end "2026-03-28"}))))
      (is (= 201 (:status (post handler issuer (issued-of m) {:start "2026-02-28" :end "2026-03-31"})))))
    (testing "a customer anchored on the 1st asks for 28 February to 31 March: read, then refused"
      (core/record! ledger (date "2026-09-01") [{:fact :sign-up :customer f :plan :basic :from (date "2026-01-01")}])
      (is (= [400 "Refused {:start 2026-02-28, :end 2026-03-31}: one month from 2026-02-28 ends on 2026-03-28 for this customer, whose anchor day is 1"]
             (status+error (ask handler f "start=2026-02-28&end=2026-03-31&known-on=2026-09-01")))))))

;; a customer's history

(def ^:private auditor "ledger:audit")
(defn- history-of [customer] (str "/customers/" customer "/history"))

(deftest a-customers-history-tells-every-write-about-it
  (let [tenants (empty-store)
        ledger (core/ledger-of tenants "birch")
        send (fn [day who scope path body & [key]]
               (let [r (answer (on-day tenants day) (cond-> (as who scope path body) key (assoc-in [:headers "idempotency-key"] key)))]
                 (is (< (:status r) 300) (pr-str r))
                 r))
        other "cus_01JF3QA5K9D7G2H4B6C8E0S1TY"]
    ;; the rules and another customer, by code: no one
    (core/record! ledger (date "2026-09-01")
                  [{:fact :price :plan :basic :yen 3100 :from (date "2026-01-01") :tax-treatment :exclusive}
                   {:fact :price :plan :pro :yen 6200 :from (date "2026-01-01") :tax-treatment :exclusive}
                   {:fact :tax-rate :percent 10 :from (date "2026-01-01")}
                   {:fact :sign-up :customer other :plan :basic :from (date "2026-09-01")}])
    (let [id (get-in (send "2026-10-01" "desk-a" writer "/customers" {:plan "basic" :from "2026-10-01"} "k1") [:body :customer-id])]
      ;; sent again under its key by another caller: answered, nothing recorded
      (send "2026-10-05" "desk-b" writer "/customers" {:plan "basic" :from "2026-10-01"} "k1")
      (send "2026-10-05" "desk-a" writer (facts-of id) {:fact "plan-change" :plan "pro" :from "2026-10-15"})
      (send "2026-10-10" "desk-a" writer (facts-of id) {:fact "plan-change-moved" :from "2026-10-15" :to "2026-10-18"})
      (send "2026-10-12" "desk-a" writer (facts-of id) {:fact "cancellation" :from "2026-10-20" :reason "customer-request"})
      (send "2026-10-12" "desk-b" writer (facts-of id) {:fact "cancellation" :from "2026-10-20" :reason "policy-violation"})
      (send "2026-10-13" "desk-b" writer (facts-of id) {:fact "cancellation-withdrawn" :from "2026-10-20"})
      (send "2026-10-13" "desk-b" back-ruler "/rules" {:fact "price" :plan "pro" :yen 6000 :from "2026-01-01" :tax-treatment "exclusive"})
      ;; one list by code: two discounts of the customer, a plan change of another
      (core/record! ledger (date "2026-10-13")
                    [{:fact :discount :customer id :percent 10 :from (date "2026-10-01") :until (date "2026-11-01")}
                     {:fact :discount :customer id :percent 5 :from (date "2026-11-01") :until (date "2026-12-01")}
                     {:fact :plan-change :customer other :plan :pro :from (date "2026-10-20")}])
      (send "2026-11-01" "desk-b" issuer (issued-of id) october-period)
      (let [read-history #(answer (on-day tenants "2026-11-02") (as "auditor" auditor (history-of %) ""))]
        (is (= {:status 200
                :body {:history [{:fact "sign-up" :plan "basic" :from "2026-10-01" :recorded "2026-10-01" :recorded-by "desk-a"}
                                 {:fact "plan-change" :plan "pro" :from "2026-10-15" :recorded "2026-10-05" :recorded-by "desk-a"}
                                 {:fact "plan-change-moved" :from "2026-10-15" :to "2026-10-18"
                                  :before {:plan "pro" :from "2026-10-15"} :recorded "2026-10-10" :recorded-by "desk-a"}
                                 {:fact "cancellation" :from "2026-10-20" :reason "customer-request" :recorded "2026-10-12" :recorded-by "desk-a"}
                                 {:fact "cancellation" :from "2026-10-20" :reason "policy-violation"
                                  :before {:from "2026-10-20" :reason "customer-request"} :recorded "2026-10-12" :recorded-by "desk-b"}
                                 {:fact "cancellation-withdrawn" :from "2026-10-20"
                                  :before {:from "2026-10-20" :reason "policy-violation"} :recorded "2026-10-13" :recorded-by "desk-b"}
                                 {:fact "discount" :percent 10 :from "2026-10-01" :until "2026-11-01" :recorded "2026-10-13"}
                                 {:fact "discount" :percent 5 :from "2026-11-01" :until "2026-12-01" :recorded "2026-10-13"}
                                 {:fact "issued" :start "2026-10-01" :subtotal 3969 :tax 397 :total 4366
                                  :settled-as "charge" :credit-applied 0 :recorded "2026-11-01" :recorded-by "desk-b"}]}}
               (select-keys (read-history id) [:status :body])))
        (testing "another customer's history holds only its own facts, and no rule"
          (is (= [{:fact "sign-up" :plan "basic" :from "2026-09-01" :recorded "2026-09-01"}
                  {:fact "plan-change" :plan "pro" :from "2026-10-20" :recorded "2026-10-13"}]
                 (:history (:body (read-history other))))))
        (testing "a customer never on record"
          (is (= [404 (str "no customer \"" nobody "\" is on record")] (status+error (read-history nobody)))))))))

(deftest reading-a-history-needs-ledger-audit-before-any-storage-call
  (let [asked (atom 0)
        handler (handler-of (counting (story) asked))]
    (doseq [scope ["" "ledger:write ledger:backdate ledger:issue ledger:rules" "ledger:auditor"]]
      (is (= [403 "the caller lacks the scope ledger:audit to read a customer's history"]
             (status+error (answer handler (as "reader" scope (history-of c1) ""))))
          scope))
    (is (zero? @asked))
    (is (= 200 (:status (answer handler (as "reader" auditor (history-of c1) "")))))))

(deftest the-rules-history-tells-every-write-of-a-rule-in-the-tenant
  (let [tenants (doto (empty-store) (core/create-tenant! "oak"))
        send (fn [day who body]
               (let [r (answer (on-day tenants day) (as who back-ruler "/rules" body))]
                 (is (< (:status r) 300) (pr-str r))))
        read-rules #(answer (on-day tenants "2026-11-02") (as "auditor" auditor "/rules/history" ""))]
    (is (= {:status 200 :body {:history []}} (select-keys (read-rules) [:status :body])) "none on an empty ledger")
    (core/record! (core/ledger-of tenants "oak") (date "2026-09-01") [{:fact :tax-rate :percent 5 :from (date "2026-01-01")}])
    (send "2026-10-01" "desk-a" {:fact "price" :plan "basic" :yen 3100 :from "2026-01-01" :tax-treatment "exclusive"})
    (send "2026-10-01" "desk-a" {:fact "tax-rate" :percent 10 :from "2026-01-01"})
    (send "2026-10-02" "desk-b" {:fact "price" :plan "basic" :yen 3300 :from "2026-01-01" :tax-treatment "inclusive"})
    (send "2026-10-03" "desk-b" {:fact "policy" :plan "basic" :on-overpayment "carry-credit" :from "2026-01-01"})
    (send "2026-10-04" "desk-a" {:fact "rounding" :mode "half-even" :tax-level "per-line" :from "2026-01-01"})
    (send "2026-10-05" "desk-b" {:fact "renewal" :on true :from "2026-11-01"})
    (send "2026-10-06" "desk-a" {:fact "renewal" :on false :from "2026-11-01"})
    (send "2026-10-07" "desk-b" {:fact "retries" :days [1 3 7] :from "2026-11-01"})
    (send "2026-10-08" "desk-b" {:fact "retries" :days [] :from "2026-11-01"})
    (is (= {:status 200
            :body {:history [{:fact "price" :plan "basic" :yen 3100 :tax-treatment "exclusive" :from "2026-01-01"
                              :recorded "2026-10-01" :recorded-by "desk-a"}
                             {:fact "tax-rate" :percent 10 :from "2026-01-01" :recorded "2026-10-01" :recorded-by "desk-a"}
                             {:fact "price" :plan "basic" :yen 3300 :tax-treatment "inclusive" :from "2026-01-01"
                              :before {:plan "basic" :yen 3100 :tax-treatment "exclusive" :from "2026-01-01"}
                              :recorded "2026-10-02" :recorded-by "desk-b"}
                             {:fact "policy" :plan "basic" :on-overpayment "carry-credit" :from "2026-01-01"
                              :recorded "2026-10-03" :recorded-by "desk-b"}
                             {:fact "rounding" :mode "half-even" :tax-level "per-line" :from "2026-01-01"
                              :recorded "2026-10-04" :recorded-by "desk-a"}
                             {:fact "renewal" :on true :from "2026-11-01" :recorded "2026-10-05" :recorded-by "desk-b"}
                             {:fact "renewal" :on false :from "2026-11-01" :before {:on true :from "2026-11-01"}
                              :recorded "2026-10-06" :recorded-by "desk-a"}
                             {:fact "retries" :days [1 3 7] :from "2026-11-01" :recorded "2026-10-07" :recorded-by "desk-b"}
                             {:fact "retries" :days [] :from "2026-11-01" :before {:days [1 3 7] :from "2026-11-01"}
                              :recorded "2026-10-08" :recorded-by "desk-b"}]}}
           (select-keys (read-rules) [:status :body]))
        "and none of another tenant's")))

(deftest reading-the-rules-history-needs-ledger-audit-before-any-storage-call
  (let [asked (atom 0)
        handler (handler-of (counting (story) asked))]
    (doseq [scope ["" "ledger:write ledger:backdate ledger:issue ledger:rules" "ledger:auditor"]]
      (is (= [403 "the caller lacks the scope ledger:audit to read the rules' history"]
             (status+error (answer handler (as "reader" scope "/rules/history" ""))))
          scope))
    (is (zero? @asked))
    (is (= 200 (:status (answer handler (as "reader" auditor "/rules/history" "")))))))

(deftest every-request-leaves-one-line-with-no-token-and-no-body
  (let [tenants (story)
        token (jwt-test/signed (assoc (jwt-test/claims "birch") "scope" writer))
        secret-ish "a-body-value-no-line-may-hold"
        raw-lines (atom [])
        handler (handler-of tenants {:log #(swap! raw-lines conj %)})
        requests [(post-request writer "/customers" {:plan "basic" :from today :note secret-ish})
                  {:request-method :post :uri "/customers" :body (body-of {:plan "basic" :from today})
                   :headers {"authorization" (str "Bearer " token) "idempotency-key" secret-ish}}
                  (request (jwt-test/token "birch") c1 october-on-10-nov)
                  (request nil c1 october-on-10-nov)
                  (request "not-a-jwt" c1 october-on-10-nov)
                  {:request-method :get :uri "/nowhere"}
                  {:request-method :delete :uri "/customers"}]]
    (run! handler requests)
    (let [lines (mapv read-json @raw-lines)]
      (is (= (count requests) (count lines)) "one line each")
      (is (= [["POST" "/customers" "/customers" "birch" "client-1" 400]
              ["POST" "/customers" "/customers" "birch" "client-1" 201]
              ["GET" "/customers/:customer-id/owed" (str "/customers/" c1 "/owed") "birch" "client-1" 200]
              ["GET" "/customers/:customer-id/owed" (str "/customers/" c1 "/owed") nil nil 401]
              ["GET" "/customers/:customer-id/owed" (str "/customers/" c1 "/owed") nil nil 401]
              ["GET" nil "/nowhere" nil nil 404]
              ["DELETE" "/customers" "/customers" nil nil 405]]
             (mapv (juxt :method :route :path :tenant :caller :status) lines)))
      (is (every? #(and (inst? (java.util.Date/from (Instant/parse (:at %)))) (nat-int? (:ms %))) lines) "a UTC instant and milliseconds")
      (is (= #{:at :method :route :path :tenant :caller :status :ms} (set (mapcat keys lines))) "these fields and no other"))
    (testing "neither the token, nor a body's value, nor the Idempotency-Key is in any line"
      (doseq [line @raw-lines]
        (is (not (str/includes? line token)))
        (is (not (str/includes? line "eyJ")))
        (is (not (str/includes? line secret-ish)))
        (is (not (str/includes? line "2026-10-01")) "nor the query string")))))

(deftest the-server-logs-to-its-sink-what-jetty-refuses-too
  (let [lines (atom [])
        system (server (story) #(swap! lines conj %))
        port (::http/port (::http/server system))]
    (try
      (raw port (str "GET /customers/" c1 "/owed?" october-on-10-nov " HTTP/1.1"))
      (raw port (str "GET /customers/a%2Fb/owed?" october-on-10-nov " HTTP/1.1"))
      (is (= [["GET" "/customers/:customer-id/owed" 401] ["GET" nil 400]]
             (mapv (comp (juxt :method :route :status) read-json) @lines)))
      (is (not-any? #(str/includes? % "a%2Fb") @lines) "the malformed path is not repeated")
      (finally (ig/halt! system)))))

(deftest the-operators-token-reads-and-cannot-write
  ;; the scopes the operator's page asks for, and the dev Hydra's operator client is limited to
  (let [handler (handler-of (story))
        operator "ledger:read ledger:audit"
        get-as (fn [path query] (:status (answer handler {:request-method :get :uri path :query-string query
                                                          :headers {"authorization" (str "Bearer " (jwt-test/token "birch" operator))}})))]
    (testing "it reads what the page shows: owed and the history"
      (is (= 200 (get-as (str "/customers/" c1 "/owed") october-on-10-nov)))
      (is (= 200 (get-as (str "/customers/" c1 "/history") nil))))
    (testing "every write route refuses it, 403"
      (is (= [403 403 403 403 403]
             (mapv #(:status (apply post handler operator %))
                   [["/customers" {:plan "basic" :from today}]
                    [(facts-of c1) {:fact "plan-change" :plan "pro" :from today}]
                    [(facts-of c1) {:fact "cancellation" :from "2026-12-01" :reason "customer-request"}]
                    ["/rules" {:fact "renewal" :on true :from "2026-12-01"}]
                    [(str "/customers/" c1 "/issued") {:start "2026-11-01" :end "2026-12-01"}]]))))))

(deftest the-operators-page-is-served-only-when-configured
  (let [page {:request-method :get :uri "/operator"}]
    (testing "with :operator, the page, with no token, allowed to reach this origin and the issuer only"
      (let [handler (handler-of (story) {:operator {:issuer "http://localhost:4444/" :audience "kura"}})
            {:keys [status headers body]} (handler page)]
        (is (= 200 status))
        (is (= "default-src 'self'; connect-src 'self' http://localhost:4444/" (headers "Content-Security-Policy")))
        (is (str/includes? body "<meta name=\"kura-issuer\" content=\"http://localhost:4444/\">"))
        (is (= 200 (:status (handler {:request-method :get :uri "/operator.css"}))))
        (testing "the script is not on the tests' classpath: 404, naming how to build it"
          (is (= [404 "the operator's page is not built: clojure -M:cljs:operator (README)"]
                 (status+error (answer handler {:request-method :get :uri "/operator.js"})))))
        (testing "the API is answered as before"
          (is (= 401 (:status (answer handler (request nil c1 october-on-10-nov))))))))
    (testing "without it, no such path"
      (is (= 404 (:status ((handler-of (story)) page)))))))
