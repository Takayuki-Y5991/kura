(ns kura.adapter.http
  "A tenant's ledger over HTTP, the tenant named by the caller's Bearer token alone: what a
  customer owes for a period, as known on a date, and why; a sign-up under an id the service
  makes; a later fact about a customer; a tenant-wide rule; an issued month; every write made
  about a customer. Answered as JSON from `kura.core` alone; a write is recorded on today in UTC,
  as made by the caller the token names. Each request leaves one JSON line in the request log.
  With :operator, also the operator's read-only page (`kura.browser.operator`), whose requests
  are this API's."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [integrant.core :as ig]
            [kura.core :as core]
            [malli.core :as m]
            [malli.error :as me]
            [reitit.coercion.malli :as malli]
            [reitit.core :as r]
            [reitit.ring :as ring]
            [reitit.ring.coercion :as coercion]
            [ring.adapter.jetty :as jetty]
            [ring.middleware.params :refer [assoc-query-params]])
  (:import (java.io PrintWriter)
           (java.nio ByteBuffer)
           (java.security SecureRandom)
           (java.time Clock Instant LocalDate)
           (java.time.format DateTimeParseException)
           (org.eclipse.jetty.http HttpFields$Mutable HttpHeader HttpStatus)
           (org.eclipse.jetty.server Request Response Server ServerConnector)
           (org.eclipse.jetty.server.handler ErrorHandler)
           (org.eclipse.jetty.util Callback)))

