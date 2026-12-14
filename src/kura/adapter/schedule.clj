(ns kura.adapter.schedule
  "The service's own clock driving the renewal (`kura.core.renewal`): every tenant, once at start
  and every hour after, on the day of the UTC clock. A run is harmless repeated, so the hour only
  bounds how late after midnight a month is issued."
  (:require [integrant.core :as ig]
            [kura.core.renewal :as renewal]
            [kura.port :as port])
  (:import (java.time Clock LocalDate)
           (java.util.concurrent Executors ScheduledExecutorService TimeUnit)))

(defn- new-key
  "A key for a collection attempt, unique across tenants, which share the payment port."
  []
  (str "kura_" (random-uuid)))

(defn tick!
  "Renews every tenant's customers on today, collecting through payments (`port/Payments`), and
  returns what it did and what failed, by tenant: {tenant {:issued n :answered n :unanswered n
  :errors {customer message}}}, the counts of months issued and of collection attempts the
  port answered or did not, leaving out a tenant with nothing to tell. One tenant failing, as
  when its storage is gone, is its error under :tenant and stops no other."
  ([tenants today payments] (tick! tenants today payments new-key))
  ([tenants today payments new-key]
   (into (sorted-map)
         (for [tenant (sort (port/tenant-names tenants))
               :let [results (try (renewal/renew! (port/open tenants tenant) today {:payments payments :new-key new-key})
                                  (catch Exception e {:tenant {:error (ex-message e)}}))
                     steps (frequencies (mapcat :trail (vals results)))
                     counts {:issued (steps [:issue :issued] 0)
                             :answered (steps [:charge :answered] 0)
                             :unanswered (steps [:charge :no-answer] 0)}
                     errors (into {} (keep (fn [[k v]] (when-let [e (:error v)] [k e]))) results)]
               :when (or (some pos? (vals counts)) (seq errors))]
           [tenant (cond-> counts (seq errors) (assoc :errors errors))]))))

(defn- log-line [today [tenant {:keys [issued answered unanswered errors]}]]
  (str "renewal " today " tenant=" tenant " issued=" issued " collected=" answered " unanswered=" unanswered
       (apply str (for [[who message] errors] (str " error " who ": " message)))))

;; :tenants, the tenants to renew, as the server's; :payments, the payment port; :log, optional, a function of one line, standard
;; output unless a test gives its own; :clock, optional, the UTC clock unless a test gives its own
(defmethod ig/init-key ::renewal [_ {:keys [tenants payments log clock] :or {log println clock (Clock/systemUTC)}}]
  (let [executor (Executors/newSingleThreadScheduledExecutor)]
    (.scheduleWithFixedDelay executor
                             #(try (let [today (LocalDate/now ^Clock clock)]
                                     (run! (comp log (partial log-line today)) (tick! tenants today payments)))
                                   ;; an uncaught exception would cancel every later run
                                   (catch Throwable e (log (str "renewal failed: " (ex-message e)))))
                             0 1 TimeUnit/HOURS)
    executor))

(defmethod ig/halt-key! ::renewal [_ ^ScheduledExecutorService executor]
  (.shutdownNow executor))
