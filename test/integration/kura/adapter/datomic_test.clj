(ns kura.adapter.datomic-test
  "Shapes written before an attribute existed still read back: written here by hand, through
  the connection, because the port only takes today's shapes. A tenant created by several callers
  at once gets the schema once, and is never listed before it. The Pro password is never printed.
  A customer's history tells each write about it, read from the store's history."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.walk :as walk]
            [integrant.core :as ig]
            [kura.adapter.datomic :as datomic]
            [kura.core :as core]
            [kura.port :as port]
            [kura.issued-test :refer [adjustment change-plan! figures issue! issued ledger-with-rules october
                                      sign-up!]]
            [kura.slice-test :refer [date]]
            [kura.service :as service]
            [kura.system :as system])
  (:import (clojure.lang ExceptionInfo)
           (java.time LocalDate)
           (java.util.concurrent CyclicBarrier TimeUnit)))

;; the tests that need Datomic Pro's rename, or its password, check more when it is the storage
(def ^:private pro? (str/starts-with? (str (System/getProperty "kura.config")) "pro"))

(defn- inst [s] (datomic/->inst (date s)))

(defn- store-options [] (val (ig/find-derived-1 (service/config) :kura/tenants)))

(defn- address-with-password
  "The configured :uri with this password written in it (PostgreSQL storage), or the dev
  transactor's address."
  [written]
  (if-let [uri (:uri (store-options))]
    (str/replace (String. ^chars uri) #"password=[^&]*" (fn [_] (str "password=" written)))
    (str "datomic:dev://localhost:4334/*?password=" written)))

(deftest an-issued-fact-from-before-still-reads-back
  (let [ledger (ledger-with-rules)]
    (sign-up! ledger "c3" :basic)
    ;; an older shape, written by hand on purpose: amounts only
    (datomic/transact! (:conn ledger) (date "2026-10-02")
                       [{:issued/customer [:customer/id "c3"] :issued/period-start (inst "2026-10-01")
                         :issued/subtotal 3100 :issued/tax 310 :issued/total 3410}])
    (testing "it reads back with the keys it has, no lines and no reasons"
      (is (= [{:subtotal 3100 :tax 310 :total 3410 :recorded (date "2026-10-02")}]
             (map #(dissoc % :id) (issued ledger "2026-10-02" "c3")))))
    (testing "it counts in the adjustment, so nothing is left to issue, and issuing nothing is refused"
      (is (= :none (:action (adjustment ledger "2026-10-02" "c3"))))
      (is (thrown-with-msg? ExceptionInfo #"Nothing to issue"
                            (core/issue! ledger (date "2026-10-03") "c3" october))))
    (change-plan! ledger "2026-10-10" "c3" :pro "2026-10-15")
    (testing "Basic 14 days (1400) + Pro 17 days (3400) = 5280 with tax, less 3410 issued: 1870 charged"
      (is (= {:subtotal 1700 :tax 170 :total 1870 :action :charge}
             (select-keys (issue! ledger "2026-10-11" "c3") [:subtotal :tax :total :action]))))
    (testing "the old fact and the new one read back side by side, only the new one with lines"
      (is (= #{[3410 nil] [1870 [{:plan :basic :days 14 :amount 1400} {:plan :pro :days 17 :amount 3400}]]}
             (set (map (juxt :total #(some-> (:lines %) figures)) (issued ledger "2026-10-11" "c3"))))))))

(deftest a-price-from-before-the-tax-treatment-is-exclusive
  (let [ledger (system/ledger)]
    ;; an older shape, written by hand on purpose: no tax treatment
    (datomic/transact! (:conn ledger) (date "2026-09-01")
                       [{:price/plan :basic :price/monthly-yen 3100 :price/effective-from (inst "2026-01-01")}
                        {:tax/percent 10 :tax/effective-from (inst "2026-01-01")}])
    (sign-up! ledger "c1" :basic)
    (let [inv (get-in (adjustment ledger "2026-10-01" "c1") [:because :invoice])]
      (testing "it reads back without a tax treatment, and the tax is added on top: 3100 + 310"
        (is (= {:plan :basic :yen 3100 :from (date "2026-01-01") :recorded (date "2026-09-01")}
               (dissoc (get-in inv [:lines 0 :because :price]) :id)))
        (is (= [3100 310 3410] ((juxt :subtotal :tax :total) inv)))))))

(deftest a-tenant-created-at-once-by-several-callers-gets-the-schema-once
  (let [tenants (system/tenants)
        start (java.util.concurrent.CountDownLatch. 1)
        callers (doall (repeatedly 8 #(future (.await start) (core/create-tenant! tenants "acme"))))
        _ (.countDown start)
        ledgers (mapv deref callers)
        db (datomic/db-of (:conn (first ledgers)))]
    (is (= #{"acme"} (port/tenant-names tenants)))
    (testing "one transaction holds the schema: the only one stamped 1 January 2026"
      (is (= [[1]] (datomic/q* db '[:find (count ?t) :in $ ?i :where [?t :db/txInstant ?i]]
                               [(inst "2026-01-01")]))))
    (testing "every caller gets a ledger it can ask"
      (is (every? #(false? (core/on-record? % "c1" (date "2026-11-10"))) ledgers)))))

(defn- schema-in? [tenants tenant]
  (boolean (seq (datomic/q* (datomic/db-of (:conn (port/open tenants tenant)))
                            '[:find ?a :where [?a :db/ident :customer/id]] []))))

(deftest a-tenant-is-never-listed-before-its-schema-is-in
  (let [tenants (system/tenants)
        recording (promise)
        go-on (promise)
        transact! datomic/transact!]
    ;; the creation is held just before it records the schema, and the tenants are asked meanwhile
    (with-redefs [datomic/transact! (fn [& args] (deliver recording true) @go-on (apply transact! args))]
      (let [created (future (core/create-tenant! tenants "acme"))
            _ (deref recording 10000 nil)
            asked (future (let [names (port/tenant-names tenants)] [names (when (names "acme") (schema-in? tenants "acme"))]))
            meanwhile (deref asked 500 :still-waiting)]
        (deliver go-on true)
        @created
        (testing "asked meanwhile, it is not listed (Pro), or the question waits for the creation (Local)"
          (is (if pro? (= [#{} nil] meanwhile) (= :still-waiting meanwhile))))
        (testing "once listed, it has its schema, for the question that waited too"
          (is (= #{"acme"} (port/tenant-names tenants)))
          (is (schema-in? tenants "acme"))
          (when-not pro? (is (= [#{"acme"} true] @asked))))))))

(deftest creators-in-two-processes-racing-for-a-tenant-leave-one-database-with-the-schema-once
  ;; Pro only: Datomic Local in memory has one process, and its client API has no rename
  (when pro?
    (let [tenants (system/tenants)
          ;; another record of the same store: another lock, as another JVM's would be
          elsewhere (assoc tenants ::elsewhere true)
          both (CyclicBarrier. 2)
          transact! datomic/transact!
          names #((requiring-resolve 'datomic.api/get-database-names) ((requiring-resolve 'kura.adapter.datomic-pro/uri) tenants "*"))]
      ;; each record's first creator records the schema only once the other's has come as far, so
      ;; both reach the rename, and one of them loses
      (with-redefs [datomic/transact! (fn [& args] (.await both 10 TimeUnit/SECONDS) (apply transact! args))]
        (let [ledgers (mapv deref (doall (for [t (take 8 (cycle [tenants elsewhere]))]
                                           (future (core/create-tenant! t "acme")))))]
          (is (= #{"acme"} (port/tenant-names tenants) (port/tenant-names elsewhere)))
          (testing "one transaction holds the schema"
            (is (= [[1]] (datomic/q* (datomic/db-of (:conn (first ledgers)))
                                     '[:find (count ?t) :in $ ?i :where [?t :db/txInstant ?i]]
                                     [(inst "2026-01-01")]))))
          (testing "the loser deleted its database: only the tenant's holds the prefix"
            (is (= [(str (:prefix tenants) "acme")] (filter #(str/includes? % (:prefix tenants)) (names)))))
          (testing "every caller gets a ledger it can ask"
            (is (every? #(false? (core/on-record? % "c1" (date "2026-11-10"))) ledgers))))))))

(defn- printed
  "Everything a stack trace of the exception shows, the data of each exception in its chain too."
  [^Throwable e]
  (let [w (java.io.StringWriter.)]
    (.printStackTrace e (java.io.PrintWriter. w))
    (str w (pr-str (map ex-data (take-while some? (iterate ex-cause e)))))))

(defn- caught-with-stderr
  "What f throws, and what was written to stderr, Java's and Clojure's, meanwhile."
  [f]
  (let [err (java.io.ByteArrayOutputStream.)
        java-err System/err
        clojure-err (java.io.StringWriter.)]
    (System/setErr (java.io.PrintStream. err true))
    (try [(binding [*err* clojure-err] (try (f) nil (catch Throwable e e)))
          (str err clojure-err)]
         (finally (System/setErr java-err)))))

(defmethod ig/init-key ::fails [_ _] (throw (IllegalStateException. "a later key failed")))

(deftest the-password-is-never-printed
  ;; the configured password; under Local there is none, so these hold trivially
  (let [{:keys [password uri]} (store-options)
        password (or (some-> password String.) (some->> uri String. (re-find #"password=([^&]+)") second) "kura-dev")
        tenants (system/tenants)]
    (testing "printing the tenants"
      (doseq [s [(pr-str tenants) (str tenants) (with-out-str (print-method tenants *out*)) (with-out-str (print tenants))]]
        (is (not (str/includes? s password)))))
    (testing "the password from the environment: the variable's value, or a plain error"
      (let [from-env (get @#'service/readers 'kura/secret-from-env)]
        (is (= (System/getenv "PATH") (String. ^chars (from-env "PATH"))))
        (is (thrown-with-msg? ExceptionInfo #"^The environment variable KURA_NO_SUCH_VARIABLE is not set"
                              (from-env "KURA_NO_SUCH_VARIABLE")))))
    (testing "a failed start, whose error holds the started tenants and their options"
      (let [config (assoc (service/config) ::fails {:tenants (ig/ref :kura/tenants)})
            _ (ig/load-namespaces config [::fails])
            [e err] (caught-with-stderr #(ig/init config [::fails]))]
        (ig/halt! (:system (ex-data e)))
        (is (str/includes? (printed e) ":prefix") "the tenants are in what is printed")
        (is (not (str/includes? (str (printed e) err) password)))))
    (testing "a refused transaction"
      (let [[e err] (caught-with-stderr #(datomic/transact! (:conn (core/create-tenant! tenants "acme")) (date "2026-09-01")
                                                            [{:no/such 1}]))]
        (is e)
        (is (not (str/includes? (str (printed e) err) password)))))
    (testing "a peer error that names the URI, with a database name the tenant rule would refuse"
      (let [[e err] (caught-with-stderr #(port/open tenants "not a name"))]
        (is e)
        (is (not (str/includes? (str (printed e) err) password)))
        (when pro?
          ;; dev storage's message names the whole URI; PostgreSQL storage's only the database
          (is (str/includes? (ex-message e) (if (:uri (store-options)) "-not a name in catalog" "-not a name<hidden>"))
              "the rest of the message is kept"))))))

;; the store's whole address from the configuration, a password the dev address cannot
;; carry, and a secret hidden in whatever form it is printed. Pro only: Local has no address or secret

(defn- pro-start
  "What starting the Pro tenants with these options throws, or nil, and what went to stderr meanwhile."
  [options]
  (require 'kura.adapter.datomic-pro)
  (caught-with-stderr #(ig/halt-key! :kura.adapter.datomic-pro/tenants
                                     (ig/init-key :kura.adapter.datomic-pro/tenants (merge {:prefix :fresh} options)))))

(deftest a-store-is-named-by-its-whole-address
  (when pro?
    (let [tenants (system/tenants (if (:uri (store-options))
                                    {}
                                    {:host nil :port nil :password nil
                                     :uri (char-array "datomic:dev://localhost:4334/*?password=kura-dev")}))]
      (core/create-tenant! tenants "acme")
      (is (= #{"acme"} (port/tenant-names tenants)) "on dev storage, or the configured :uri's (PostgreSQL)"))
    (testing "an address without * for the database name, with a raw #, or beside a dev transactor's options, is refused"
      (is (re-find #"^:uri should have \*" (ex-message (first (pro-start {:uri (char-array "datomic:dev://localhost:4334/db")})))))
      (is (re-find #"^:uri holds a #, which cuts the address" (ex-message (first (pro-start {:uri (char-array "datomic:dev://localhost:1/*?password=a#b")})))))
      (is (re-find #"^Give either :uri" (ex-message (first (pro-start {:uri (char-array "datomic:dev://localhost:4334/*")
                                                                         :host "localhost"}))))))))

(deftest a-password-the-dev-address-cannot-carry-is-refused-before-any-connection
  (when pro?
    ;; port 1: nothing listens there, so a connection attempt would say so instead
    (doseq [password ["a&b" "a#b" "a%41b" "a b" "a%26b"]]
      (is (re-find #"^The Datomic password may hold only letters, digits and - \. _ ~"
                   (ex-message (first (pro-start {:host "localhost" :port 1 :password (char-array password)}))))))
    (is (re-find #"^No Datomic transactor at localhost:1\."
                 (ex-message (first (pro-start {:host "localhost" :port 1 :password (char-array "Az09-._~")}))))
        "every character it allows gets as far as the connection")))

(deftest a-secret-is-hidden-in-whatever-form-it-is-printed
  (when pro?
    ;; made here, so no real secret is at stake; still never an assertion's message, so a failure
    ;; does not print it. No secret is a prefix of another, so hiding one cannot hide another by chance
    (let [forms (fn [secret] (let [encoded (java.net.URLEncoder/encode ^String secret "UTF-8")]
                               [secret encoded (str/replace encoded "+" "%20")]))
          shown? (fn [secret [e err]] (boolean (some #(str/includes? (str (some-> e printed) err) %) (forms secret))))
          ;; written percent-encoded in the address, as an operator would; printed raw, + or %20
          secret (str "A&b#c d%41" (random-uuid))
          [_ encoded] (forms secret)
          ;; written raw: the space fails the URI's parse, whose message quotes the whole address
          raw (str "B9 x%41" (random-uuid))]
      (testing "a store that fails at start, its address holding the secret"
        (doseq [[secret written] [[secret encoded] [raw raw]]]
          (let [[e :as caught] (pro-start {:uri (char-array (address-with-password written))})]
            (is (re-find #"^No Datomic storage reached at the configured :uri: " (ex-message e)))
            (is (not (shown? secret caught))))))
      (testing "PostgreSQL not reached: one plain line"
        ;; port 1: nothing listens there
        (let [[e :as caught] (pro-start {:uri (char-array (str "datomic:sql://*?jdbc:postgresql://localhost:1/datomic?user=kura&password=" encoded))})]
          (is (str/starts-with? (ex-message e) "No Datomic storage reached at the configured :uri: org.postgresql.util.PSQLException: Connection to localhost:1 refused"))
          (is (not (shown? secret caught)))))
      (testing "an error naming the secret in any form, without password= before it: in its message, its data, a cause"
        (doseq [form (forms secret)
                thrown [(ex-info (str "failed: " form) {}) (ex-info "failed" {:k form})
                        (RuntimeException. "outer" (IllegalStateException. (str "inner " form)))]]
          (let [caught (caught-with-stderr #((requiring-resolve 'kura.adapter.datomic-pro/hiding-password) (fn [] (throw thrown))))]
            (is (first caught))
            (is (not (shown? secret caught))))))
      (testing "an error naming no secret leaves as it is"
        (let [thrown (IllegalStateException. "no secret here")]
          (is (identical? thrown (first (caught-with-stderr #((requiring-resolve 'kura.adapter.datomic-pro/hiding-password)
                                                               (fn [] (throw thrown))))))))))))

;; the sign-up key's schema change, and the key's own refusal

(def ^:private key-attributes #{:customer/sign-up-key :customer/sign-up-request})
(def ^:private schema-without-key-attributes (vec (remove (comp key-attributes :db/ident) datomic/schema)))

(defn- ident-ids [conn idents]
  (set (map first (datomic/q* (datomic/db-of conn) '[:find ?e :in $ [?i ...] :where [?e :db/ident ?i]] [idents]))))

(defn- old-tenant
  "A tenant of the store made with `schema-without-key-attributes`, holding S1 of `kura.slice-test` for c1."
  [tenants]
  (doto (with-redefs [datomic/schema schema-without-key-attributes] (core/create-tenant! tenants "old"))
    (core/record! (date "2026-09-01") [{:fact :price :plan :basic :yen 3100 :from (date "2026-01-01") :tax-treatment :exclusive}
                                       {:fact :price :plan :pro :yen 6200 :from (date "2026-01-01") :tax-treatment :exclusive}
                                       {:fact :tax-rate :percent 10 :from (date "2026-01-01")}])
    (core/record! (date "2026-10-01") [{:fact :sign-up :customer "c1" :plan :basic :from (date "2026-10-01")}])
    (core/record! (date "2026-11-10") [{:fact :plan-change :customer "c1" :plan :pro :from (date "2026-10-15")}])))

(def ^:private known-on ["2026-09-30" "2026-10-01" "2026-11-09" "2026-11-10" "2026-11-14"])
(defn- what-it-knew [ledger] (mapv #(port/knowledge ledger "c1" (date "2026-10-01") (date %)) known-on))

(defn- counter [] (let [n (atom 0)] #(format "cus_01JF3R%020d" (swap! n inc))))

(deftest asserting-the-schema-again-changes-nothing
  (let [conn (:conn (system/ledger))
        result (datomic/transact! conn (date "2026-02-01") datomic/schema)]
    (is (= 1 (count (:tx-data result))) "only the transaction's own instant")
    (is (nil? (datomic/up-to-date! conn (date "2026-02-02"))) "and a database that has it all is left alone")))

(deftest a-tenant-made-before-the-key-takes-keys-once-a-store-starts
  (let [store (system/tenants)
        before (old-tenant store)
        knew (what-it-knew before)
        today (java.time.LocalDate/now java.time.ZoneOffset/UTC)]
    (testing "before the start, its database has no key attributes, and a sign-up under a key fails"
      (is (empty? (ident-ids (:conn before) key-attributes)))
      (is (thrown? Exception (core/sign-up! before today (counter) {:plan :basic :from today} "k1" #{"ledger:write" "ledger:backdate"}))))
    ;; a store started on the same storage, as the service is after an upgrade
    (let [started (system/tenants {:prefix (:prefix store)})
          ledger (core/ledger-of started "old")]
      (testing "the start gave it the attributes, in one transaction recorded on the UTC day of the start"
        (is (= 2 (count (ident-ids (:conn ledger) key-attributes))))
        (is (= [[1]] (datomic/q* (datomic/db-of (:conn ledger)) '[:find (count ?t) :in $ ?i :where [?t :db/txInstant ?i]]
                                 [(datomic/->inst today)]))))
      (testing "what it knew on every date before is the same"
        (is (= knew (what-it-knew ledger))))
      (testing "it takes a key: the same sign-up sent again is the same customer"
        (let [new-id (counter)
              first-time (core/sign-up! ledger today new-id {:plan :basic :from today} "k1" #{"ledger:write" "ledger:backdate"})]
          (is (= first-time (core/sign-up! ledger today new-id {:plan :basic :from today} "k1" #{"ledger:write" "ledger:backdate"})))
          (is (core/on-record? ledger (:customer-id first-time) today) "a sign-up recorded on the day of the upgrade is known that day")))
      (testing "another start transacts nothing more"
        (system/tenants {:prefix (:prefix store)})
        (is (= [[2]] (datomic/q* (datomic/db-of (:conn ledger)) '[:find (count ?t) :in $ ?i :where [?t :db/txInstant ?i]]
                                 [(datomic/->inst today)]))
            "the upgrade and the sign-up")))))

(deftest an-upgrade-recorded-on-a-day-hides-nothing-recorded-that-day
  ;; Datomic, asked as of an instant, keeps only the first transaction stamped with it; the
  ;; upgrade is stamped with a day's midnight, like the facts recorded that day after it
  (let [ledger (old-tenant (system/tenants))
        knew (what-it-knew ledger)
        conn (:conn ledger)
        old-ids (ident-ids conn (map :db/ident schema-without-key-attributes))
        result (datomic/up-to-date! conn (date "2026-11-15"))]
    (testing "the upgrade asserts nothing about the attributes that were there"
      (is (seq (:tx-data result)))
      (is (not-any? old-ids (map :e (:tx-data result)))))
    (core/record! ledger (date "2026-11-15") [{:fact :plan-change :customer "c1" :plan :basic :from (date "2026-11-01")}])
    (let [{:keys [customer-id]} (core/sign-up! ledger (date "2026-11-15") (counter) {:plan :pro :from (date "2026-11-15")} "k1" #{"ledger:write" "ledger:backdate"})]
      (core/record! ledger (date "2026-11-16") [{:fact :cancellation :customer "c1" :from (date "2026-12-01") :reason :customer-request}])
      (testing "as known on the day of the upgrade, once a later day is recorded: both of that day's recordings"
        (is (= [(date "2026-10-01") (date "2026-10-15") (date "2026-11-01")]
               (sort (map :from (:changes (port/knowledge ledger "c1" (date "2026-11-01") (date "2026-11-15")))))))
        (is (core/on-record? ledger customer-id (date "2026-11-15"))))
      (testing "as known before it, the same as before the upgrade"
        (is (= knew (what-it-knew ledger)))))))

(deftest a-key-taken-by-another-writer-is-found-not-doubled
  ;; as when another process records under the key between this one's question and its write:
  ;; the port's write, asked directly, bypasses the core and its lock
  (let [ledger (system/ledger)
        today (date "2026-10-01")
        sign-up #(hash-map :fact :sign-up :customer % :plan :basic :from today)]
    (core/record! ledger (date "2026-09-01") [{:fact :price :plan :basic :yen 3100 :from (date "2026-01-01") :tax-treatment :exclusive}])
    (is (nil? (port/record-sign-up! ledger today (sign-up "cus_01JF3R00000000000000000001") "k1" {:plan :basic :from today})))
    (is (= {:customer "cus_01JF3R00000000000000000001" :details {:plan :basic :from today} :recorded-on today}
           (port/record-sign-up! ledger today (sign-up "cus_01JF3R00000000000000000002") "k1" {:plan :basic :from today})))
    (is (not (core/on-record? ledger "cus_01JF3R00000000000000000002" today)) "the second customer is not recorded")
    (is (= (port/sign-up-under ledger "k1")
           {:customer "cus_01JF3R00000000000000000001" :details {:plan :basic :from today} :recorded-on today}))))

;; who made each write

(defn- by-of
  "Who recorded each thing the ledger knows of c1's October as known on the date, by where it shows."
  [ledger known-on]
  (let [{:keys [changes prices tax-rates issued credits]} (port/knowledge ledger "c1" (date "2026-10-01") (date known-on))]
    {:changes (set (map (juxt :from :recorded-by) changes))
     :prices (set (map (juxt :plan :recorded-by) prices))
     :tax-rates (set (map :recorded-by tax-rates))
     :issued (mapv :recorded-by issued)
     :credits (mapv :recorded-by credits)}))

(deftest a-ledger-acting-as-someone-signs-its-writes-and-one-that-is-not-signs-none
  (let [ledger (system/ledger)
        rules (core/acting-as ledger "rules-desk")]
    (core/record! rules (date "2026-09-01") [{:fact :price :plan :basic :yen 3100 :from (date "2026-01-01") :tax-treatment :exclusive}
                                             {:fact :tax-rate :percent 10 :from (date "2026-01-01")}
                                             {:fact :policy :plan :basic :on-overpayment :carry-credit :from (date "2026-01-01")}])
    (core/record! ledger (date "2026-09-01") [{:fact :price :plan :pro :yen 6200 :from (date "2026-01-01") :tax-treatment :exclusive}])
    (core/sign-up! (core/acting-as ledger "front-desk") (date "2026-10-01") (constantly "c1") {:plan :basic :from (date "2026-10-01")}
                   "k1" #{"ledger:write"})
    (core/issue! (core/acting-as ledger "billing") (date "2026-10-02") "c1" october)
    (testing "each write shows who made it; the unsigned one, no one: the key is absent"
      (is (= {:changes #{[(date "2026-10-01") "front-desk"]} :prices #{[:basic "rules-desk"] [:pro nil]}
              :tax-rates #{"rules-desk"} :issued ["billing"] :credits []}
             (by-of ledger "2026-10-02")))
      (is (not-any? #(contains? % :recorded-by) (filter #(= :pro (:plan %)) (:prices (port/knowledge ledger "c1" (date "2026-10-01") (date "2026-10-02")))))))
    (testing "the same sign-up sent again under its key by another caller records nothing: the first caller shows"
      (core/sign-up! (core/acting-as ledger "retrier") (date "2026-10-02") (constantly "c2") {:plan :basic :from (date "2026-10-01")}
                     "k1" #{"ledger:write"})
      (is (= #{[(date "2026-10-01") "front-desk"]} (:changes (by-of ledger "2026-10-02")))))
    (testing "a correction the same day shows who corrected, though both carry that day's time; the issue as issued keeps its own"
      (core/record! (core/acting-as ledger "auditor") (date "2026-10-02") [{:fact :price :plan :basic :yen 3000 :from (date "2026-01-01") :tax-treatment :exclusive}])
      (core/record! (core/acting-as ledger "auditor") (date "2026-10-02") [{:fact :price :plan :pro :yen 6000 :from (date "2026-01-01") :tax-treatment :exclusive}])
      (is (= #{[:basic "auditor"] [:pro "auditor"]} (:prices (by-of ledger "2026-10-02"))))
      ;; recorded and corrected on one day, the two transactions carry the same time: the later t decides
      (doseq [[who yen] [["first" 9000] ["second" 9100] ["third" 9000]]]
        (core/record! (core/acting-as ledger who) (date "2026-10-02") [{:fact :price :plan :team :yen yen :from (date "2026-01-01") :tax-treatment :exclusive}])
        (is (contains? (:prices (by-of ledger "2026-10-02")) [:team who]) who))
      (let [[issued] (:issued (port/knowledge ledger "c1" (date "2026-10-01") (date "2026-10-02")))]
        (is (= "billing" (:recorded-by issued)))
        (is (= "rules-desk" (get-in issued [:lines 0 :because :price :recorded-by])) "the price as it stood when issued")))
    (testing "an adjustment issued later by another caller: each issue keeps its issuer"
      (core/issue! (core/acting-as ledger "billing-2") (date "2026-10-03") "c1" october)
      (is (= ["billing" "billing-2"] (:issued (by-of ledger "2026-10-03"))))
      (is (= ["billing-2"] (:credits (by-of ledger "2026-10-03"))) "the credit it made, by its issuer"))
    (testing "as known before a write, it is not there, and neither is its caller"
      (is (= #{[:basic "rules-desk"] [:pro nil]} (:prices (by-of ledger "2026-10-01")))))))

(deftest writes-by-anyone-and-no-one-share-one-lock
  ;; the write lock is keyed by the connection: acting as someone must not open a second lock
  (let [tenants (doto (system/tenants) (core/create-tenant! "ab"))
        opened #(core/ledger-of tenants "ab")]
    (doseq [[label a b] [["unsigned, then signed" (opened) (core/acting-as (opened) "x")]
                         ["two callers" (core/acting-as (opened) "x") (core/acting-as (opened) "y")]]]
      (let [inside (promise) release (promise) order (atom [])
            first-writer (future (port/alone a (fn [] (deliver inside true) @release (swap! order conj :first))))]
        @inside
        (let [second-writer (future (port/alone b #(swap! order conj :second)))]
          (Thread/sleep 200)
          (swap! order conj :released)
          (deliver release true)
          @first-writer @second-writer
          (is (= [:released :first :second] @order) label))))))

(defn- told
  "The customer's history, dates as ISO strings."
  [ledger customer]
  (walk/postwalk #(if (instance? LocalDate %) (str %) %) (port/history ledger customer)))

(def ^:private schema-without-tx-by (vec (remove #(= :tx/by (:db/ident %)) datomic/schema)))

(deftest a-tenant-made-before-callers-takes-them-once-a-store-starts
  (let [store (system/tenants)
        before (doto (with-redefs [datomic/schema schema-without-tx-by] (core/create-tenant! store "old"))
                 (core/record! (date "2026-09-01") [{:fact :price :plan :basic :yen 3100 :from (date "2026-01-01") :tax-treatment :exclusive}
                                                    {:fact :tax-rate :percent 10 :from (date "2026-01-01")}])
                 (core/record! (date "2026-10-01") [{:fact :sign-up :customer "c1" :plan :basic :from (date "2026-10-01")}]))
        today (java.time.LocalDate/now java.time.ZoneOffset/UTC)]
    (is (empty? (ident-ids (:conn before) #{:tx/by})) "made without the attribute")
    (is (= [{:fact :sign-up :plan :basic :from "2026-10-01" :recorded "2026-10-01"}] (told before "c1"))
        "its history tells its writes as made by no one")
    (let [started (system/tenants {:prefix (:prefix store)})
          ledger (core/ledger-of started "old")]
      (is (= 1 (count (ident-ids (:conn ledger) #{:tx/by}))) "the start gave it the attribute")
      (testing "its earlier writes show as made by no one, as known now and as known before the start"
        (doseq [known-on ["2026-10-01" (str today)]]
          (is (= {:changes #{[(date "2026-10-01") nil]} :prices #{[:basic nil]} :tax-rates #{nil} :issued [] :credits []}
                 (by-of ledger known-on))
              known-on)))
      (is (= [{:fact :sign-up :plan :basic :from "2026-10-01" :recorded "2026-10-01"}] (told ledger "c1"))
          "and so does it after the start")
      (testing "and a write after it is signed"
        (core/record! (core/acting-as ledger "after") today [{:fact :plan-change :customer "c1" :plan :basic :from today}])
        (is (= #{[(date "2026-10-01") nil] [today "after"]} (:changes (by-of ledger (str today)))))
        (is (= "after" (:recorded-by (last (told ledger "c1")))))))))

(def ^:private schema-without-anchor-day (vec (remove #(= :customer/anchor-day (:db/ident %)) datomic/schema)))

(deftest a-store-made-before-anchor-days-reads-and-records-them
  (let [store (system/tenants)
        today (LocalDate/now java.time.ZoneOffset/UTC)
        old (doto (with-redefs [datomic/schema schema-without-anchor-day] (core/create-tenant! store "old"))
              (core/record! (date "2026-09-01") [{:fact :price :plan :basic :yen 3100 :from (date "2026-01-01") :tax-treatment :exclusive}
                                                 {:fact :tax-rate :percent 10 :from (date "2026-01-01")}
                                                 {:fact :sign-up :customer "m" :plan :basic :from (date "2026-01-31")}]))]
    (is (empty? (ident-ids (:conn old) #{:customer/anchor-day})) "made without the attribute")
    (let [ledger (core/ledger-of (system/tenants {:prefix (:prefix store)}) "old")]
      (is (= 1 (count (ident-ids (:conn ledger) #{:customer/anchor-day}))) "the start gave it the attribute")
      (testing "as known before the start, no anchor is recorded and the sign-up's day stands for it"
        (is (nil? (:anchor-day (port/knowledge ledger "m" (date "2026-02-28") (date "2026-09-01")))))
        (is (= 3410 (:total (core/owed-for-month ledger "m" {:start (date "2026-02-28") :end (date "2026-03-31")} (date "2026-09-01"))))))
      (testing "an issue without a recorded anchor, as before this change: the next issue records it"
        (core/issue! ledger today "m" {:start (date "2026-01-31") :end (date "2026-02-28")})
        (datomic/transact! (:conn ledger) today [[:db/retract [:customer/id "m"] :customer/anchor-day 31]])
        (is (nil? (:anchor-day (port/knowledge ledger "m" (date "2026-02-28") today))))
        (core/issue! ledger today "m" {:start (date "2026-02-28") :end (date "2026-03-31")})
        (is (= 31 (:anchor-day (port/knowledge ledger "m" (date "2026-03-31") today))))))))

(def ^:private schema-without-renewal (vec (remove #(#{"renewal" "retries"} (namespace (:db/ident %))) datomic/schema)))

(deftest a-store-made-before-renewal-rules-reads-and-records-them
  (let [store (system/tenants)
        today (LocalDate/now java.time.ZoneOffset/UTC)
        old (doto (with-redefs [datomic/schema schema-without-renewal] (core/create-tenant! store "old"))
              (core/record! (date "2026-09-01") [{:fact :tax-rate :percent 10 :from (date "2026-01-01")}]))]
    (is (empty? (ident-ids (:conn old) #{:renewal/on :renewal/effective-from})) "made without the attributes")
    (let [ledger (core/ledger-of (system/tenants {:prefix (:prefix store)}) "old")]
      (is (= 2 (count (ident-ids (:conn ledger) #{:renewal/on :renewal/effective-from}))) "the start gave them")
      (is (= [] (:renewals (port/knowledge ledger "m" (date "2026-01-01") (date "2026-09-01")))) "as known before the start")
      (is (= [] (:retries (port/knowledge ledger "m" (date "2026-01-01") (date "2026-09-01")))) "and no retry rule")
      (core/record! ledger today [{:fact :renewal :on true :from (date "2026-10-01")}])
      (is (= [{:on true :from (date "2026-10-01") :recorded today}]
             (map #(dissoc % :id) (:renewals (port/knowledge ledger "m" (date "2026-01-01") today)))))
      (is (= #{} (port/customers ledger today))))))

(deftest a-withdrawal-retracts-its-own-cancellation-and-nothing-else
  (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic) (sign-up! "c2" :basic))
        cancel (fn [customer from reason] {:fact :cancellation :customer customer :from (date from) :reason reason})
        cancellations (fn [customer on] (map #(dissoc % :id) (:cancellations (port/knowledge ledger customer (date "2026-10-01") (date on)))))]
    (core/record! ledger (date "2026-10-02") [(cancel "c1" "2026-10-20" :customer-request)])
    (core/record! ledger (date "2026-10-03") [(cancel "c1" "2026-10-20" :policy-violation) ; its reason corrected
                                              (cancel "c1" "2026-11-15" :customer-request)
                                              (cancel "c2" "2026-10-20" :customer-request)])
    (core/record! ledger (date "2026-10-04") [{:fact :cancellation-withdrawn :customer "c1" :from (date "2026-10-20")}])
    (is (= [{:from (date "2026-11-15") :reason :customer-request :recorded (date "2026-10-03")}] (cancellations "c1" "2026-10-04"))
        "c1's other cancellation stays")
    (is (= [{:from (date "2026-10-20") :reason :customer-request :recorded (date "2026-10-03")}] (cancellations "c2" "2026-10-04"))
        "so does another customer's on the same day")
    (is (= #{(date "2026-10-20") (date "2026-11-15")} (set (map :from (cancellations "c1" "2026-10-03")))))
    (is (= :policy-violation (:reason (first (filter #(= (date "2026-10-20") (:from %)) (cancellations "c1" "2026-10-03")))))
        "as known before, the withdrawn one with its corrected reason")
    (testing "no entity keeps part of a cancellation: each attribute is held by the two that stay"
      (let [holding #(set (map first (datomic/q* (datomic/db-of (:conn ledger)) '[:find ?e :in $ ?a :where [?e ?a]] [%])))
            held (map holding [:cancellation/customer :cancellation/effective-from :cancellation/reason])]
        (is (apply = held))
        (is (= 2 (count (first held))))))))

;; a customer's history

(deftest a-customers-history-tells-each-write-in-the-words-of-the-writes
  (let [ledger (ledger-with-rules)
        [a b] (map #(core/acting-as ledger %) ["desk-a" "desk-b"])
        discount (fn [percent until] {:fact :discount :customer "c1" :percent percent :from (date "2026-10-01") :until (date until)})]
    (sign-up! a "c1" :basic)
    (change-plan! b "2026-10-01" "c1" :pro "2026-10-01")
    (core/record! a (date "2026-10-02") [(discount 10 "2026-11-01")])
    (core/record! b (date "2026-10-03") [(discount 5 "2026-12-01")])
    (change-plan! a "2026-10-04" "c1" :basic "2026-10-15")
    (core/record! b (date "2026-10-05") [{:fact :plan-change-moved :customer "c1" :from (date "2026-10-15") :to (date "2026-10-18")}])
    (is (= [{:fact :sign-up :plan :basic :from "2026-10-01" :recorded "2026-10-01" :recorded-by "desk-a"}
            {:fact :plan-change :plan :pro :from "2026-10-01" :before {:plan :basic :from "2026-10-01"}
             :recorded "2026-10-01" :recorded-by "desk-b"}
            {:fact :discount :percent 10 :from "2026-10-01" :until "2026-11-01" :recorded "2026-10-02" :recorded-by "desk-a"}
            {:fact :discount :percent 5 :from "2026-10-01" :until "2026-12-01"
             :before {:percent 10 :from "2026-10-01" :until "2026-11-01"} :recorded "2026-10-03" :recorded-by "desk-b"}
            {:fact :plan-change :plan :basic :from "2026-10-15" :recorded "2026-10-04" :recorded-by "desk-a"}
            {:fact :plan-change-moved :from "2026-10-15" :to "2026-10-18" :before {:plan :basic :from "2026-10-15"}
             :recorded "2026-10-05" :recorded-by "desk-b"}]
           (told ledger "c1")))
    (testing "a correction that changes nothing adds no entry"
      (core/record! b (date "2026-10-06") [(discount 5 "2026-12-01")])
      (is (= 6 (count (told ledger "c1")))))))

(deftest a-withdrawal-is-signed-by-its-maker-in-the-customers-history
  (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic))
        [a b] (map #(core/acting-as ledger %) ["desk-a" "desk-b"])
        cancel (fn [reason] [{:fact :cancellation :customer "c1" :from (date "2026-10-20") :reason reason}])
        withdraw [{:fact :cancellation-withdrawn :customer "c1" :from (date "2026-10-20")}]]
    (core/record! a (date "2026-10-02") (cancel :customer-request))
    (core/record! b (date "2026-10-03") withdraw)
    (testing "recorded again and withdrawn again on the day of the withdrawal: in recording order"
      (core/record! a (date "2026-10-03") (cancel :policy-violation))
      (core/record! b (date "2026-10-03") withdraw))
    (is (= [{:fact :sign-up :plan :basic :from "2026-10-01" :recorded "2026-10-01"}
            {:fact :cancellation :from "2026-10-20" :reason :customer-request :recorded "2026-10-02" :recorded-by "desk-a"}
            {:fact :cancellation-withdrawn :from "2026-10-20" :before {:from "2026-10-20" :reason :customer-request}
             :recorded "2026-10-03" :recorded-by "desk-b"}
            {:fact :cancellation :from "2026-10-20" :reason :policy-violation :recorded "2026-10-03" :recorded-by "desk-a"}
            {:fact :cancellation-withdrawn :from "2026-10-20" :before {:from "2026-10-20" :reason :policy-violation}
             :recorded "2026-10-03" :recorded-by "desk-b"}]
           (told ledger "c1")))))

(deftest each-issue-of-a-period-is-an-entry-of-what-it-settled
  (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic))
        billing (core/acting-as ledger "billing")]
    (issue! billing "2026-10-02" "c1")
    (change-plan! ledger "2026-10-03" "c1" :pro "2026-10-15")
    (issue! billing "2026-10-04" "c1")
    (is (= [{:fact :issued :start "2026-10-01" :subtotal 3100 :tax 310 :total 3410 :settled-as :charge :credit-applied 0
             :recorded "2026-10-02" :recorded-by "billing"}
            ;; the adjustment: what was owed then, less what was issued before
            {:fact :issued :start "2026-10-01" :subtotal 1700 :tax 170 :total 1870 :settled-as :charge :credit-applied 0
             :recorded "2026-10-04" :recorded-by "billing"}]
           (filter #(= :issued (:fact %)) (told ledger "c1"))))))

(deftest a-list-is-told-by-kind-then-day-and-each-customer-sees-only-its-own
  (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic) (sign-up! "c2" :basic))
        discount (fn [customer percent from until] {:fact :discount :customer customer :percent percent :from (date from) :until (date until)})]
    (core/record! ledger (date "2026-10-02") [(discount "c1" 10 "2026-11-01" "2026-12-01")])
    (core/record! ledger (date "2026-10-03")
                  [(discount "c1" 20 "2026-11-01" "2026-12-01")
                   {:fact :price :plan :pro :yen 6000 :from (date "2026-01-01") :tax-treatment :exclusive}
                   (discount "c2" 50 "2026-10-01" "2026-11-01")
                   {:fact :cancellation :customer "c1" :from (date "2027-01-01") :reason :customer-request}
                   {:fact :plan-change :customer "c2" :plan :pro :from (date "2026-10-20")}
                   (discount "c1" 5 "2026-10-15" "2026-11-01")])
    (is (= [{:fact :sign-up :plan :basic :from "2026-10-01" :recorded "2026-10-01"}
            {:fact :discount :percent 10 :from "2026-11-01" :until "2026-12-01" :recorded "2026-10-02"}
            {:fact :cancellation :from "2027-01-01" :reason :customer-request :recorded "2026-10-03"}
            {:fact :discount :percent 5 :from "2026-10-15" :until "2026-11-01" :recorded "2026-10-03"}
            {:fact :discount :percent 20 :from "2026-11-01" :until "2026-12-01"
             :before {:percent 10 :from "2026-11-01" :until "2026-12-01"} :recorded "2026-10-03"}]
           (told ledger "c1")))
    (is (= [{:fact :sign-up :plan :basic :from "2026-10-01" :recorded "2026-10-01"}
            {:fact :plan-change :plan :pro :from "2026-10-20" :recorded "2026-10-03"}
            {:fact :discount :percent 50 :from "2026-10-01" :until "2026-11-01" :recorded "2026-10-03"}]
           (told ledger "c2"))
        "nor a rule")
    (is (empty? (told ledger "c3")) "a customer never on record")))

(deftest a-plan-change-corrected-and-moved-in-one-write-is-two-entries
  (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic) (change-plan! "2026-10-02" "c1" :pro "2026-10-15"))]
    (testing "a list of both would give the plan change two days in one write: refused, to be sent as separate writes"
      (is (thrown? Exception (core/record! ledger (date "2026-10-03")
                                           [{:fact :plan-change :customer "c1" :plan :basic :from (date "2026-10-15")}
                                            {:fact :plan-change-moved :customer "c1" :from (date "2026-10-15") :to (date "2026-10-18")}])))
      (is (= 2 (count (told ledger "c1")))))
    (testing "written by hand in one transaction: the move, then the correction"
      (let [conn (:conn ledger)
            e (ffirst (datomic/q* (datomic/db-of conn) '[:find ?e :in $ ?from :where [?e :plan-change/effective-from ?from]]
                                  [(inst "2026-10-15")]))]
        (datomic/transact! conn (date "2026-10-03") [[:db/add e :plan-change/plan :basic]
                                                     [:db/add e :plan-change/effective-from (inst "2026-10-18")]])
        (is (= [{:fact :plan-change-moved :from "2026-10-15" :to "2026-10-18" :before {:plan :pro :from "2026-10-15"} :recorded "2026-10-03"}
                {:fact :plan-change :plan :basic :from "2026-10-18" :before {:plan :pro :from "2026-10-15"} :recorded "2026-10-03"}]
               (drop 2 (told ledger "c1"))))))))

;; the rules' history

(defn- told-rules [ledger] (walk/postwalk #(if (instance? LocalDate %) (str %) %) (port/rule-history ledger)))

(deftest the-rules-history-tells-each-write-of-a-rule-and-no-customers-fact
  (let [ledger (system/ledger)
        [a b] (map #(core/acting-as ledger %) ["desk-a" "desk-b"])
        price (fn [plan yen] {:fact :price :plan plan :yen yen :from (date "2026-01-01") :tax-treatment :exclusive})]
    (is (= [] (told-rules ledger)) "none on a ledger with no rule")
    (testing "a list comes by kind, then day, then plan"
      (core/record! a (date "2026-09-01")
                    [{:fact :rounding :mode :half-up :tax-level :per-invoice :from (date "2026-01-01")}
                     {:fact :policy :plan :basic :on-overpayment :carry-credit :from (date "2026-01-01")}
                     (price :pro 6000) (price :basic 3100)
                     {:fact :tax-rate :percent 10 :from (date "2026-01-01")}]))
    (core/record! b (date "2026-09-02") [(price :pro 6200)])
    (core/record! ledger (date "2026-09-03") [{:fact :tax-rate :percent 8 :from (date "2026-01-01")}])
    (core/record! a (date "2026-10-01") [{:fact :sign-up :customer "c1" :plan :basic :from (date "2026-10-01")}])
    (testing "a correction that changes nothing adds no entry"
      (core/record! b (date "2026-10-02") [(price :pro 6200)]))
    (is (= [{:fact :price :plan :basic :yen 3100 :tax-treatment :exclusive :from "2026-01-01" :recorded "2026-09-01" :recorded-by "desk-a"}
            {:fact :price :plan :pro :yen 6000 :tax-treatment :exclusive :from "2026-01-01" :recorded "2026-09-01" :recorded-by "desk-a"}
            {:fact :tax-rate :percent 10 :from "2026-01-01" :recorded "2026-09-01" :recorded-by "desk-a"}
            {:fact :policy :plan :basic :on-overpayment :carry-credit :from "2026-01-01" :recorded "2026-09-01" :recorded-by "desk-a"}
            {:fact :rounding :mode :half-up :tax-level :per-invoice :from "2026-01-01" :recorded "2026-09-01" :recorded-by "desk-a"}
            {:fact :price :plan :pro :yen 6200 :tax-treatment :exclusive :from "2026-01-01"
             :before {:plan :pro :yen 6000 :tax-treatment :exclusive :from "2026-01-01"} :recorded "2026-09-02" :recorded-by "desk-b"}
            {:fact :tax-rate :percent 8 :from "2026-01-01" :before {:percent 10 :from "2026-01-01"} :recorded "2026-09-03"}]
           (told-rules ledger)))
    (is (= [:sign-up] (map :fact (told ledger "c1"))) "and a customer's history still holds no rule")))
