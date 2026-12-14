(ns kura.adapter.schedule
  "The service's own clock driving the renewal (`kura.core.renewal`): every tenant, once at start
  and every hour after, on the day of the UTC clock. A run is harmless repeated, so the hour only
  bounds how late after midnight a month is issued."
  (:require [integrant.core :as ig]
            [kura.core.renewal :as renewal]
            [kura.port :as port])
  (:import (java.time Clock LocalDate)
           (java.util.concurrent Executors ScheduledExecutorService TimeUnit)))

(defn tick!
  "Renews every tenant's customers on today, and returns what it issued and what failed, by
  tenant: {tenant {:issued n :errors {customer message}}}, leaving out a tenant with neither. One
  tenant failing, as when its storage is gone, is its error under :tenant and stops no other."
  [tenants today]
  (into (sorted-map)
        (for [tenant (sort (port/tenant-names tenants))
              :let [results (try (renewal/renew! (port/open tenants tenant) today)
                                 (catch Exception e {:tenant {:error (ex-message e)}}))
                    issued (count (mapcat #(filter (fn [[step outcome]] (and (= :issue step) (= :issued outcome)))
                                                   (:trail %))
                                          (vals results)))
                    errors (into {} (keep (fn [[k v]] (when-let [e (:error v)] [k e]))) results)]
              :when (or (pos? issued) (seq errors))]
          [tenant (cond-> {:issued issued} (seq errors) (assoc :errors errors))])))

(defn- log-line [today [tenant {:keys [issued errors]}]]
  (str "renewal " today " tenant=" tenant " issued=" issued
       (apply str (for [[who message] errors] (str " error " who ": " message)))))

;; :tenants, the tenants to renew, as the server's; :log, optional, a function of one line, standard
;; output unless a test gives its own; :clock, optional, the UTC clock unless a test gives its own
(defmethod ig/init-key ::renewal [_ {:keys [tenants log clock] :or {log println clock (Clock/systemUTC)}}]
  (let [executor (Executors/newSingleThreadScheduledExecutor)]
    (.scheduleWithFixedDelay executor
                             #(try (let [today (LocalDate/now ^Clock clock)]
                                     (run! (comp log (partial log-line today)) (tick! tenants today)))
                                   ;; an uncaught exception would cancel every later run
                                   (catch Throwable e (log (str "renewal failed: " (ex-message e)))))
                             0 1 TimeUnit/HOURS)
    executor))

(defmethod ig/halt-key! ::renewal [_ ^ScheduledExecutorService executor]
  (.shutdownNow executor))
