(ns kura.adapter.http
  "The ledger's central question over HTTP: what a tenant's customer owes for a period, as known
  on a date, and why. Read-only; one route, answered as JSON from `kura.core` alone."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [integrant.core :as ig]
            [kura.core :as core]
            [malli.error :as me]
            [reitit.coercion.malli :as malli]
            [reitit.ring :as ring]
            [reitit.ring.coercion :as coercion]
            [ring.adapter.jetty :as jetty]
            [ring.middleware.params :refer [wrap-params]])
  (:import (java.io PrintWriter)
           (java.time LocalDate)
           (java.time.format DateTimeParseException)
           (org.eclipse.jetty.server Server ServerConnector)))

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

(defn- owed [tenants {{{:keys [tenant customer-id]} :path {:keys [start end known-on]} :query} :parameters}]
  ;; the period first, so a malformed request costs no storage call
  (if-not (.isAfter ^LocalDate end start)
    (refuse 400 (str "end " end " should be after start " start))
    (if-let [ledger (core/ledger-of tenants tenant)]
      ;; a second read of the ledger; reading once would mean changing what `owed-as-known` returns
      (if (core/on-record? ledger customer-id known-on)
        (respond 200 (core/owed-as-known ledger customer-id {:start start :end end} known-on))
        (refuse 404 (str "no customer " (pr-str customer-id) " is on record as known on " known-on)))
      (refuse 404 (str "no tenant " (pr-str tenant))))))

(defn- errors
  "A parameter the coercion refused, as 400 with each parameter named; anything else thrown, as
  500 with a plain message, and its stack trace on stderr."
  [handler]
  (fn [request]
    (try (handler request)
         (catch Exception e
           (if (= :reitit.coercion/request-coercion (:type (ex-data e)))
             (refuse 400 (str/join "; " (for [[k [message]] (me/humanize (ex-data e))]
                                          (str (name k) ": " message))))
             (do (.printStackTrace e (PrintWriter. ^java.io.Writer *err* true))
                 (refuse 500 "the service failed to answer; the cause is in its error output")))))))

(defn handler
  "The Ring handler answering from the tenants' ledgers, each request from the ledger of the
  tenant its path names. A name that is not a `core/Tenant`, or an id that is not a `core/Customer`,
  is refused with 400 before it reaches storage, as a malformed date is: it names no tenant or
  customer, whichever exist."
  [tenants]
  (ring/ring-handler
   (ring/router
    ["/tenants/:tenant/customers/:customer-id/owed"
     {:get {:parameters {:path [:map [:tenant core/Tenant] [:customer-id core/Customer]]
                         :query [:map [:start date] [:end date] [:known-on date]]}
            :handler #(owed tenants %)}}]
    {:data {:coercion malli/coercion
            :middleware [errors wrap-params coercion/coerce-request-middleware]}})
   (ring/create-default-handler
    {:not-found (constantly (refuse 404 "no such path"))
     :method-not-allowed (constantly (refuse 405 "only GET is answered"))})))

(defmethod ig/init-key ::server
  ;; :port 0 takes a free port; the one bound is read back as ::port, for tests
  [_ {:keys [tenants port]}]
  (let [^Server server (jetty/run-jetty (handler tenants) {:port port :join? false})]
    {::server server ::port (.getLocalPort ^ServerConnector (first (.getConnectors server)))}))

(defmethod ig/halt-key! ::server [_ {::keys [^Server server]}] (.stop server))
