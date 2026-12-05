(ns kura.rounding-test
  "Rounding and tax treatment are rules recorded with effective dates, like prices."
  (:require [clojure.test :refer [deftest is testing]]
            [kura.adapter.datomic :as datomic]
            [kura.core :as core]
            [kura.slice-test :refer [date]]))

(defn- explained
  "Customer c1's invoice for [start end) as known on the given date, :id removed from the reasons."
  [ledger known-on start end]
  (let [inv (get-in (core/owed-as-known ledger "c1" {:start (date start) :end (date end)} (date known-on))
                   [:because :invoice])
        why (fn [m] (update-vals m #(if (map? %) (dissoc % :id) %)))]
    (-> (update inv :because why)
        (update :lines (partial mapv #(update % :because why))))))

(defn- figures [inv]
  (-> (dissoc inv :because) (update :lines (partial mapv #(dissoc % :because)))))

(defn- october [ledger known-on] (explained ledger known-on "2026-10-01" "2026-11-01"))
(defn- november [ledger known-on] (explained ledger known-on "2026-11-01" "2026-12-01"))

(defn- sign-up! [ledger plan]
  (core/record! ledger (date "2026-10-01") [{:fact :sign-up :customer "c1" :plan plan :from (date "2026-10-01")}]))

(deftest the-rounding-rule-is-data
  (let [ledger (datomic/fresh-ledger)
        half-up {:mode :half-up :tax-level :per-line :from (date "2026-01-01") :recorded (date "2026-09-01")}
        october-figures {:lines [{:plan :basic :days 10 :amount 968} {:plan :pro :days 21 :amount 4068}]
                         :subtotal 5036 :tax 504 :total 5540}
        november-before {:lines [{:plan :pro :days 15 :amount 3003} {:plan :basic :days 15 :amount 1501}]
                         :subtotal 4504 :tax 450 :total 4954}]
    (core/record! ledger (date "2026-09-01")
                  [{:fact :price :plan :basic :yen 3001 :from (date "2026-01-01") :tax-treatment :exclusive}
                   {:fact :price :plan :pro :yen 6005 :from (date "2026-01-01") :tax-treatment :exclusive}
                   {:fact :tax-rate :percent 10 :from (date "2026-01-01")}
                   {:fact :rounding :mode :half-up :tax-level :per-line :from (date "2026-01-01")}])
    (sign-up! ledger :basic)
    (core/record! ledger (date "2026-10-11") [{:fact :plan-change :customer "c1" :plan :pro :from (date "2026-10-11")}])
    (core/record! ledger (date "2026-11-02") [{:fact :plan-change :customer "c1" :plan :basic :from (date "2026-11-16")}])

    (testing "half up, per line: Basic 3001 x 10/31 = 968.06 -> 968, Pro 6005 x 21/31 = 4067.90 -> 4068;
              tax 96.8 -> 97 and 406.8 -> 407"
      (is (= october-figures (figures (october ledger "2026-11-04")))))
    (testing "Pro 6005 x 15/30 = 3002.5 -> 3003, Basic 3001 x 15/30 = 1500.5 -> 1501; tax 300.3 -> 300, 150.1 -> 150"
      (is (= november-before (figures (november ledger "2026-11-04"))))
      (is (= half-up (get-in (november ledger "2026-11-04") [:because :rounding]))))

    (core/record! ledger (date "2026-11-05")
                  [{:fact :rounding :mode :down :tax-level :per-invoice :from (date "2026-11-01")}])

    (testing "a different rule recorded, no code changed: down, per invoice from 1 November:
              3002.5 -> 3002, 1500.5 -> 1500; tax 300.2 + 150.0 = 450.2 -> 450"
      (let [inv (november ledger "2026-11-05")]
        (is (= {:lines [{:plan :pro :days 15 :amount 3002} {:plan :basic :days 15 :amount 1500}]
                :subtotal 4502 :tax 450 :total 4952}
               (figures inv)))
        (is (= {:mode :down :tax-level :per-invoice :from (date "2026-11-01") :recorded (date "2026-11-05")}
               (get-in inv [:because :rounding])))))
    (testing "October started before the new rule, so it keeps half up per line
              (down per invoice would give 968 + 4067 and tax 503)"
      (let [inv (october ledger "2026-11-05")]
        (is (= october-figures (figures inv)))
        (is (= half-up (get-in inv [:because :rounding])))))
    (testing "November as known before the rule was recorded reproduces exactly"
      (is (= november-before (figures (november ledger "2026-11-04"))))
      (is (= half-up (get-in (november ledger "2026-11-04") [:because :rounding]))))))

(deftest the-tax-treatment-is-data
  (let [ledger (datomic/fresh-ledger)
        default {:mode :half-up :tax-level :per-line :default true}
        exclusive {:lines [{:plan :basic :days 31 :amount 1000}] :subtotal 1000 :tax 100 :total 1100}
        exclusive-nov (assoc-in exclusive [:lines 0 :days] 30)]
    (core/record! ledger (date "2026-09-01")
                  [{:fact :price :plan :basic :yen 1000 :from (date "2026-01-01") :tax-treatment :exclusive}
                   {:fact :tax-rate :percent 10 :from (date "2026-01-01")}])
    (sign-up! ledger :basic)
    (core/record! ledger (date "2026-10-20")
                  [{:fact :price :plan :basic :yen 1000 :from (date "2026-11-01") :tax-treatment :inclusive}])

    (testing "from November the same 1000 includes its tax: 1000 x 10/110 = 90.90.. -> 91, subtotal 909"
      (let [inv (november ledger "2026-10-20")]
        (is (= {:lines [{:plan :basic :days 30 :amount 1000}] :subtotal 909 :tax 91 :total 1000}
               (figures inv)))
        (is (= {:plan :basic :yen 1000 :tax-treatment :inclusive :from (date "2026-11-01")
                :recorded (date "2026-10-20")}
               (get-in inv [:lines 0 :because :price])))
        (is (= default (get-in inv [:because :rounding])))))
    (testing "October keeps the exclusive price: 1000 + 10% tax"
      (is (= exclusive (figures (october ledger "2026-10-20"))))
      (is (= :exclusive (get-in (october ledger "2026-10-20") [:lines 0 :because :price :tax-treatment]))))
    (testing "November as known before the inclusive price was recorded reproduces exactly"
      (is (= exclusive-nov (figures (november ledger "2026-10-19")))))

    (core/record! ledger (date "2026-10-25")
                  [{:fact :price :plan :basic :yen 1000 :from (date "2026-11-01") :tax-treatment :exclusive}])

    (testing "correcting only the treatment changes November back and dates the price to the correction"
      (let [inv (november ledger "2026-10-25")]
        (is (= exclusive-nov (figures inv)))
        (is (= (date "2026-10-25") (get-in inv [:lines 0 :because :price :recorded])))))
    (testing "and the view of 20 October still carves the tax out"
      (is (= 91 (:tax (november ledger "2026-10-20")))))))