(def ^:private date
  [:fn {:error/message "should be a date like 2026-10-01"
        ;; left as the string when unreadable, so the schema rejects it with the message above
        :decode/string #(try (LocalDate/parse %) (catch DateTimeParseException _ %))}
   #(instance? LocalDate %)])

(defn- to-json
  "Dates as ISO strings, keywords as their names; entity ids dropped: they are opaque, no route
  takes one, and Datomic's can exceed what a JavaScript number holds exactly. A ratio is refused:
  money leaves the core in whole yen, and the JSON writer would turn a ratio into a decimal."
  [x]
  (json/generate-string
   (walk/postwalk #(cond (map? %) (dissoc % :id)
                         (instance? LocalDate %) (str %)
                         (ratio? %) (throw (ex-info (str "A ratio reached the JSON writer: " %) {:ratio %}))
                         :else %)
                  x)))

(defn- respond [status body]
  {:status status :headers {"Content-Type" "application/json"} :body (to-json body)})

(defn- refuse [status message] (respond status {:error message}))

(defn- described
  "Malli's humanized errors as one message, each parameter named."
  [errors]
  (str/join "; " (for [[k [message]] errors] (str (name k) ": " message))))

(def ^:private path-params [:map [:customer-id core/CustomerId]])

;; what the rule says of an empty id
(def ^:private empty-refused (me/humanize (m/explain path-params {:customer-id ""})))

(defn- not-found
  "404, except for a customer route's path with an empty customer id: no route matches an empty
  segment, but it is an id that breaks its rule, so it is 400 with the rule's message."
  [{:keys [uri]}]
  (if (re-matches #"/customers//(owed|facts|history|issued)" uri)
    (refuse 400 (described empty-refused))
    (refuse 404 "no such path")))

(defn- authenticated
  "Middleware: a request whose Bearer token is good (`caller-of`, a function from the token to
  {:tenant :scopes :who} or nil) goes on with that caller as ::caller, which the request log is
  told of; any other is 401, before parameters are read and before storage. The token is neither
  logged nor echoed."
  [caller-of]
  (fn [handler]
    (fn [request]
      (let [token (some->> (get-in request [:headers "authorization"]) (re-matches #"(?i)Bearer +(\S+)") second)]
        (if-let [caller (some-> token caller-of)]
          (do (some-> (::seen request) (vreset! caller))
              (handler (assoc request ::caller caller)))
          (assoc-in (refuse 401 (if token "the access token is not valid" "a Bearer access token is required"))
                    [:headers "WWW-Authenticate"] "Bearer"))))))

(defn- query-params
  "Middleware: the query string's parameters, and only those: Ring's `wrap-params` would also read
  a form-encoded body, as curl's -d sends, and leave nothing for `json-body`."
  [handler]
  (fn [request] (handler (assoc-query-params request "UTF-8"))))

(def ^:private body-limit
  "The most bytes of a request body read: a fact is a few hundred."
  16384)

(defn- json-body
  "Middleware: the body, a JSON object of at most `body-limit` bytes, as :body-params with string
  keys; a longer body is 413, before it is parsed, and anything else 400."
  [handler]
  (fn [request]
    (let [^bytes bytes (if-let [^java.io.InputStream in (:body request)] (.readNBytes in (inc body-limit)) (byte-array 0))]
      (if (> (alength bytes) body-limit)
        (refuse 413 (str "the body is longer than " body-limit " bytes"))
        (let [body (try (json/parse-string (String. bytes "UTF-8")) (catch Exception _ nil))]
          (if (map? body)
            (handler (assoc request :body-params body))
            (refuse 400 "the body should be a JSON object")))))))

(defn- fact-of
  "A JSON object as a fact, the inverse of `to-json`: keys as keywords, the names under fact, plan
  and reason as keywords, and from, to and until as dates when they read as one. The core refuses
  whatever is still not a fact."
  [body]
  (into {} (for [[k v] body :let [k (keyword k)]]
             [k (cond (not (string? v)) v
                      (#{:fact :plan :reason :tax-treatment :on-overpayment :mode :tax-level} k) (keyword v)
                      (#{:from :to :until :start :end} k) (try (LocalDate/parse v) (catch DateTimeParseException _ v))
                      :else v)])))

(def ^:private tenant? (m/validator core/Tenant))

(def ^:private no-tenant
  ;; a good token for a tenant this service does not have: the issuer's mistake, not a missing customer
  (refuse 403 "the access token names a tenant this service does not have"))

(defn- with-ledger
  "Calls f with the caller's tenant's ledger, acting as the caller (`core/acting-as`), or answers
  403 when there is none. A tenant claim that breaks the name rule names none either."
  [tenants {:keys [tenant who]} f]
  (if-let [ledger (when (tenant? tenant) (core/ledger-of tenants tenant))] (f (core/acting-as ledger who)) no-tenant))

(defn- owed [{:keys [tenants]} {caller ::caller
                                {{:keys [customer-id]} :path {:keys [start end known-on]} :query} :parameters}]
  ;; the period first, one month as for issuing, so a malformed request costs no storage call
  (core/check-month! {:start start :end end})
  (with-ledger tenants caller
    (fn [ledger]
      ;; a second read of the ledger; reading once would mean changing what `owed-as-known` returns
      (if (core/on-record? ledger customer-id known-on)
        (respond 200 (core/owed-for-month ledger customer-id {:start start :end end} known-on))
        (refuse 404 (str "no customer " (pr-str customer-id) " is on record as known on " known-on))))))

(defn- recording
  "Records with `record` (a function of the ledger, today, read from the clock, and the caller's
  scopes) when the caller's scopes allow the fact today, under the idempotency key if any; else
  403, before any storage call."
  [{:keys [tenants ^Clock clock]} {{:keys [scopes] :as caller} ::caller} fact key record]
  (let [today (LocalDate/now clock)]
    (core/check-scopes! scopes fact today key)
    (with-ledger tenants caller #(record % today scopes))))

(def ^:private idempotency-key?
  "An Idempotency-Key header's rule: 1 to 255 printable ASCII characters, the space included."
  (partial re-matches #"[\x20-\x7E]{1,255}"))

(defn- sign-up
  "A sign-up, with the Idempotency-Key header, if any, handed to the core as it came: the core
  decides what a key sent again means."
  [{:keys [new-id] :as opts} {:keys [body-params headers] :as request}]
  (let [details (fact-of body-params)
        key (get headers "idempotency-key")]
    (if (and key (not (idempotency-key? key)))
      (refuse 400 "the Idempotency-Key header should be 1 to 255 printable ASCII characters")
      (recording opts request (assoc details :fact :sign-up) key
                 (fn [ledger today scopes] (respond 201 (core/sign-up! ledger today new-id details key scopes)))))))

(defn- record-fact [opts {{{:keys [customer-id]} :path} :parameters :keys [body-params] :as request}]
  (let [fact (fact-of body-params)]
    ;; the kind first, so a rule sent here is 400, not a 403 for the rule's scope
    (core/check-later! fact)
    (recording opts request fact nil
               (fn [ledger today _]
                 (core/record-later! ledger today customer-id fact)
                 (respond 200 {:recorded-on today :fact (assoc fact :customer customer-id)})))))

(defn- record-rule
  "Records one tenant-wide rule, in the shape of `port/Fact`: 200 with the rule as recorded, as
  for a customer's fact, since a rule with the natural key of one on record corrects it."
  [opts {:keys [body-params] :as request}]
  (let [rule (fact-of body-params)]
    (core/check-rule! rule)
    (recording opts request rule nil
               (fn [ledger today _]
                 (core/record-rule! ledger today rule)
                 (respond 200 {:recorded-on today :rule rule})))))

(defn- issue
  "Issues the customer's adjustment for one month from any day, as known today: 201 with what was
  issued. The checks run in the order period (400), scope (403), customer (404); the period's
  rules are the core's, the first asked before the scopes and any storage call."
  [opts {{{:keys [customer-id]} :path} :parameters :keys [body-params] :as request}]
  (let [period (fact-of body-params)]
    (core/check-month! period)
    (recording opts request :issue nil
               (fn [ledger today _]
                 ;; shortcut: asked apart from issue!'s own step; harmless, since a customer never leaves the record
                 (if (core/on-record? ledger customer-id today)
                   (respond 201 {:recorded-on today :issued (core/issue! ledger today customer-id period)})
                   (refuse 404 (str "no customer " (pr-str customer-id) " is on record as known on " today)))))))

(defn- history
  "Every write made about the customer, in the order recorded: scope (403, before any storage
  call), then the customer (404)."
  [{:keys [tenants]} {{:keys [scopes] :as caller} ::caller {{:keys [customer-id]} :path} :parameters}]
  ;; a read: no day, so no clock
  (core/check-scopes! scopes :audit nil)
  (with-ledger tenants caller #(respond 200 {:history (core/history % customer-id)})))

(defn- rule-history
  "Every write of a tenant-wide rule, in the order recorded: scope (403, before any storage call),
  then the list, empty when the tenant has no rule."
  [{:keys [tenants]} {{:keys [scopes] :as caller} ::caller}]
  (core/check-scopes! scopes :audit-rules nil)
  (with-ledger tenants caller #(respond 200 {:history (core/rule-history %)})))

(def ^:private refused-as
  "The status of each kind of refusal from the core."
  {:invalid 400 :forbidden 403 :not-found 404 :conflict 409})

(defn- errors
  "A parameter the coercion refused, as 400 with each parameter named; a refusal from the core
  (an ex-info whose :kura/refusal is one of `refused-as`) as its status, with the core's message; a
  service this one depends on being unavailable (an ex-info of :type :kura/unavailable, such as
  the token issuer's key set not fetched), as 503; anything else thrown, as 500. The last two
  with a plain message, and the stack trace on stderr."
  [handler]
  (fn [request]
    (try (handler request)
         ;; Throwable, so that not even an Error reaches the servlet container, whose page is HTML
         (catch Throwable e
           (let [data (ex-data e)]
             (cond
               (= :reitit.coercion/request-coercion (:type data)) (refuse 400 (described (me/humanize data)))
               (refused-as (:kura/refusal data)) (refuse (refused-as (:kura/refusal data)) (ex-message e))
               :else
               (do (.printStackTrace e (PrintWriter. ^java.io.Writer *err* true))
                   (if (= :kura/unavailable (:type data))
                     (refuse 503 "a service this one depends on is unavailable; try again later")
                     (refuse 500 "the service failed to answer; the cause is in its error output")))))))))

(defn- operator-page
  "The operator's page, its script and its style, for a GET of /operator, /operator.js or
  /operator.css; nil for any other
  request, which the API answers. No token: the page signs in with the issuer, an authorization
  code with PKCE, and sends the token with each request of its own. The script is the compiled
  `kura.browser.operator`, read from the classpath (kura/operator.js), which `clojure -M:serve`
  puts there once built (README). The page may reach this origin and the issuer only."
  [{:keys [issuer audience]} {:keys [request-method uri]}]
  (when (= :get request-method)
    (case uri
      "/operator"
      {:status 200
       :headers {"Content-Type" "text/html; charset=utf-8"
                 "Content-Security-Policy" (str "default-src 'self'; connect-src 'self' " issuer)}
       :body (str "<!DOCTYPE html>\n<html lang=\"en\"><head><meta charset=\"utf-8\">"
                  "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
                  "<title>Kura: a customer's account</title>"
                  "<meta name=\"kura-issuer\" content=\"" issuer "\"><meta name=\"kura-audience\" content=\"" audience "\">"
                  "<link rel=\"stylesheet\" href=\"/operator.css\"></head>"
                  "<body><main id=\"app\"><noscript>This page needs JavaScript.</noscript></main>"
                  "<script src=\"/operator.js\"></script></body></html>\n")}
      "/operator.js"
      (if-let [script (io/resource "kura/operator.js")]
        {:status 200 :headers {"Content-Type" "text/javascript; charset=utf-8"} :body (slurp script)}
        (refuse 404 "the operator's page is not built: clojure -M:cljs:operator (README)"))
      "/operator.css"
      {:status 200 :headers {"Content-Type" "text/css; charset=utf-8"} :body (slurp (io/resource "kura/operator.css"))}
      nil)))

(defn- log-line
  "One request as a line of JSON for the request log: when it came (`at`, a UTC instant),
  its method, the route it matched as written here, the path as sent, the tenant and caller of a
  good token, the status, and how long the answer took in milliseconds. Never a header, the query
  string or the body, so neither the token, the Idempotency-Key nor a fact's values."
  [at method route path {:keys [tenant who]} status started]
  (json/generate-string
   (cond-> {:at (str at) :method method}
     route (assoc :route route)
     path (assoc :path path)
     tenant (assoc :tenant tenant)
     who (assoc :caller who)
     true (assoc :status status :ms (quot (- (System/nanoTime) started) 1000000)))))

(defn- logged
  "Middleware outside the router, so a path no route matches, or a method none answers, is logged
  too: each request's line to `log`, a function of one string."
  [handler router log ^Clock clock]
  (fn [{:keys [request-method uri] :as request}]
    (let [started (System/nanoTime)
          at (Instant/now clock)
          seen (volatile! nil)
          line #(log (log-line at (str/upper-case (name request-method)) (:template (r/match-by-path router uri))
                               uri @seen % started))]
      (try (let [response (handler (assoc request ::seen seen))] (line (:status response)) response)
           (catch Throwable e (line 500) (throw e))))))

(defn handler
  "The Ring handler answering from the ledger of the tenant the request's Bearer token names.
  Options: :tenants; :caller-of, which takes the token and gives {:tenant :scopes :who}, or nil for a
  token that is not good (`kura.adapter.jwt/verifier`); :clock, a java.time.Clock in UTC, whose
  today is the recorded date of every write and the day a backdated fact is before; :new-id, a function of
  no arguments giving a new customer id; :log, optional, a function of one string, which takes each
  request's line of the request log (`log-line`); without it nothing is logged; :operator, optional,
  {:issuer :audience} of the operator's page's sign-in, which serves the page (`operator-page`)
  only when given. A customer id that
  is not a `core/CustomerId` is refused with 400 before it reaches storage, as a malformed date is."
  [{:keys [caller-of log clock operator] :as opts}]
  (let [router (ring/router
                [["/customers" {:post {:middleware [json-body] :handler #(sign-up opts %)}}]
                 ["/customers/:customer-id/owed"
                  {:get {:parameters {:path path-params :query [:map [:start date] [:end date] [:known-on date]]}
                         :handler #(owed opts %)}}]
                 ["/customers/:customer-id/facts"
                  {:post {:parameters {:path path-params} :middleware [json-body] :handler #(record-fact opts %)}}]
                 ["/customers/:customer-id/history"
                  {:get {:parameters {:path path-params} :handler #(history opts %)}}]
                 ["/rules" {:post {:middleware [json-body] :handler #(record-rule opts %)}}]
                 ["/rules/history" {:get {:handler #(rule-history opts %)}}]
                 ["/customers/:customer-id/issued"
                  {:post {:parameters {:path path-params} :middleware [json-body] :handler #(issue opts %)}}]]
                {:data {:coercion malli/coercion
                        :middleware [errors (authenticated caller-of) query-params coercion/coerce-request-middleware]}})
        handler (ring/ring-handler
                 router
                 (ring/create-default-handler
                  {:not-found not-found
                   :method-not-allowed (constantly (refuse 405 "this method is not answered on this path"))}))
        handler (if operator (ring/routes #(operator-page operator %) handler) handler)]
    (if log (logged handler router log clock) handler)))

(defn- json-errors
  "Jetty's error handler, for what Jetty refuses before the handler sees it, such as a path with
  an encoded slash, a control character or an encoded dot segment, or a URI too long. Answered in
  the service's JSON shape, for every method. Jetty's own message is left out: some quote bytes
  of the request. Each answer is logged to `log`, without the path, which Jetty found malformed;
  a request Jetty could not parse at all (`badMessageError`) leaves no line."
  [log ^Clock clock]
  (let [body (fn [status]
               (-> {:error (case (int status)
                             400 "the request is malformed, such as a path with an encoded slash, a control character, or an empty or dot segment"
                             414 "the URI is too long"
                             431 "the request's headers are too large"
                             (HttpStatus/getMessage (int status)))}
                   to-json (.getBytes "UTF-8") ByteBuffer/wrap))]
    (proxy [ErrorHandler] []
      (errorPageForMethod [_] true)
      (generateResponse [^Request request ^Response response status _ _ ^Callback callback]
        (log (log-line (Instant/now clock) (.getMethod request) nil nil nil status (.getBeginNanoTime request)))
        (.put (.getHeaders response) HttpHeader/CONTENT_TYPE "application/json")
        (.write response true (body status) callback))
      ;; a request Jetty could not parse at all, before there is a request to answer
      (badMessageError [status _ ^HttpFields$Mutable fields]
        (.put fields HttpHeader/CONTENT_TYPE "application/json")
        (body status)))))

(defn- to-stdout
  "The request log's sink: one line on standard output, whole, whichever thread writes it."
  [^String line]
  (.println System/out line))

(defmethod ig/init-key ::server
  ;; :port 0 takes a free port; the one bound is read back as ::port, for tests; :caller-of is the
  ;; token verifier, `:kura.adapter.jwt/verifier` in the configuration; :log, optional, the request
  ;; log's sink, standard output unless a test gives its own. The service's day is UTC's, as the
  ;; storage's is
  [_ {:keys [tenants caller-of port log operator] :or {log to-stdout}}]
  (let [clock (Clock/systemUTC)
        random (SecureRandom.)
        ^Server server (jetty/run-jetty (handler {:tenants tenants :caller-of caller-of :clock clock :log log :operator operator
                                                  :new-id #(core/new-customer-id clock random)})
                                        {:port port :join? false
                                                           :configurator #(.setErrorHandler ^Server % (json-errors log clock))})]
    {::server server ::port (.getLocalPort ^ServerConnector (first (.getConnectors server)))}))

(defmethod ig/halt-key! ::server [_ {::keys [^Server server]}] (.stop server))
