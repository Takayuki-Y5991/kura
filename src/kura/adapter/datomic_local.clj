(ns kura.adapter.datomic-local
  "The Ledger port on Datomic Local through the client API, in memory: one database per tenant,
  named by the store's prefix and the tenant's name."
  (:require [clojure.string :as str]
            [datomic.client.api :as d]
            [integrant.core :as ig]
            [kura.adapter.datomic :as datomic]
            [kura.port :as port])
  (:import (java.time LocalDate)))

;; the client API is the default: its connection and database types are internal to Datomic Local
(extend-protocol datomic/Api
  Object
  (db-of [conn] (d/db conn))
  (transact-data [conn tx-data] (d/transact conn {:tx-data tx-data}))
  (q* [db query args] (apply d/q query db args))
  (as-of [db t] (d/as-of db t))
  ;; the client API has no tx->t; the log gives each transaction's t
  (t-of [conn tx] (:t (first (d/tx-range conn {:start tx :limit 1})))))

(defrecord Tenants [client prefix]
  port/Tenants
  ;; under the lock, so a tenant is not listed while `create!` is still recording its schema
  (tenant-names [this]
    (locking this
      (set (keep #(when (str/starts-with? % prefix) (subs % (count prefix))) (d/list-databases client {})))))
  (open [_ tenant] (datomic/->DatomicLedger (d/connect client {:db-name (str prefix tenant)})))
  (create! [this tenant]
    ;; one creator at a time: the client's create-database answers true whether or not the database
    ;; existed, so two callers could both see it missing and both record the schema; and no reader
    ;; meanwhile, as `tenant-names` takes the same lock. In memory, every caller is in this JVM,
    ;; so a lock is enough; the client API has no rename, which Pro uses instead
    (locking this
      (when-not ((port/tenant-names this) tenant)
        (d/create-database client {:db-name (str prefix tenant)})
        ;; recorded on 1 January 2026, so that any later date can be recorded: a plain transaction
        ;; would stamp it with today
        (datomic/transact! (:conn (port/open this tenant)) (LocalDate/of 2026 1 1) datomic/schema))
      (port/open this tenant))))

;; a new prefix for each system, so each test has tenants of its own; no halt-key!: an in-memory
;; database ends with the JVM
(defmethod ig/init-key ::tenants [_ _]
  (->Tenants (d/client {:server-type :datomic-local :system "kura" :storage-dir :mem})
             (str "kura-" (random-uuid) "-")))
