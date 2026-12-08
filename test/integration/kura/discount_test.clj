(ns kura.discount-test
  "S8: a percentage off a customer's periods, from a first day until the first day no longer
  covered. It applies to every period whose first day it covers, to the whole period, before
  tax. Periods are counted from the contract date: a sign-up on 15 October bills 15 October to
  15 November, then 15 November to 15 December."
  (:require [clojure.test :refer [deftest is testing]]
            [kura.adapter.datomic :as datomic]
            [kura.core :as core]
            [kura.slice-test :refer [date]])
  (:import (clojure.lang ExceptionInfo)))

(def ^:private jan (date "2026-01-01"))

(defn- period [start] {:start (date start) :end (.plusMonths (date start) 1)})

(defn- owed [ledger customer known-on start] (core/owed-as-known ledger customer (period start) (date known-on)))

(defn- figures
  "The invoice behind an adjustment, reasons removed."
  [adj]
  (-> (get-in adj [:because :invoice])
      (dissoc :because)
      (update :lines (partial mapv #(dissoc % :because)))))

(defn- discount-named [adj] (some-> (get-in adj [:because :invoice :because :discount]) (dissoc :id)))

(defn- ledger-with-rules
  "Basic 3001 and Pro 6005 a month, tax on top; Lite 1999 with tax inside; tax 10%."
  []
  (doto (datomic/fresh-ledger)
    (core/record! (date "2026-05-01")
                  [{:fact :price :plan :basic :yen 3001 :from jan :tax-treatment :exclusive}
                   {:fact :price :plan :pro :yen 6005 :from jan :tax-treatment :exclusive}
                   {:fact :price :plan :lite :yen 1999 :from jan :tax-treatment :inclusive}
                   {:fact :tax-rate :percent 10 :from jan}])))

(defn- sign-up! [ledger customer plan on]
  (core/record! ledger (date on) [{:fact :sign-up :customer customer :plan plan :from (date on)}]))

(defn- discount! [ledger on customer percent from until]
  (core/record! ledger (date on) [{:fact :discount :customer customer :percent percent
                                   :from (date from) :until (date until)}]))

(def ^:private basic-in-full {:lines [{:plan :basic :days 31 :amount 3001}] :subtotal 3001 :tax 300 :total 3301})

(deftest first-month-free
  (let [ledger (ledger-with-rules)
        free {:percent 100 :from (date "2026-10-15") :until (date "2026-11-15") :recorded (date "2026-10-15")}]
    (sign-up! ledger "c1" :basic "2026-10-15")
    (discount! ledger "2026-10-15" "c1" 100 "2026-10-15" "2026-11-15")

    (testing "goal 1: 15 October to 15 November has its line at zero, 3001 x 0% = 0, tax 0, names
              the discount, and nothing is due"
      (let [adj (owed ledger "c1" "2026-10-15" "2026-10-15")]
        (is (= {:lines [{:plan :basic :days 31 :amount 0}] :subtotal 0 :tax 0 :total 0} (figures adj)))
        (is (= free (discount-named adj)))
        (is (= {:total 0 :action :none :due 0} (select-keys adj [:total :action :due])))))

    (testing "goal 1: it is issued as a record of zero, settled as :none"
      (is (= {:subtotal 0 :tax 0 :total 0 :action :none :credit-applied 0 :due 0}
             (select-keys (core/issue! ledger (date "2026-10-15") "c1" (period "2026-10-15"))
                          [:subtotal :tax :total :action :credit-applied :due]))))

    (testing "goal 1 and 6: the record of zero reads back with its line and its discount"
      (let [[fact & more] (get-in (owed ledger "c1" "2026-10-20" "2026-10-15") [:because :issued])]
        (is (nil? more))
        (is (= {:subtotal 0 :tax 0 :total 0 :settled-as :none :credit-applied 0 :recorded (date "2026-10-15")}
               (select-keys fact [:subtotal :tax :total :settled-as :credit-applied :recorded])))
        (is (= [{:plan :basic :days 31 :amount 0}] (mapv #(dissoc % :because) (:lines fact))))
        (is (= free (dissoc (get-in fact [:because :discount]) :id)))))

    (testing "issuing it again is refused, as any other nothing to settle"
      (is (thrown-with-msg? ExceptionInfo #"Nothing to issue: c1's period from 2026-10-15 is settled"
                            (core/issue! ledger (date "2026-10-16") "c1" (period "2026-10-15")))))

    (testing "the record of zero is an issued period: the free month cannot be corrected to 50%"
      (is (thrown-with-msg? ExceptionInfo #"would change the discount of periods from \(2026-10-15\)"
                            (discount! ledger "2026-10-16" "c1" 50 "2026-10-15" "2026-11-15"))))

    (testing "goal 1: 15 November to 15 December (30 days) is charged in full: 3001 + 300.1 -> 300"
      (let [adj (owed ledger "c1" "2026-10-16" "2026-11-15")]
        (is (= (assoc-in basic-in-full [:lines 0 :days] 30) (figures adj)))
        (is (nil? (discount-named adj)))))))

(deftest a-free-month-for-a-customer-already-paying
  (let [ledger (ledger-with-rules)]
    (sign-up! ledger "c2" :basic "2026-08-10")
    (discount! ledger "2026-08-20" "c2" 100 "2026-09-10" "2026-10-10")

    (testing "goal 3: as known on 19 August, before the discount was recorded, 10 September to 10 October
              is charged in full: 3001 + 300 = 3301"
      (let [adj (owed ledger "c2" "2026-08-19" "2026-09-10")]
        (is (= (assoc-in basic-in-full [:lines 0 :days] 30) (figures adj)))
        (is (nil? (discount-named adj)))))

    (testing "goal 1: as known on 20 August, the month before (10 August to 10 September) is in full,
              3001 + 300 = 3301; the free month is 3001 x 0% = 0; the month after (10 October to
              10 November) is in full again"
      (is (= basic-in-full (figures (owed ledger "c2" "2026-08-20" "2026-08-10"))))
      (let [adj (owed ledger "c2" "2026-08-20" "2026-09-10")]
        (is (= {:lines [{:plan :basic :days 30 :amount 0}] :subtotal 0 :tax 0 :total 0} (figures adj)))
        (is (= {:percent 100 :from (date "2026-09-10") :until (date "2026-10-10") :recorded (date "2026-08-20")}
               (discount-named adj))))
      (is (= basic-in-full (figures (owed ledger "c2" "2026-08-20" "2026-10-10")))))))

(deftest twenty-percent-for-three-periods
  (let [ledger (ledger-with-rules)]
    (sign-up! ledger "c3" :basic "2026-06-20")
    (sign-up! ledger "c4" :lite "2026-06-20")
    (discount! ledger "2026-06-20" "c3" 20 "2026-06-20" "2026-09-20")
    (discount! ledger "2026-06-20" "c4" 20 "2026-06-20" "2026-09-20")

    (testing "goal 2, tax on top: 3001 x 80% = 2400.8 -> 2401, rounded once; tax 2401 x 10% = 240.1 -> 240;
              total 2641 in each of the three periods from 20 June, 20 July and 20 August"
      (doseq [[start days] [["2026-06-20" 30] ["2026-07-20" 31] ["2026-08-20" 31]]]
        (let [adj (owed ledger "c3" "2026-06-20" start)]
          (is (= {:lines [{:plan :basic :days days :amount 2401}] :subtotal 2401 :tax 240 :total 2641} (figures adj))
              start)
          (is (= 20 (:percent (discount-named adj))) start))))
    (testing "goal 2, tax inside: 1999 x 80% = 1599.2 -> 1599; tax inside 1599 x 10/110 = 145.36.. -> 145;
              subtotal 1599 - 145 = 1454, total 1599"
      (doseq [start ["2026-06-20" "2026-07-20" "2026-08-20"]]
        (is (= {:subtotal 1454 :tax 145 :total 1599}
               (select-keys (figures (owed ledger "c4" "2026-06-20" start)) [:subtotal :tax :total]))
            start)))
    (testing "goal 2: the fourth period, from 20 September, is back to full: 3001 + 300 = 3301 on top;
              1999 with tax inside 1999 x 10/110 = 181.72.. -> 182, subtotal 1817"
      (is (= {:lines [{:plan :basic :days 30 :amount 3001}] :subtotal 3001 :tax 300 :total 3301}
             (figures (owed ledger "c3" "2026-06-20" "2026-09-20"))))
      (is (= {:lines [{:plan :lite :days 30 :amount 1999}] :subtotal 1817 :tax 182 :total 1999}
             (figures (owed ledger "c4" "2026-06-20" "2026-09-20")))))))

(deftest a-plan-change-inside-a-discounted-period
  (let [ledger (ledger-with-rules)
        start "2026-08-05"
        twenty {:percent 20 :from (date "2026-07-05") :until (date "2026-10-05") :recorded (date "2026-07-05")}]
    (sign-up! ledger "c5" :basic "2026-07-05")
    (discount! ledger "2026-07-05" "c5" 20 "2026-07-05" "2026-10-05")

    (testing "5 August to 5 September issued on 5 August: 3001 x 80% = 2400.8 -> 2401 + 240 = 2641"
      (is (= {:total 2641 :action :charge}
             (select-keys (core/issue! ledger (date start) "c5" (period start)) [:total :action]))))

    (core/record! ledger (date "2026-08-20") [{:fact :plan-change :customer "c5" :plan :pro :from (date "2026-08-20")}])

    (testing "goal 4: Pro from 20 August, on discounted amounts over 31 days: Basic 3001 x 15/31 x 80% =
              1161.67.. -> 1162, Pro 6005 x 16/31 x 80% = 2479.48.. -> 2479 (in full they would be 1452 and
              3099); tax 116.2 -> 116 + 247.9 -> 248 = 364. Adjustment 3641 - 2401 = 1240, 364 - 240 = 124,
              4005 - 2641 = 1364"
      (let [adj (core/issue! ledger (date "2026-08-20") "c5" (period start))]
        (is (= {:lines [{:plan :basic :days 15 :amount 1162} {:plan :pro :days 16 :amount 2479}]
                :subtotal 3641 :tax 364 :total 4005}
               (figures adj)))
        (is (= {:subtotal 1240 :tax 124 :total 1364 :action :charge :due 1364}
               (select-keys adj [:subtotal :tax :total :action :due])))))

    (testing "goal 4: everything issued sums to the invoice: 2401 + 1240 = 3641, 240 + 124 = 364,
              2641 + 1364 = 4005, and nothing is left"
      (let [adj (owed ledger "c5" "2026-08-20" start)
            issued (get-in adj [:because :issued])]
        (is (= {:subtotal 3641 :tax 364 :total 4005}
               (into {} (for [k [:subtotal :tax :total]] [k (reduce + (map k issued))]))))
        (is (= :none (:action adj)))))

    (discount! ledger "2026-08-25" "c5" 20 "2026-07-05" "2026-12-05")

    (testing "goal 6: lengthened afterwards to 5 December, which leaves the issued periods as they were;
              each issued amount still names the discount as it stood when issued"
      (let [adj (owed ledger "c5" "2026-08-25" start)]
        (is (= (assoc twenty :until (date "2026-12-05") :recorded (date "2026-08-25")) (discount-named adj)))
        (is (= [twenty twenty] (map #(dissoc (get-in % [:because :discount]) :id) (get-in adj [:because :issued]))))))))

(deftest two-discounts-cover-a-period
  (let [ledger (ledger-with-rules)]
    (sign-up! ledger "c6" :basic "2026-09-01")
    (discount! ledger "2026-09-01" "c6" 10 "2026-09-01" "2026-12-01")
    (discount! ledger "2026-09-02" "c6" 50 "2026-10-01" "2026-11-01")
    (discount! ledger "2026-09-02" "c6" 100 "2026-11-15" "2026-12-15")
    (testing "from 1 September, only 10%: 3001 x 90% = 2700.9 -> 2701, tax 270.1 -> 270, total 2971"
      (is (= {:subtotal 2701 :tax 270 :total 2971}
             (select-keys (figures (owed ledger "c6" "2026-09-02" "2026-09-01")) [:subtotal :tax :total]))))
    (testing "from 1 October both cover it; the later-started 50% applies, not 40% or 55%:
              3001 x 50% = 1500.5 -> 1501, tax 150.1 -> 150, total 1651"
      (let [adj (owed ledger "c6" "2026-09-02" "2026-10-01")]
        (is (= {:subtotal 1501 :tax 150 :total 1651} (select-keys (figures adj) [:subtotal :tax :total])))
        (is (= 50 (:percent (discount-named adj))))))
    (testing "from 1 November the 50% has ended and the 100% from 15 November starts inside the period,
              so the period is not split: 10% for all of it, total 2971"
      (let [adj (owed ledger "c6" "2026-09-02" "2026-11-01")]
        (is (= {:subtotal 2701 :tax 270 :total 2971} (select-keys (figures adj) [:subtotal :tax :total])))
        (is (= 10 (:percent (discount-named adj))))))))
