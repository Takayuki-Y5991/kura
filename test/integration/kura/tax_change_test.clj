(ns kura.tax-change-test
  "S4: the tax rate in force on a period's first day applies to the whole period; a rate that
  takes effect mid-period applies from the next period. The period is not split."
  (:require [clojure.test :refer [deftest is testing]]
            [kura.adapter.datomic :as datomic]
            [kura.core :as core]
            [kura.slice-test :refer [date]]))

(def october {:start (date "2026-10-01") :end (date "2026-11-01")})
(def november {:start (date "2026-11-01") :end (date "2026-12-01")})

(defn- owed [ledger known-on period] (core/owed-as-known ledger "c1" period (date known-on)))

(defn- figures
  "The invoice behind an adjustment, reasons removed."
  [adj]
  (-> (get-in adj [:because :invoice])
      (dissoc :because)
      (update :lines (partial mapv #(dissoc % :because)))))

(defn- rate [adj] (dissoc (get-in adj [:because :invoice :because :tax-rate]) :id))

(defn- ledger-at-8-percent []
  (doto (datomic/fresh-ledger)
    (core/record! (date "2026-09-01")
                  [{:fact :price :plan :basic :yen 3001 :from (date "2026-01-01") :tax-treatment :exclusive}
                   {:fact :price :plan :pro :yen 6005 :from (date "2026-01-01") :tax-treatment :exclusive}
                   {:fact :tax-rate :percent 8 :from (date "2026-01-01")}])
    (core/record! (date "2026-10-01")
                  [{:fact :sign-up :customer "c1" :plan :basic :from (date "2026-10-01")}])))

(deftest a-mid-period-rate-applies-from-the-next-period
  (let [ledger (ledger-at-8-percent)
        eight {:percent 8 :from (date "2026-01-01") :recorded (date "2026-09-01")}
        ten {:percent 10 :from (date "2026-10-16") :recorded (date "2026-10-10")}
        october-basic {:lines [{:plan :basic :days 31 :amount 3001}] :subtotal 3001 :tax 240 :total 3241}
        october-split {:lines [{:plan :basic :days 10 :amount 968} {:plan :pro :days 21 :amount 4068}]
                       :subtotal 5036 :tax 402 :total 5438}]

    (testing "issued on 1 October: Basic 3001, tax 3001 x 8% = 240.08 -> 240, total 3241"
      (let [adj (core/issue! ledger (date "2026-10-01") "c1" october)]
        (is (= october-basic (figures adj)))
        (is (= {:total 3241 :action :charge} (select-keys adj [:total :action])))))

    (core/record! ledger (date "2026-10-10") [{:fact :tax-rate :percent 10 :from (date "2026-10-16")}])

    (testing "goal 1: 10% from 16 October leaves October at 8% (10% would give tax 300, total 3301)
              and nothing to settle"
      (let [adj (owed ledger "2026-10-10" october)]
        (is (= october-basic (figures adj)))
        (is (= :none (:action adj)))
        (is (= eight (rate adj)))))

    (testing "goal 3: November as known on 9 October, before the rate was recorded: 3001 x 8% = 240.08 -> 240"
      (let [adj (owed ledger "2026-10-09" november)]
        (is (= {:lines [{:plan :basic :days 30 :amount 3001}] :subtotal 3001 :tax 240 :total 3241} (figures adj)))
        (is (= eight (rate adj)))))
    (testing "goal 1 and 3: as known on 10 October, November is taxed in full at 10%: 3001 x 10% = 300.1 -> 300"
      (let [adj (owed ledger "2026-10-10" november)]
        (is (= {:lines [{:plan :basic :days 30 :amount 3001}] :subtotal 3001 :tax 300 :total 3301} (figures adj)))
        (is (= ten (rate adj)))))

    (core/record! ledger (date "2026-10-20") [{:fact :plan-change :customer "c1" :plan :pro :from (date "2026-10-11")}])

    (testing "goal 2: Pro from 11 October, recorded and issued on 20 October, after 10% took effect.
              Basic 3001 x 10/31 = 968.06 -> 968, Pro 6005 x 21/31 = 4067.90 -> 4068; at 8%, per line,
              tax 77.44 -> 77 and 325.44 -> 325 = 402 (at 10% it would be 97 + 407 = 504).
              Adjustment 5036 - 3001 = 2035, 402 - 240 = 162, 5438 - 3241 = 2197"
      (let [adj (core/issue! ledger (date "2026-10-20") "c1" october)]
        (is (= october-split (figures adj)))
        (is (= {:subtotal 2035 :tax 162 :total 2197 :action :charge :due 2197}
               (select-keys adj [:subtotal :tax :total :action :due])))
        (is (= eight (rate adj)))))

    (testing "goal 2: everything issued for October sums to its invoice:
              3001 + 2035 = 5036, 240 + 162 = 402, 3241 + 2197 = 5438"
      (let [adj (owed ledger "2026-10-20" october)
            issued (get-in adj [:because :issued])]
        (is (= 2 (count issued)))
        (is (= (select-keys october-split [:subtotal :tax :total])
               (into {} (for [k [:subtotal :tax :total]] [k (reduce + (map k issued))]))))
        (is (= :none (:action adj)))
        (testing "goal 4: and each issued fact names the 8% rate it was taxed at"
          (is (= [eight eight] (map #(dissoc (get-in % [:because :tax-rate]) :id) issued))))))

    (testing "goal 4: November names 10%, effective 16 October, recorded 10 October;
              Pro 6005 x 10% = 600.5 -> 601"
      (let [adj (owed ledger "2026-10-20" november)]
        (is (= {:lines [{:plan :pro :days 30 :amount 6005}] :subtotal 6005 :tax 601 :total 6606} (figures adj)))
        (is (= ten (rate adj)))))))

(deftest a-rate-effective-on-the-first-day-applies-to-that-period
  (let [ledger (ledger-at-8-percent)]
    (core/record! ledger (date "2026-10-05") [{:fact :tax-rate :percent 10 :from (date "2026-11-01")}])
    (testing "10% from 1 November: November is 3001 x 10% = 300.1 -> 300"
      (let [adj (owed ledger "2026-10-05" november)]
        (is (= {:lines [{:plan :basic :days 30 :amount 3001}] :subtotal 3001 :tax 300 :total 3301} (figures adj)))
        (is (= {:percent 10 :from (date "2026-11-01") :recorded (date "2026-10-05")} (rate adj)))))
    (testing "and October, which ends the day before, stays at 3001 x 8% = 240.08 -> 240"
      (let [adj (owed ledger "2026-10-05" october)]
        (is (= {:lines [{:plan :basic :days 31 :amount 3001}] :subtotal 3001 :tax 240 :total 3241} (figures adj)))
        (is (= {:percent 8 :from (date "2026-01-01") :recorded (date "2026-09-01")} (rate adj)))))))
