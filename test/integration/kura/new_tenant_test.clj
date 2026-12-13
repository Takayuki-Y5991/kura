(ns kura.new-tenant-test
  "The operator's command (issue 25), through the function behind its -main: created, already
  there, a refused name, a store that does not last, a store lost after start, and a running
  service that answers for a tenant the command created."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [kura.adapter.http :as http]
            [kura.core :as core]
            [kura.new-tenant :as new-tenant]
            [kura.port :as port]
            [kura.system :as system])
  (:import (java.time Clock LocalDate)))

(def ^:private pro? (str/starts-with? (str (System/getProperty "kura.config")) "pro"))
(defn- date [s] (LocalDate/parse s))

(defn- kept
  "A second store on the first one's prefix, as the command in another process starts it: on Pro a
  fixed prefix, which the adapter marks as kept; on Local, in memory, marked by hand. Its databases
  share the prefix of the first store, so the first one's halt deletes them on Pro."
  [store]
  (assoc (system/tenants {:prefix (:prefix store)}) :kura/kept true))

(deftest a-new-tenant-is-created-and-said-so
  (let [store (system/tenants)]
    (is (= [0 "Created tenant acme"] (new-tenant/create (kept store) "acme")))
    (is (= #{"acme"} (port/tenant-names store)))))

(deftest a-tenant-that-exists-is-left-as-it-is
  (let [store (system/tenants)
        ledger (doto (core/create-tenant! store "acme")
                 (core/record! (date "2026-09-01") [{:fact :price :plan :basic :yen 3100 :from (date "2026-01-01")
                                                     :tax-treatment :exclusive}]))
        known #(port/knowledge ledger "c1" (date "2026-10-01") (date "2026-12-13"))
        before (known)]
    (is (= [0 "Tenant acme already exists"] (new-tenant/create (kept store) "acme")))
    (is (= before (known)) "its rules as they were")
    (is (= ledger (core/ledger-of store "acme")) "the same ledger")))

(deftest a-name-that-breaks-the-rule-is-refused-and-nothing-is-created
  (let [store (system/tenants)]
    (doseq [bad ["Acme" "a" "acme-" nil]]
      (let [[code line] (new-tenant/create (kept store) bad)]
        (is (= 1 code))
        (is (str/starts-with? line (str "Refused tenant " (pr-str bad) ": a tenant's name should be")) line)))
    (is (empty? (port/tenant-names store)))))

(deftest a-store-that-does-not-last-is-refused-and-nothing-is-created
  (let [store (system/tenants)
        [code line] (new-tenant/create store "acme")]
    (is (= 1 code))
    (is (str/starts-with? line "Refused: the configured store does not outlast this command") line)
    (is (str/includes? line "-J-Dkura.config=pro-kept") "says how to name one that lasts")
    (is (empty? (port/tenant-names store))))
  (testing "only Pro on a fixed prefix says it is kept: neither :fresh nor the in-memory store"
    (let [store (system/tenants)]
      (is (not (:kura/kept store)))
      (is (= pro? (boolean (:kura/kept (system/tenants {:prefix (:prefix store)}))))))))

(deftest a-store-lost-after-start-is-one-line-and-exit-1
  ;; a store that cannot be reached at start never gets here: kura.system prints its one line and exits 1
  (let [lost (reify
               port/Tenants
               (tenant-names [_] (throw (ex-info "No Datomic transactor at localhost:4334." {})))
               (open [_ _] (throw (ex-info "unreachable" {})))
               (create! [_ _] (throw (ex-info "unreachable" {})))
               ;; a kept store, as (:kura/kept tenants) reads it
               clojure.lang.ILookup
               (valAt [_ k] (= k :kura/kept))
               (valAt [_ k _] (= k :kura/kept)))]
    (is (= [1 "No Datomic transactor at localhost:4334."] (new-tenant/create lost "acme")))))

(deftest a-running-service-answers-for-a-tenant-the-command-created
  ;; two stores on one prefix stand for two processes: the service's and the command's, each with
  ;; its own locks; on Pro both list the transactor's databases. Not two JVMs: the peer is shared
  (let [service (system/tenants)
        handler (http/handler {:tenants service :clock (Clock/systemUTC)
                               :caller-of (constantly {:tenant "dune" :scopes #{} :who "dune-backend"})})
        ask #(:status (handler {:request-method :get :uri "/customers/cus_01JF3Q8Z7M2N4P6R8T0V2W4X6Y/owed"
                                :query-string "start=2026-10-01&end=2026-11-01&known-on=2026-11-10"
                                :headers {"authorization" "Bearer any"}}))]
    (is (= 403 (ask)) "a tenant the service does not have")
    (is (= [0 "Created tenant dune"] (new-tenant/create (kept service) "dune")))
    (is (= 404 (ask)) "the tenant is there, without a restart; its customer is not")))
