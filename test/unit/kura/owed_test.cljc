(ns kura.owed-test
  "kura.core.owed on plain maps, no database: rounding rules, tax treatment, credit and cancellation.
  Shared (.cljc): run on the JVM and on Node, the same assertions on both."
  (:require [clojure.test :refer [deftest is testing]]
            [kura.core.calendar :as calendar :refer [date]]
            [kura.core.owed :as owed]))

(def ^:private jan (date "2026-01-01"))

(defn- one-day
  "The amount for the last day of a period of period-days, for a plan priced at yen, by mode."
  [mode yen period-days]
  (let [start (date "2026-03-01")]
    (-> (owed/invoice {:start start :end (calendar/plus-days start period-days)
                       :changes [{:plan :p :from (calendar/plus-days start (dec period-days))}]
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

(defn- billed
  "The invoice for [start end) as figures, and the cancellation it names. Plan :p is 3100 a
  month and :q 6200, tax 10% on top: 100 and 200 a day in March (31 days)."
  [start end changes cancellations]
  (let [inv (owed/invoice {:start (date start) :end (date end) :changes changes
                           :prices [{:plan :p :yen 3100 :from jan :tax-treatment :exclusive}
                                    {:plan :q :yen 6200 :from jan :tax-treatment :exclusive}]
                           :tax-rates [{:percent 10 :from jan}]
                           :cancellations cancellations})]
    (merge (select-keys inv [:subtotal :tax :total])
           {:lines (mapv #(dissoc % :because) (:lines inv))}
           (select-keys (:because inv) [:cancellation]))))

(defn- on [plan from] {:plan plan :from (date from)})
(defn- cancel
  ([from] (cancel from :customer-request))
  ([from reason] {:from (date from) :reason reason}))

(def ^:private signed-up [(on :p "2026-03-01")])
(def ^:private empty-invoice {:lines [] :subtotal 0 :tax 0 :total 0})

(deftest a-cancellation-keeps-the-paid-period-and-ends-the-next
  (testing "cancelled 15 March: March is unchanged, 31 days of :p = 3100 + 310"
    (is (= {:lines [{:plan :p :days 31 :amount 3100}] :subtotal 3100 :tax 310 :total 3410}
           (billed "2026-03-01" "2026-04-01" signed-up [(cancel "2026-03-15")])
           (billed "2026-03-01" "2026-04-01" signed-up nil))))
  (testing "April has no lines and nothing to pay, and names the cancellation"
    (is (= (assoc empty-invoice :cancellation (cancel "2026-03-15"))
           (billed "2026-04-01" "2026-05-01" signed-up [(cancel "2026-03-15")]))))
  (testing "cancelled on 1 April, the day April starts: April is emptied, March is untouched"
    (is (= (assoc empty-invoice :cancellation (cancel "2026-04-01"))
           (billed "2026-04-01" "2026-05-01" signed-up [(cancel "2026-04-01")])))
    (is (= (billed "2026-03-01" "2026-04-01" signed-up nil)
           (billed "2026-03-01" "2026-04-01" signed-up [(cancel "2026-04-01")])))))

(deftest a-sign-up-after-a-cancellation
  (let [cancelled [(cancel "2026-03-15")]]
    (testing "after the paid period: charged from its own date, :q 15 of April's 30 days = 3100 + 310"
      (is (= {:lines [{:plan :q :days 15 :amount 3100}] :subtotal 3100 :tax 310 :total 3410
              :cancellation (cancel "2026-03-15")}
             (billed "2026-04-01" "2026-05-01" (conj signed-up (on :q "2026-04-16")) cancelled))))
    (testing "inside the paid period: a plan change there, :p 20 days (2000) + :q 11 days (2200) = 4200 + 420"
      (is (= {:lines [{:plan :p :days 20 :amount 2000} {:plan :q :days 11 :amount 2200}]
              :subtotal 4200 :tax 420 :total 4620}
             (billed "2026-03-01" "2026-04-01" (conj signed-up (on :q "2026-03-21")) cancelled))))
    (testing "and the next period is :q in full, 6200 + 620"
      (is (= {:lines [{:plan :q :days 30 :amount 6200}] :subtotal 6200 :tax 620 :total 6820
              :cancellation (cancel "2026-03-15")}
             (billed "2026-04-01" "2026-05-01" (conj signed-up (on :q "2026-03-21")) cancelled))))))

(deftest a-termination-bills-like-a-cancellation
  (doseq [[start end changes] [["2026-03-01" "2026-04-01" signed-up]
                               ["2026-04-01" "2026-05-01" signed-up]
                               ["2026-04-01" "2026-05-01" (conj signed-up (on :q "2026-04-16"))]]
          :let [figures #(dissoc % :cancellation)
                request (billed start end changes [(cancel "2026-03-15")])
                violation (billed start end changes [(cancel "2026-03-15" :policy-violation)])]]
    (is (= (figures request) (figures violation)) start)
    (is (= (some-> (:cancellation request) (assoc :reason :policy-violation)) (:cancellation violation)) start)))

(deftest two-cancellations-with-a-sign-up-between
  (let [changes (conj signed-up (on :q "2026-04-16"))
        both [(cancel "2026-03-10") (cancel "2026-05-10")]]
    (testing "April: back on :q from 16 April, 15 of 30 days = 3100 + 310, after the first"
      (is (= {:lines [{:plan :q :days 15 :amount 3100}] :subtotal 3100 :tax 310 :total 3410
              :cancellation (cancel "2026-03-10")}
             (billed "2026-04-01" "2026-05-01" changes both))))
    (testing "May: the second cancellation is inside the period, so :q in full, 6200 + 620"
      (is (= {:lines [{:plan :q :days 31 :amount 6200}] :subtotal 6200 :tax 620 :total 6820
              :cancellation (cancel "2026-03-10")}
             (billed "2026-05-01" "2026-06-01" changes both))))
    (testing "June: the second cancellation ends :q, nothing to pay"
      (is (= (assoc empty-invoice :cancellation (cancel "2026-05-10"))
             (billed "2026-06-01" "2026-07-01" changes both))))))

(defn- discounted
  "March's invoice of plan :p, 31 days, at the price, tax 10%, with the discounts and rounding
  rules given: its figures and the discount it names."
  ([discounts] (discounted discounts {:yen 3100 :tax-treatment :exclusive} nil))
  ([discounts price roundings]
   (let [inv (owed/invoice {:start (date "2026-03-01") :end (date "2026-04-01") :changes signed-up
                            :prices [(assoc price :plan :p :from jan)] :tax-rates [{:percent 10 :from jan}]
                            :roundings roundings :discounts discounts})]
     (merge (select-keys inv [:subtotal :tax :total])
            {:amounts (mapv :amount (:lines inv))}
            (select-keys (:because inv) [:discount])))))

(defn- off [percent from until] {:percent percent :from (date from) :until (date until)})

(deftest a-discount-covering-the-first-day-applies-to-the-whole-period
  (let [full {:amounts [3100] :subtotal 3100 :tax 310 :total 3410}]
    (testing "20% from 1 March to 1 April: 3100 x 80% = 2480, tax 248, total 2728, and the discount is named"
      (is (= {:amounts [2480] :subtotal 2480 :tax 248 :total 2728 :discount (off 20 "2026-03-01" "2026-04-01")}
             (discounted [(off 20 "2026-03-01" "2026-04-01")]))))
    (testing "one that starts on 2 March, or ends on 1 March (its first day no longer covered), does not apply;
              nothing is named and the figures are those with no discount"
      (is (= full (discounted [(off 20 "2026-03-02" "2026-05-01")]) (discounted [(off 20 "2026-02-01" "2026-03-01")])
             (discounted nil))))
    (testing "one that covers the first day and ends inside the period still covers the whole period"
      (is (= 2480 (first (:amounts (discounted [(off 20 "2026-02-01" "2026-03-02")]))))))))

(deftest the-discount-that-started-later-applies
  (testing "10% from 1 February and 50% from 15 February both cover 1 March: 50% applies, not 60% or 55%:
            3100 x 50% = 1550, tax 155, total 1705"
    (is (= {:amounts [1550] :subtotal 1550 :tax 155 :total 1705 :discount (off 50 "2026-02-15" "2026-04-01")}
           (discounted [(off 10 "2026-02-01" "2026-05-01") (off 50 "2026-02-15" "2026-04-01")])))))

(deftest a-free-period-keeps-its-lines-at-zero
  (testing "100%: the line stays, 3100 x 0% = 0, tax 0, total 0"
    (is (= {:amounts [0] :subtotal 0 :tax 0 :total 0 :discount (off 100 "2026-03-01" "2026-04-01")}
           (discounted [(off 100 "2026-03-01" "2026-04-01")])))))

(deftest a-discount-is-taken-off-before-the-single-rounding-and-before-tax
  (testing "3101 x 50% = 1550.5, rounded once by the mode: half up 1551 + tax 155.1 -> 155 = 1706;
            half even 1550 + 155 = 1705"
    (is (= {:amounts [1551] :subtotal 1551 :tax 155 :total 1706}
           (dissoc (discounted [(off 50 "2026-03-01" "2026-04-01")] {:yen 3101 :tax-treatment :exclusive}
                               (rule :half-up :per-line))
                   :discount)))
    (is (= {:amounts [1550] :subtotal 1550 :tax 155 :total 1705}
           (dissoc (discounted [(off 50 "2026-03-01" "2026-04-01")] {:yen 3101 :tax-treatment :exclusive}
                               (rule :half-even :per-invoice))
                   :discount))))
  (testing "tax inside: 2000 x 70% = 1400, its tax 1400 x 10/110 = 127.27.. -> 127, subtotal 1273"
    (is (= {:amounts [1400] :subtotal 1273 :tax 127 :total 1400}
           (dissoc (discounted [(off 30 "2026-03-01" "2026-04-01")] {:yen 2000 :tax-treatment :inclusive} nil)
                   :discount)))))
