(ns kura.slice-test
  "One customer's story, told as dated recordings, and the invoices it implies."
  (:require [clojure.test :refer [deftest is testing]]
            [kura.adapter.datomic :as datomic]
            [kura.core :as core])
  (:import (java.time LocalDate)))

(defn date [s] (LocalDate/parse s))

(defn- explained
  "Customer c1's invoice for [start end), as known on the given date, with its reasons.
  Facts and rules come from the same database value; nothing here mentions recorded time."
  [ledger known-on start end]
  (get-in (core/owed-as-known ledger "c1" {:start (date start) :end (date end)} (date known-on))
          [:because :invoice]))

(defn- invoice
  "The same invoice with the reasons removed, for comparing amounts."
  [ledger known-on start end]
  (-> (explained ledger known-on start end)
      (dissoc :because)
      (update :lines (partial mapv #(dissoc % :because)))))

(defn- october [ledger known-on] (invoice ledger known-on "2026-10-01" "2026-11-01"))

(def issued-31-oct
  {:lines [{:plan :basic :days 31 :amount 3100}] :subtotal 3100 :tax 310 :total 3410})

(def issued-10-nov
  {:lines [{:plan :basic :days 14 :amount 1400} {:plan :pro :days 17 :amount 3400}]
   :subtotal 4800 :tax 480 :total 5280})

(deftest one-customer-story
  (let [ledger (datomic/fresh-ledger)
        jan (date "2026-01-01")]
    (core/record! ledger (date "2026-09-01")
                  [{:fact :price :plan :basic :yen 3100 :from jan :tax-treatment :exclusive}
                   {:fact :price :plan :pro :yen 6200 :from jan :tax-treatment :exclusive}
                   {:fact :tax-rate :percent 10 :from jan}])
    (core/record! ledger (date "2026-10-01")
                  [{:fact :sign-up :customer "c1" :plan :basic :from (date "2026-10-01")}])

    (testing "S1: as known on 31 October, a full month of Basic"
      (is (= issued-31-oct (october ledger "2026-10-31"))))

    (core/record! ledger (date "2026-11-10")
                  [{:fact :plan-change :customer "c1" :plan :pro :from (date "2026-10-15")}])

    (testing "S1: a plan change backdated to 15 October splits the month"
      (is (= issued-10-nov (october ledger "2026-11-10"))))

    (core/record! ledger (date "2026-11-15")
                  [{:fact :price :plan :pro :yen 5890 :from jan :tax-treatment :exclusive}
                   {:fact :price :plan :pro :yen 6510 :from (date "2026-12-01") :tax-treatment :exclusive}])

    (testing "rule data changed, no code changed: the Pro price was mis-entered"
      (is (= {:lines [{:plan :basic :days 14 :amount 1400} {:plan :pro :days 17 :amount 3230}]
              :subtotal 4630 :tax 463 :total 5093}
             (october ledger "2026-11-15"))))

    (core/record! ledger (date "2026-11-20")
                  [{:fact :plan-change-moved :customer "c1" :from (date "2026-10-15") :to (date "2026-10-20")}])

    (testing "S2: the correction was itself wrong; Pro really began on 20 October"
      (is (= {:lines [{:plan :basic :days 19 :amount 1900} {:plan :pro :days 12 :amount 2280}]
              :subtotal 4180 :tax 418 :total 4598}
             (october ledger "2026-11-20"))))

    (testing "S7: earlier invoices reproduce exactly, after facts and rules have both changed"
      (is (= issued-31-oct (october ledger "2026-10-31")))
      (is (= issued-10-nov (october ledger "2026-11-10"))))

    (testing "S3: a price effective 1 December leaves November alone and applies in December"
      (is (= {:lines [{:plan :pro :days 30 :amount 5890}] :subtotal 5890 :tax 589 :total 6479}
             (invoice ledger "2026-11-20" "2026-11-01" "2026-12-01")))
      (is (= {:lines [{:plan :pro :days 31 :amount 6510}] :subtotal 6510 :tax 651 :total 7161}
             (invoice ledger "2026-11-20" "2026-12-01" "2027-01-01"))))

    (testing "trace: each figure names the fact and rule behind it, and when each was recorded"
      (let [inv (explained ledger "2026-11-20" "2026-10-01" "2026-11-01")
            why (fn [m] (update-vals m #(dissoc % :id)))]
        (is (= {:plan-change {:plan :pro :from (date "2026-10-20") :recorded (date "2026-11-20")}
                :price {:plan :pro :yen 5890 :tax-treatment :exclusive :from (date "2026-01-01")
                        :recorded (date "2026-11-15")}}
               (why (:because (second (:lines inv))))))
        (is (= {:plan-change {:plan :basic :from (date "2026-10-01") :recorded (date "2026-10-01")}
                :price {:plan :basic :yen 3100 :tax-treatment :exclusive :from (date "2026-01-01")
                        :recorded (date "2026-09-01")}}
               (why (:because (first (:lines inv))))))
        (is (= {:tax-rate {:percent 10 :from (date "2026-01-01") :recorded (date "2026-09-01")}
                :rounding {:mode :half-up :tax-level :per-line :default true}}
               (why (:because inv))))))))
