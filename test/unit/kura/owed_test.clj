(ns kura.owed-test
  "kura.owed on plain maps, no database: rounding rules and tax treatment."
  (:require [clojure.test :refer [deftest is testing]]
            [kura.owed :as owed])
  (:import (java.time LocalDate)))

(defn- date [s] (LocalDate/parse s))
(def ^:private jan (date "2026-01-01"))

(defn- one-day
  "The amount for the last day of a period of period-days, for a plan priced at yen, by mode."
  [mode yen period-days]
  (let [start (date "2026-03-01")]
    (-> (owed/invoice {:start start :end (.plusDays start period-days)
                       :changes [{:plan :p :from (.plusDays start (dec period-days))}]
                       :prices [{:plan :p :yen yen :from jan :tax-treatment :exclusive}]
                       :tax-rates [{:percent 0 :from jan}]
                       :roundings [{:mode mode :tax-level :per-line :from jan}]})
        :lines first :amount)))

(deftest each-mode-rounds-the-exact-amount-once
  (let [modes (fn [yen period-days] (mapv #(one-day % yen period-days) [:half-up :half-even :down :up]))]
    (testing "5 yen x 1 day / 2 days = 2.5: half-up 3, half-even 2, down 2, up 3"
      (is (= [3 2 2 3] (modes 5 2))))
    (testing "7 x 1 / 2 = 3.5: half-up 4, half-even 4, down 3, up 4"
      (is (= [4 4 3 4] (modes 7 2))))
    (testing "10 x 1 / 3 = 3.33..: half-up 3, half-even 3, down 3, up 4"
      (is (= [3 3 3 4] (modes 10 3))))
    (testing "20 x 1 / 3 = 6.66..: half-up 7, half-even 7, down 6, up 7"
      (is (= [7 7 6 7] (modes 20 3))))
    (testing "6 x 1 / 2 = 3 exactly, in every mode"
      (is (= [3 3 3 3] (modes 6 2))))))

(defn- two-days
  "Figures for 1 and 2 March 2026: plan :a on the 1st, plan :b on the 2nd, tax 10%."
  [roundings price-a price-b]
  (let [inv (owed/invoice {:start (date "2026-03-01") :end (date "2026-03-03")
                           :changes [{:plan :a :from (date "2026-03-01")}
                                     {:plan :b :from (date "2026-03-02")}]
                           :prices [(assoc price-a :plan :a :from jan) (assoc price-b :plan :b :from jan)]
                           :tax-rates [{:percent 10 :from jan}]
                           :roundings roundings})]
    (-> (select-keys inv [:subtotal :tax :total])
        (assoc :amounts (mapv :amount (:lines inv)) :rounding (get-in inv [:because :rounding])))))

(defn- rule [mode level] [{:mode mode :tax-level level :from jan}])

(deftest tax-level-decides-when-tax-is-rounded
  (let [exclusive-30 {:yen 30 :tax-treatment :exclusive}]
    (testing "per line: 30 x 1/2 = 15 per line, tax 1.5 -> 2 per line, tax 4, total 30 + 4"
      (is (= {:amounts [15 15] :subtotal 30 :tax 4 :total 34}
             (dissoc (two-days (rule :half-up :per-line) exclusive-30 exclusive-30) :rounding))))
    (testing "per invoice: the same lines, tax 1.5 + 1.5 = 3 rounded once, total 30 + 3"
      (is (= {:amounts [15 15] :subtotal 30 :tax 3 :total 33}
             (dissoc (two-days (rule :half-up :per-invoice) exclusive-30 exclusive-30) :rounding))))))

(deftest an-inclusive-price-carves-its-tax-out
  (let [inclusive-2000 {:yen 2000 :tax-treatment :inclusive}]
    (testing "2000 x 1/2 = 1000 per line, tax inside 1000 x 10/110 = 90.90.. -> 91 per line;
              the total is what the prices charge, 2000; tax 182; subtotal 2000 - 182 = 1818"
      (is (= {:amounts [1000 1000] :subtotal 1818 :tax 182 :total 2000}
             (dissoc (two-days (rule :half-up :per-line) inclusive-2000 inclusive-2000) :rounding))))))

(deftest inclusive-and-exclusive-on-one-invoice
  (testing "per invoice: inclusive 2000 x 1/2 = 1000, its tax 1000 x 10/110 = 90.90.. -> 91;
            exclusive 1010 x 1/2 = 505, its tax 50.5 -> 51; each kind rounded once, so tax
            91 + 51 = 142 (not 141.40.. -> 141); total 1000 + 505 + 51 = 1556; subtotal 1556 - 142 = 1414"
    (is (= {:amounts [1000 505] :subtotal 1414 :tax 142 :total 1556}
           (dissoc (two-days (rule :half-up :per-invoice)
                             {:yen 2000 :tax-treatment :inclusive}
                             {:yen 1010 :tax-treatment :exclusive})
                   :rounding)))))

(deftest with-no-rule-in-force-the-default-applies
  (let [default {:mode :half-up :tax-level :per-line :default true}
        figures {:amounts [15 15] :subtotal 30 :tax 4 :total 34 :rounding default}]
    (testing "no rule, no tax treatment: 29 x 1/2 = 14.5 -> 15 (half up, not 14 by half even),
              exclusive tax 1.5 -> 2 per line (per line, not 3 per invoice), total 30 + 4"
      (is (= figures (two-days nil {:yen 29} {:yen 29}))))
    (testing "a rule effective from 2 March is not in force for a period starting 1 March"
      (is (= figures (two-days [{:mode :down :tax-level :per-invoice :from (date "2026-03-02")}]
                               {:yen 29} {:yen 29}))))))

(defn- with-credits
  "Credit figures of an adjustment owing 1000 + 10% tax = 1100 less what is issued, after the credits."
  [issued credits]
  (-> (owed/adjustment {:start jan
                        :invoice {:lines [{:plan :p}] :subtotal 1000 :tax 100 :total 1100}
                        :issued issued
                        :policies [{:plan :p :on-overpayment :carry-credit :from jan}]
                        :credits credits})
      (dissoc :because)))

(defn- made [amount] {:kind :made :amount amount})
(defn- used [amount] {:kind :used :amount amount})

(deftest credit-is-applied-after-tax-up-to-the-charge
  (let [charge {:subtotal 1000 :tax 100 :total 1100 :action :charge}]
    (testing "credit 500 < charge 1100: all 500 applied, due 1100 - 500 = 600"
      (is (= (assoc charge :credit-balance 500 :credit-applied 500 :due 600)
             (with-credits [] [(made 500)]))))
    (testing "credit 1100 = charge 1100: all applied, due 0"
      (is (= (assoc charge :credit-balance 1100 :credit-applied 1100 :due 0)
             (with-credits [] [(made 1100)]))))
    (testing "credit 2000 - 300 used = 1700 > charge 1100: 1100 applied, due 0;
              once that use is recorded, 1700 - 1100 = 600 remains"
      (is (= (assoc charge :credit-balance 1700 :credit-applied 1100 :due 0)
             (with-credits [] [(made 2000) (used 300)])))
      (is (= 600 (:credit-balance (with-credits [] [(made 2000) (used 300) (used 1100)])))))
    (testing "no credit: 0 applied, due the whole 1100"
      (is (= (assoc charge :credit-balance 0 :credit-applied 0 :due 1100)
             (with-credits [] []))))))

(deftest no-credit-is-applied-to-an-overpayment
  (testing "issued 1500 + 150 = 1650 against 1100: difference -550 is carried, credit 500 untouched, due 0"
    (is (= {:subtotal -500 :tax -50 :total -550 :action :carry-credit
            :credit-balance 500 :credit-applied 0 :due 0}
           (with-credits [{:subtotal 1500 :tax 150 :total 1650}] [(made 500)])))))
