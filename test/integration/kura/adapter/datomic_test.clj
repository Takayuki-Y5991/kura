(ns kura.adapter.datomic-test
  "Shapes written before an attribute existed still read back: written here by hand, through
  the connection, because the port only takes today's shapes. A tenant created by several callers
  at once gets the schema once."
  (:require [clojure.test :refer [deftest is testing]]
            [kura.adapter.datomic :as datomic]
            [kura.core :as core]
            [kura.port :as port]
            [kura.issued-test :refer [adjustment change-plan! figures issue! issued ledger-with-rules october
                                      sign-up!]]
            [kura.slice-test :refer [date]]
            [kura.system :as system])
  (:import (clojure.lang ExceptionInfo)))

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
