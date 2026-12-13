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
  (:import (clojure.lang ExceptionInfo)
           (datomic Connection Database)
           (java.io IOException PrintWriter StringWriter)
           (java.net InetSocketAddress Socket URLDecoder URLEncoder)
           (java.time LocalDate ZoneOffset)
           (java.util.concurrent ExecutionException)))

(def ^:private password-in-uri #"(?<=password=)[^&\s\"]+")

;; Every form a configured secret may be printed in, of every Pro store started in this JVM: the
;; peer and its connections are the JVM's, so an error from any of them may name any store's.
(defonce ^:private secrets (atom #{}))

(defn- forms
  "The secret as given and percent-decoded, each also percent-encoded (a space as + and as %20)."
  [^String s]
  (let [decoded (try (URLDecoder/decode s "UTF-8") (catch IllegalArgumentException _ s))]
    (remove str/blank? (for [x [s decoded]
                             :let [encoded (URLEncoder/encode ^String x "UTF-8")]
                             form [x encoded (str/replace encoded "+" "%20")]]
                         form))))

(defn- hidden
  "The text with every form of a configured secret, and any value after password=, as <hidden>;
  longest first, so a secret that holds another is hidden whole."
  [text]
  (str/replace (reduce #(str/replace %1 %2 "<hidden>") text (sort-by count > @secrets))
               password-in-uri "<hidden>"))

(defn- hiding-password
  "Calls f. An exception whose printed form names a configured secret, in any of its forms, or a
  URI's password, leaves as a new one whose message is its chain's messages with them hidden; the
  original's data and causes are dropped, since they may name them too. Any other exception leaves
  as it is."
  [f]
  (try (f)
       (catch Exception e
         (let [printed (StringWriter.)]
           (.printStackTrace e (PrintWriter. printed))
           (throw (if (= (str printed) (hidden (str printed)))
                    e
                    (ex-info (hidden (str/join "; caused by " (for [c (take-while some? (iterate ex-cause e))]
                                                                (str (.getName (class c)) ": " (ex-message c)))))
                             {})))))))

(extend-protocol datomic/Api
  Connection
  (db-of [conn] (hiding-password #(d/db conn)))
  ;; the peer returns a future; unwrapped so a refused transaction throws what Datomic threw
  (transact-data [conn tx-data]
    (hiding-password #(try @(d/transact conn tx-data) (catch ExecutionException e (throw (or (.getCause e) e))))))
  (t-of [_ tx] (d/tx->t tx))
  Database
  (q* [db query args] (hiding-password #(apply d/q query db args)))
  (as-of [db t] (hiding-password #(d/as-of db t))))

;; the address is a char array, which prints as an opaque object, so neither the record nor an
;; error that carries it shows the password it holds; '*' stands where the database name goes, as
;; Datomic's get-database-names takes it, so it is the first '*' (a database name holds none)
(defn- uri [{:keys [^chars address]} db-name]
  (str/replace-first (String. address) "*" db-name))

;; the peer caches connections by URI, so opening a ledger per request costs a map lookup
(defrecord Tenants [address prefix]
  port/Tenants
  ;; shortcut: `kura.core/ledger-of` calls this on every request, and it lists every database in
  ;; storage, about 6 ms on dev storage, more than the question itself; keep the names for a short
  ;; time, or ask for the one database, when requests must be faster (an issue candidate in PRODUCT.md)
  (tenant-names [this]
    (hiding-password
     #(set (keep (fn [db-name] (when (str/starts-with? db-name prefix) (subs db-name (count prefix))))
                 (d/get-database-names (uri this "*"))))))
  (open [this tenant] (hiding-password #(datomic/->DatomicLedger (d/connect (uri this (str prefix tenant))) nil)))
  ;; A tenant is listed only once its schema is in: its database is made and given the schema
  ;; under a name outside the prefix, then renamed into it. Of creators racing for one tenant, in
  ;; any process, one rename wins; the others' fail, and each deletes its own database and opens
  ;; the winner's. The lock spares callers in this JVM that wasted work.
  ;; shortcut: a creation that dies before its rename leaves its database, never listed; a :fresh
  ;; store deletes it at halt, any other by hand (ARCHITECTURE.md); clean up on create when one
  ;; can be told from a creation still in progress
  (create! [this tenant]
    (hiding-password
     #(locking this
        (when-not (contains? (port/tenant-names this) tenant)
          (let [creating (str "creating-" (random-uuid) "-" prefix tenant)
                conn (do (d/create-database (uri this creating)) (d/connect (uri this creating)))]
            ;; recorded on 1 January 2026, so that any later date can be recorded
            (datomic/transact! conn (LocalDate/of 2026 1 1) datomic/schema)
            ;; the name is never used again
            (d/release conn)
            (try (d/rename-database (uri this creating) (str prefix tenant))
                 (catch ExceptionInfo e
                   (when-not (= :db.error/rename-database-failed (:db/error (ex-data e))) (throw e))
                   ;; the name is taken, by a creator elsewhere whose database has the schema too
                   (d/delete-database (uri this creating))))))
        (port/open this tenant)))))

(defn- check-reachable
  "Throws a plain message unless something listens at host:port within a second: the peer
  itself would retry for minutes before failing."
  [host port]
  (try (with-open [s (Socket.)] (.connect s (InetSocketAddress. ^String host (int port)) 1000))
       (catch IOException e
         (throw (ex-info (str "No Datomic transactor at " host ":" port ". Start it first; for"
                              " development: docker compose -f docker/compose.yaml up -d")
                         {:host host :port port} e)))))

;; issue 20: a schema change reaches every tenant's database when a store starts: each is given
;; the attributes it lacks, recorded on the UTC day of the start, since the recorded date may not
;; go back. A tenant created later, here or by another process, is created with the current schema.
(defn- up-to-date!
  "The tenants, every one of whose databases has the current schema."
  [tenants]
  (let [today (LocalDate/now ZoneOffset/UTC)]
    (doseq [tenant (port/tenant-names tenants)]
      (datomic/up-to-date! (:conn (port/open tenants tenant)) today)))
  tenants)

;; Characters that pass through Datomic's dev URI unchanged. Tried on 1.0.7745 (issue 26): a raw
;; & or # cuts the password, a raw space or %20 fails the URI's parse, and a percent-encoded
;; character reaches storage still encoded, so no form of such a password connects.
(def ^:private dev-password #"[A-Za-z0-9._~-]+")

(defn- address
  "The storage's address, with '*' where the database name goes: :uri as given, or a dev
  transactor's from :host, :port and :password. Throws a plain message for options that cannot
  name one."
  [{:keys [uri host port password]}]
  (cond
    (and uri (or host port password))
    (throw (ex-info "Give either :uri or :host, :port and :password, not both" {}))
    (and uri (not (instance? char/1 uri)))
    (throw (ex-info ":uri should be read with #kura/secret or #kura/secret-from-env" {}))
    (and uri (not (str/includes? (String. ^chars uri) "*")))
    (throw (ex-info ":uri should have * where the database name goes, as Datomic's get-database-names takes it" {}))
    ;; tried on 1.0.7745 (issue 27): a raw # cuts the address, on dev storage and on PostgreSQL alike
    (and uri (str/includes? (String. ^chars uri) "#"))
    (throw (ex-info ":uri holds a #, which cuts the address: percent-encode the password once (# as %23)" {}))
    uri uri
    (not (instance? char/1 password))
    (throw (ex-info ":password should be read with #kura/secret or #kura/secret-from-env" {}))
    (not (re-matches dev-password (String. ^chars password)))
    (throw (ex-info (str "The Datomic password may hold only letters, digits and - . _ ~ : a dev storage address"
                         " cannot carry & # % or a space, raw or percent-encoded. Change storage-datomic-password"
                         " in the transactor's properties and the configured password to match") {}))
    :else
    (char-array (str "datomic:dev://" host ":" port "/*?password=" (String. ^chars password)))))

;; :uri, any storage Datomic's peer can reach, written as Datomic's get-database-names takes it, with
;; '*' for the database name: datomic:sql://*?jdbc:postgresql://host:5432/datomic?user=u&password=p.
;; On PostgreSQL (issue 27, driver 42.7.11) the password is percent-encoded once: raw, & cuts it, %
;; and + are decoded, # cuts the address; encoded twice, it arrives encoded. Only # can be told here.
;; Or :host, :port and :password, the dev transactor's. Either secret is a char array (kura.service's
;; #kura/secret and #kura/secret-from-env), never a string, so it is never printed.
;; :prefix starts the name of every tenant's database; :fresh makes a new one, kura-<uuid>-, whose
;; databases are deleted when the system halts.
;; shortcut: a :uri store's reachability is the peer's own first error: on PostgreSQL (issue 27) after
;; about 10 s of retries (refused, unknown host, wrong password), each logged by Tomcat's JDBC pool on
;; stderr with no secret; 50 s for a host that never answers, 11 s with the driver's connectTimeout=2
;; in the :uri. Check ahead, with a bound of Kura's own, if a start must fail faster
(defmethod ig/init-key ::tenants [_ {:keys [uri host port prefix] :as options}]
  (let [address (address options)
        ;; what comes after the database name holds every credential, in each URI form Datomic
        ;; documents; a password or secret key in it may also be printed alone
        after-name (second (str/split (String. ^chars address) #"\*" 2))]
    (swap! secrets into (mapcat forms (cons after-name (map second (re-seq #"(?:password|secret_key)=([^&#]+)" after-name)))))
    ;; either way round, a database still being created could be listed as a tenant
    (when (and (string? prefix) (or (str/starts-with? "creating-" prefix) (str/starts-with? prefix "creating-")))
      (throw (ex-info ":prefix should neither start nor be the start of \"creating-\", which begins a tenant's database name until its schema is in" {})))
    (if uri
      (try (d/get-database-names (String. ^chars address))
           (catch Exception e
             (throw (ex-info (str "No Datomic storage reached at the configured :uri: " (hidden (str (ex-message e))))
                             {}))))
      (check-reachable host port))
    (let [fresh? (= :fresh prefix)]
      (up-to-date!
       (-> (->Tenants address (if fresh? (str "kura-" (random-uuid) "-") prefix))
           ;; :kura/kept, a store whose databases outlast this process, is read only by the operator's
           ;; command (kura.new-tenant, issue 25), which refuses any other; the core and port never see it
           (assoc (if fresh? ::delete-on-halt :kura/kept) true))))))

(defmethod ig/halt-key! ::tenants [_ {:keys [prefix] :as tenants}]
  (when (::delete-on-halt tenants)
    ;; every database holding the prefix: the tenants', and any creation that died before its rename
    (hiding-password
     #(run! (fn [db-name] (d/delete-database (uri tenants db-name)))
            (filter (fn [db-name] (str/includes? db-name prefix)) (d/get-database-names (uri tenants "*")))))))
