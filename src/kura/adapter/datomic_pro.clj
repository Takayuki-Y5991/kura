(ns kura.adapter.datomic-pro
  "The Ledger port on Datomic Pro through the peer API: the same schema, readers and record as
  `kura.adapter.datomic`, with its `Api` calls extended to the peer's connection and database.
  Needs com.datomic/peer, which only the :pro alias puts on the classpath."
  (:require [datomic.api :as d]
            [integrant.core :as ig]
            [kura.adapter.datomic :as datomic])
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
  Database
  (q* [db query args] (apply d/q query db args))
  (as-of [db t] (d/as-of db t)))

(defn ledger
  "The ledger in the database at uri; a new database gets the schema, recorded on 1 January 2026."
  [uri]
  (let [new? (d/create-database uri)
        conn (d/connect uri)]
    (when new? (datomic/transact! conn (LocalDate/of 2026 1 1) datomic/schema))
    (datomic/->DatomicLedger conn)))

(defn- check-reachable
  "Throws a plain message unless something listens at host:port within a second: the peer
  itself would retry for minutes before failing."
  [host port]
  (try (with-open [s (Socket.)] (.connect s (InetSocketAddress. ^String host (int port)) 1000))
       (catch IOException e
         (throw (ex-info (str "No Datomic transactor at " host ":" port ". Start it first; for"
                              " development: docker compose -f docker/compose.yaml up -d")
                         {:host host :port port} e)))))

(defmethod ig/init-key ::ledger
  ;; :db-name names the database, opened or created; :fresh makes a new one named kura-<uuid>,
  ;; deleted when the system halts.
  ;; shortcut: dev-storage URIs only, take the whole URI from the config for PostgreSQL storage
  [_ {:keys [host port password db-name]}]
  (check-reachable host port)
  (let [fresh? (= :fresh db-name)
        uri (str "datomic:dev://" host ":" port "/" (if fresh? (str "kura-" (random-uuid)) db-name)
                 "?password=" password)]
    (cond-> (ledger uri) fresh? (assoc ::delete-on-halt uri))))

(defmethod ig/halt-key! ::ledger [_ ledger]
  (when-let [uri (::delete-on-halt ledger)] (d/delete-database uri)))
