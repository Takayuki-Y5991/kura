(ns kura.rounding-test
  "Rounding and tax treatment are rules recorded with effective dates, like prices."
  (:require [clojure.test :refer [deftest is testing]]
            [datomic.client.api :as d]
            [kura.ledger :as ledger]
            [kura.owed :as owed]
            [kura.slice-test :refer [date inst fresh-conn]]))

(defn- explained
  "Customer c1's invoice for [start end) as known on the given date, :id removed from the reasons."
  [conn known-on start end]
  (let [db (ledger/as-known conn (date known-on))
        inv (owed/invoice {:start (date start) :end (date end)
                           :changes (ledger/plan-changes db "c1")
                           :prices (ledger/prices db)
                           :tax-rates (ledger/tax-rates db)
                           :roundings (ledger/roundings db)})
        why (fn [m] (update-vals m #(if (map? %) (dissoc % :id) %)))]
    (-> (update inv :because why)
        (update :lines (partial mapv #(update % :because why))))))

(defn- figures [inv]
  (-> (dissoc inv :because) (update :lines (partial mapv #(dissoc % :because)))))

(defn- october [conn known-on] (explained conn known-on "2026-10-01" "2026-11-01"))
(defn- november [conn known-on] (explained conn known-on "2026-11-01" "2026-12-01"))

(defn- sign-up! [conn plan]
  (ledger/record! conn (date "2026-10-01")
                  [{:db/id "c" :customer/id "c1"}
                   {:plan-change/customer "c" :plan-change/plan plan
                    :plan-change/effective-from (inst "2026-10-01")}]))

(deftest the-rounding-rule-is-data
  (let [conn (fresh-conn)
        half-up {:mode :half-up :tax-level :per-line :from (date "2026-01-01") :recorded (date "2026-09-01")}
        october-figures {:lines [{:plan :basic :days 10 :amount 968} {:plan :pro :days 21 :amount 4068}]
                         :subtotal 5036 :tax 504 :total 5540}
        november-before {:lines [{:plan :pro :days 15 :amount 3003} {:plan :basic :days 15 :amount 1501}]
                         :subtotal 4504 :tax 450 :total 4954}]
    (ledger/record! conn (date "2026-09-01")
                    [{:price/plan :basic :price/monthly-yen 3001 :price/tax-treatment :exclusive
                      :price/effective-from (inst "2026-01-01")}
                     {:price/plan :pro :price/monthly-yen 6005 :price/tax-treatment :exclusive
                      :price/effective-from (inst "2026-01-01")}
                     {:tax/percent 10 :tax/effective-from (inst "2026-01-01")}
                     {:rounding/mode :half-up :rounding/tax-level :per-line
                      :rounding/effective-from (inst "2026-01-01")}])
    (sign-up! conn :basic)
    (ledger/record! conn (date "2026-10-11")
                    [{:plan-change/customer [:customer/id "c1"] :plan-change/plan :pro
                      :plan-change/effective-from (inst "2026-10-11")}])
    (ledger/record! conn (date "2026-11-02")
                    [{:plan-change/customer [:customer/id "c1"] :plan-change/plan :basic
                      :plan-change/effective-from (inst "2026-11-16")}])

    (testing "half up, per line: Basic 3001 x 10/31 = 968.06 -> 968, Pro 6005 x 21/31 = 4067.90 -> 4068;
              tax 96.8 -> 97 and 406.8 -> 407"
      (is (= october-figures (figures (october conn "2026-11-04")))))
    (testing "Pro 6005 x 15/30 = 3002.5 -> 3003, Basic 3001 x 15/30 = 1500.5 -> 1501; tax 300.3 -> 300, 150.1 -> 150"
      (is (= november-before (figures (november conn "2026-11-04"))))
      (is (= half-up (get-in (november conn "2026-11-04") [:because :rounding]))))

    (ledger/record! conn (date "2026-11-05")
                    [{:rounding/mode :down :rounding/tax-level :per-invoice
                      :rounding/effective-from (inst "2026-11-01")}])

    (testing "a different rule recorded, no code changed: down, per invoice from 1 November:
              3002.5 -> 3002, 1500.5 -> 1500; tax 300.2 + 150.0 = 450.2 -> 450"
      (let [inv (november conn "2026-11-05")]
        (is (= {:lines [{:plan :pro :days 15 :amount 3002} {:plan :basic :days 15 :amount 1500}]
                :subtotal 4502 :tax 450 :total 4952}
               (figures inv)))
        (is (= {:mode :down :tax-level :per-invoice :from (date "2026-11-01") :recorded (date "2026-11-05")}
               (get-in inv [:because :rounding])))))
    (testing "October started before the new rule, so it keeps half up per line
              (down per invoice would give 968 + 4067 and tax 503)"
      (let [inv (october conn "2026-11-05")]
        (is (= october-figures (figures inv)))
        (is (= half-up (get-in inv [:because :rounding])))))
    (testing "November as known before the rule was recorded reproduces exactly"
      (is (= november-before (figures (november conn "2026-11-04"))))
      (is (= half-up (get-in (november conn "2026-11-04") [:because :rounding]))))))

(deftest the-tax-treatment-is-data
  (let [conn (fresh-conn)
        default {:mode :half-up :tax-level :per-line :default true}
        exclusive {:lines [{:plan :basic :days 31 :amount 1000}] :subtotal 1000 :tax 100 :total 1100}
        exclusive-nov (assoc-in exclusive [:lines 0 :days] 30)]
    (ledger/record! conn (date "2026-09-01")
                    [{:price/plan :basic :price/monthly-yen 1000 :price/tax-treatment :exclusive
                      :price/effective-from (inst "2026-01-01")}
                     {:tax/percent 10 :tax/effective-from (inst "2026-01-01")}])
    (sign-up! conn :basic)
    (ledger/record! conn (date "2026-10-20")
                    [{:price/plan :basic :price/monthly-yen 1000 :price/tax-treatment :inclusive
                      :price/effective-from (inst "2026-11-01")}])

    (testing "from November the same 1000 includes its tax: 1000 x 10/110 = 90.90.. -> 91, subtotal 909"
      (let [inv (november conn "2026-10-20")]
        (is (= {:lines [{:plan :basic :days 30 :amount 1000}] :subtotal 909 :tax 91 :total 1000}
               (figures inv)))
        (is (= {:plan :basic :yen 1000 :tax-treatment :inclusive :from (date "2026-11-01")
                :recorded (date "2026-10-20")}
               (get-in inv [:lines 0 :because :price])))
        (is (= default (get-in inv [:because :rounding])))))
    (testing "October keeps the exclusive price: 1000 + 10% tax"
      (is (= exclusive (figures (october conn "2026-10-20"))))
      (is (= :exclusive (get-in (october conn "2026-10-20") [:lines 0 :because :price :tax-treatment]))))
    (testing "November as known before the inclusive price was recorded reproduces exactly"
      (is (= exclusive-nov (figures (november conn "2026-10-19")))))

    (let [nov-price (->> (ledger/prices (d/db conn)) (filter #(= (date "2026-11-01") (:from %))) first :id)]
      (ledger/record! conn (date "2026-10-25") [[:db/add nov-price :price/tax-treatment :exclusive]]))

    (testing "correcting only the treatment changes November back and dates the price to the correction"
      (let [inv (november conn "2026-10-25")]
        (is (= exclusive-nov (figures inv)))
        (is (= (date "2026-10-25") (get-in inv [:lines 0 :because :price :recorded])))))
    (testing "and the view of 20 October still carves the tax out"
      (is (= 91 (:tax (november conn "2026-10-20")))))))
