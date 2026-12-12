(ns kura.adapter.http
  "The ledger's central question over HTTP: what a tenant's customer owes for a period, as known
  on a date, and why. Read-only; one route, answered as JSON from `kura.core` alone, to a caller
  whose Bearer token names that tenant."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [integrant.core :as ig]
            [kura.core :as core]
            [malli.core :as m]
            [malli.error :as me]
            [reitit.coercion.malli :as malli]
            [reitit.ring :as ring]
            [reitit.ring.coercion :as coercion]
            [ring.adapter.jetty :as jetty]
            [ring.middleware.params :refer [wrap-params]])
  (:import (java.io PrintWriter)
           (java.nio ByteBuffer)
           (java.time LocalDate)
           (java.time.format DateTimeParseException)
           (org.eclipse.jetty.http HttpFields$Mutable HttpHeader HttpStatus)
           (org.eclipse.jetty.server Response Server ServerConnector)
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

(def ^:private path-params [:map [:tenant core/Tenant] [:customer-id core/Customer]])

;; what each rule says of an empty name or id
(def ^:private empty-refused (me/humanize (m/explain path-params {:tenant "" :customer-id ""})))

(defn- not-found
  "404, except for the route's path with an empty tenant or customer id: no route matches an empty
  segment, but it is a name or id that breaks its rule, so it is 400 with the rule's message.
  Only empty segments are judged here; any other would have matched the route."
  [{:keys [uri]}]
  (if-let [empty-ones (seq (for [[k id] (map vector [:tenant :customer-id]
                                             (rest (re-matches #"/tenants/([^/]*)/customers/([^/]*)/owed" uri)))
                                 :when (= "" id)]
                             k))]
    (refuse 400 (described (select-keys empty-refused empty-ones)))
    (refuse 404 "no such path")))

(defn- authenticated
  "Middleware: a request whose Bearer token names a tenant (`tenant-of`, a function from the token
  to the tenant or nil) goes on with that tenant as ::caller; any other is 401, before parameters
  are read and before storage. The token is neither logged nor echoed."
  [tenant-of]
  (fn [handler]
    (fn [request]
      (let [token (some->> (get-in request [:headers "authorization"]) (re-matches #"(?i)Bearer +(\S+)") second)]
        (if-let [caller (some-> token tenant-of)]
          (handler (assoc request ::caller caller))
          (assoc-in (refuse 401 (if token "the access token is not valid" "a Bearer access token is required"))
                    [:headers "WWW-Authenticate"] "Bearer"))))))

(defn- owed [tenants {caller ::caller
                      {{:keys [tenant customer-id]} :path {:keys [start end known-on]} :query} :parameters}]
  (cond
    ;; before the tenant is looked up, with one answer, so whether that tenant exists stays unknown
    (not (core/may-read? caller tenant)) (refuse 403 "the access token does not open this tenant's ledger")
    ;; the period next, so a malformed request costs no storage call
    (not (.isAfter ^LocalDate end start)) (refuse 400 (str "end " end " should be after start " start))
    :else
    (if-let [ledger (core/ledger-of tenants tenant)]
      ;; a second read of the ledger; reading once would mean changing what `owed-as-known` returns
      (if (core/on-record? ledger customer-id known-on)
        (respond 200 (core/owed-as-known ledger customer-id {:start start :end end} known-on))
        (refuse 404 (str "no customer " (pr-str customer-id) " is on record as known on " known-on)))
      (refuse 404 (str "no tenant " (pr-str tenant))))))

(defn- errors
  "A parameter the coercion refused, as 400 with each parameter named; a service this one depends
  on being unavailable (an ex-info of :type :kura/unavailable, such as the token issuer's key set
  not fetched), as 503; anything else thrown, as 500. The last two with a plain message, and the
  stack trace on stderr."
  [handler]
  (fn [request]
    (try (handler request)
         ;; Throwable, so that not even an Error reaches the servlet container, whose page is HTML
         (catch Throwable e
           (case (:type (ex-data e))
             :reitit.coercion/request-coercion (refuse 400 (described (me/humanize (ex-data e))))
             (do (.printStackTrace e (PrintWriter. ^java.io.Writer *err* true))
                 (if (= :kura/unavailable (:type (ex-data e)))
                   (refuse 503 "a service this one depends on is unavailable; try again later")
                   (refuse 500 "the service failed to answer; the cause is in its error output"))))))))

(defn handler
  "The Ring handler answering from the tenants' ledgers, each request from the ledger of the
  tenant its path names, if its Bearer token names that tenant: `tenant-of` takes the token and
  gives the tenant, or nil for a token that is not good (`kura.adapter.jwt/verifier`). A name
  that is not a `core/Tenant`, or an id that is not a `core/Customer`, is refused with 400 before
  it reaches storage, as a malformed date is: it names no tenant or customer, whichever exist."
  [tenants tenant-of]
  (ring/ring-handler
   (ring/router
    ["/tenants/:tenant/customers/:customer-id/owed"
     {:get {:parameters {:path path-params
                         :query [:map [:start date] [:end date] [:known-on date]]}
            :handler #(owed tenants %)}}]
    {:data {:coercion malli/coercion
            :middleware [errors (authenticated tenant-of) wrap-params coercion/coerce-request-middleware]}})
   (ring/create-default-handler
    {:not-found not-found
     :method-not-allowed (constantly (refuse 405 "only GET is answered"))})))

(defn- json-errors
  "Jetty's error handler, for what Jetty refuses before the handler sees it, such as a path with
  an encoded slash, a control character or an encoded dot segment, or a URI too long. Answered in
  the service's JSON shape, for every method. Jetty's own message is left out: some quote bytes
  of the request."
  []
  (let [body (fn [status]
               (-> {:error (case (int status)
                             400 "the request is malformed, such as a path with an encoded slash, a control character, or an empty or dot segment"
                             414 "the URI is too long"
                             431 "the request's headers are too large"
                             (HttpStatus/getMessage (int status)))}
                   to-json (.getBytes "UTF-8") ByteBuffer/wrap))]
    (proxy [ErrorHandler] []
      (errorPageForMethod [_] true)
      (generateResponse [_ ^Response response status _ _ ^Callback callback]
        (.put (.getHeaders response) HttpHeader/CONTENT_TYPE "application/json")
        (.write response true (body status) callback))
      ;; a request Jetty could not parse at all, before there is a request to answer
      (badMessageError [status _ ^HttpFields$Mutable fields]
        (.put fields HttpHeader/CONTENT_TYPE "application/json")
        (body status)))))

(defmethod ig/init-key ::server
  ;; :port 0 takes a free port; the one bound is read back as ::port, for tests; :tenant-of is the
  ;; token verifier, `:kura.adapter.jwt/verifier` in the configuration
  [_ {:keys [tenants tenant-of port]}]
  (let [^Server server (jetty/run-jetty (handler tenants tenant-of) {:port port :join? false
                                                           :configurator #(.setErrorHandler ^Server % (json-errors))})]
    {::server server ::port (.getLocalPort ^ServerConnector (first (.getConnectors server)))}))

(defmethod ig/halt-key! ::server [_ {::keys [^Server server]}] (.stop server))
