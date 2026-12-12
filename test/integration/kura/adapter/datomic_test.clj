(ns kura.adapter.datomic-test
  "Shapes written before an attribute existed still read back: written here by hand, through
  the connection, because the port only takes today's shapes. A tenant created by several callers
  at once gets the schema once, and is never listed before it. The Pro password is never printed."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [integrant.core :as ig]
            [kura.adapter.datomic :as datomic]
            [kura.core :as core]
            [kura.port :as port]
            [kura.issued-test :refer [adjustment change-plan! figures issue! issued ledger-with-rules october
                                      sign-up!]]
            [kura.slice-test :refer [date]]
            [kura.system :as system])
  (:import (clojure.lang ExceptionInfo)
           (java.util.concurrent CyclicBarrier TimeUnit)))

;; the tests that need Datomic Pro's rename, or its password, check more when it is the storage
(def ^:private pro? (= "pro" (System/getProperty "kura.config")))

(defn- inst [s] (datomic/->inst (date s)))

(deftest an-issued-fact-from-before-still-reads-back
  (let [ledger (ledger-with-rules)]
    (sign-up! ledger "c3" :basic)
    ;; the shape before issue 8, written by hand on purpose: amounts only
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
    ;; the shape before issue 6, written by hand on purpose: no tax treatment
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
  ;; the dev password of config/pro.edn; under Local there is none, so these hold trivially
  (let [password "kura-dev"
        tenants (system/tenants)]
    (testing "printing the tenants"
      (doseq [s [(pr-str tenants) (str tenants) (with-out-str (print-method tenants *out*)) (with-out-str (print tenants))]]
        (is (not (str/includes? s password)) s)))
    (testing "the password from the environment: the variable's value, or a plain error"
      (let [from-env (get @#'system/readers 'kura/secret-from-env)]
        (is (= (System/getenv "PATH") (String. ^chars (from-env "PATH"))))
        (is (thrown-with-msg? ExceptionInfo #"^The environment variable KURA_NO_SUCH_VARIABLE is not set"
                              (from-env "KURA_NO_SUCH_VARIABLE")))))
    (testing "a failed start, whose error holds the started tenants and their options"
      (let [config (assoc (system/config) ::fails {:tenants (ig/ref :kura/tenants)})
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
          (is (str/includes? (ex-message e) "not a name?password=<hidden>") "the rest of the message is kept"))))))
