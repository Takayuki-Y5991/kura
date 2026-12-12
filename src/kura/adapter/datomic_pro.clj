(ns kura.adapter.datomic-pro
  "The Ledger port on Datomic Pro through the peer API: the same schema, readers and record as
  `kura.adapter.datomic`, with its `Api` calls extended to the peer's connection and database.
  One database per tenant on the transactor, named by the store's prefix and the tenant's name.
  Needs com.datomic/peer, which only the :pro alias puts on the classpath."
  (:require [clojure.string :as str]
            [datomic.api :as d]
            [integrant.core :as ig]
            [kura.adapter.datomic :as datomic]
            [kura.port :as port])
  (:import (datomic Connection Database)
           (java.io IOException)
           (java.net InetSocketAddress Socket)
           (java.time LocalDate)
           (java.util.concurrent ExecutionException)))

(extend-protocol datomic/Api
  Connection
  (db-of [conn] (d/db conn))
  ;; the peer returns a future; unwrapped so a refused transaction throws what Datomic threw
  (transact-data [conn tx-data]
    (try @(d/transact conn tx-data) (catch ExecutionException e (throw (or (.getCause e) e)))))
  (t-of [_ tx] (d/tx->t tx))
  Database
  (q* [db query args] (apply d/q query db args))
  (as-of [db t] (d/as-of db t)))

(defn- uri [{:keys [host port password]} db-name]
  (str "datomic:dev://" host ":" port "/" db-name "?password=" password))

;; the peer caches connections by URI, so opening a ledger per request costs a map lookup
(defrecord Tenants [host port password prefix]
  port/Tenants
  ;; shortcut: `kura.core/ledger-of` calls this on every request, and it lists every database in
  ;; storage, about 6 ms on dev storage, more than the question itself; keep the names for a short
  ;; time, or ask for the one database, when requests must be faster (an issue candidate in PRODUCT.md)
  (tenant-names [this]
    (set (keep #(when (str/starts-with? % prefix) (subs % (count prefix))) (d/get-database-names (uri this "*")))))
  (open [this tenant] (datomic/->DatomicLedger (d/connect (uri this (str prefix tenant)))))
  ;; create-database answers false when the database exists, so only its creator records the
  ;; schema; the lock makes the other callers in this JVM wait until the schema is in
  ;; shortcut: a caller in another JVM at the same moment may get the ledger before the schema is
  ;; in, and Datomic does not say whether two at the same instant can both be told true; wait for
  ;; the schema, or create tenants from one process, when more than one process creates them
  (create! [this tenant]
    (locking this
      (let [new? (d/create-database (uri this (str prefix tenant)))
            ledger (port/open this tenant)]
        ;; recorded on 1 January 2026, so that any later date can be recorded
        (when new? (datomic/transact! (:conn ledger) (LocalDate/of 2026 1 1) datomic/schema))
        ledger))))

(defn- check-reachable
  "Throws a plain message unless something listens at host:port within a second: the peer
  itself would retry for minutes before failing."
  [host port]
  (try (with-open [s (Socket.)] (.connect s (InetSocketAddress. ^String host (int port)) 1000))
       (catch IOException e
         (throw (ex-info (str "No Datomic transactor at " host ":" port ". Start it first; for"
                              " development: docker compose -f docker/compose.yaml up -d")
                         {:host host :port port} e)))))

;; :prefix starts the name of every tenant's database; :fresh makes a new one, kura-<uuid>-, whose
;; databases are deleted when the system halts.
;; shortcut: dev-storage URIs only, take the whole URI from the config for PostgreSQL storage
(defmethod ig/init-key ::tenants [_ {:keys [host port password prefix]}]
  (check-reachable host port)
  (let [fresh? (= :fresh prefix)]
    (cond-> (->Tenants host port password (if fresh? (str "kura-" (random-uuid) "-") prefix))
      fresh? (assoc ::delete-on-halt true))))

(defmethod ig/halt-key! ::tenants [_ tenants]
  (when (::delete-on-halt tenants)
    (run! #(d/delete-database (uri tenants (str (:prefix tenants) %))) (port/tenant-names tenants))))
