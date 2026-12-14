(ns kura.owed-properties-test
  "Rules every invoice and adjustment must obey, checked by test.check on small generated
  inputs to kura.core.owed. A failure prints the shrunk input that breaks the rule."
  (:require [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [kura.core.owed :as owed])
  (:import (java.time LocalDate)
           (java.time.temporal ChronoUnit)))

(def ^:private jan (LocalDate/of 2026 1 1))
(def ^:private modes [:half-up :half-even :down :up])
(def ^:private runs 1000)

(defn- before? [^LocalDate a ^LocalDate b] (.isBefore a b))
(defn- after? [^LocalDate a ^LocalDate b] (.isAfter a b))

(defn- plan-prices
  "One or two prices for the plan on distinct dates, the first in force on day 0."
  [day period-days plan]
  (gen/let [first-day (gen/choose -90 0)
            second-day (gen/choose -90 (dec period-days))
            two? gen/boolean
            [y1 y2] (gen/vector (gen/choose 1 20000) 2)
            [t1 t2] (gen/vector (gen/elements [:exclusive :inclusive nil]) 2)]
    (let [price (fn [d yen treatment]
                  (cond-> {:plan plan :yen yen :from (day d)} treatment (assoc :tax-treatment treatment)))]
      (cond-> [(price first-day y1 t1)]
        (and two? (not= first-day second-day)) (conj (price second-day y2 t2))))))

(def ^:private invoice-input
  "Input to owed/invoice: one calendar month of 2026, plans :a :b (and :c), each priced
  from the period's first day or before, one tax rate, zero or one rounding rule, 0-5
  plan changes on distinct days from 60 days before the period to inside it, 0-2
  cancellations from 60 days before the period to 5 days after it, often next to its edges,
  and 0-2 discounts on distinct first days in the same range, 1 to 70 days long, often 100%."
  (gen/let [month (gen/choose 1 12)
            plans (gen/elements [[:a :b] [:a :b :c]])]
    (let [start (LocalDate/of 2026 (int month) 1)
          end (.plusMonths start 1)
          period-days (.between ChronoUnit/DAYS start end)
          day #(.plusDays start (long %))]
      (gen/let [prices (apply gen/tuple (map #(plan-prices day period-days %) plans))
                percent (gen/elements [0 8 10])
                roundings (gen/one-of [(gen/return [])
                                       (gen/let [mode (gen/elements modes)
                                                 level (gen/elements [:per-line :per-invoice])]
                                         [{:mode mode :tax-level level :from jan}])])
                changes (gen/vector-distinct-by :from
                                                (gen/let [d (gen/choose -60 (dec period-days))
                                                          plan (gen/elements plans)]
                                                  {:plan plan :from (day d)})
                                                {:max-elements 5})
                ;; half on the days next to the period's edges, where the cancellation rule turns
                cancellations (gen/vector (gen/let [d (gen/one-of [(gen/choose -60 (+ period-days 5))
                                                                   (gen/elements [-1 0 1 (dec period-days) period-days])])
                                                    reason (gen/elements [:customer-request :policy-violation])]
                                            {:from (day d) :reason reason})
                                          0 2)
                discounts (gen/vector-distinct-by :from
                                                  (gen/let [d (gen/one-of [(gen/choose -60 (+ period-days 5))
                                                                           (gen/elements [-1 0 1])])
                                                            length (gen/choose 1 70)
                                                            percent (gen/one-of [(gen/return 100) (gen/choose 1 100)])]
                                                    {:percent percent :from (day d) :until (day (+ d length))})
                                                  {:max-elements 2})]
        {:start start :end end :changes changes :prices (vec (apply concat prices))
         :tax-rates [{:percent percent :from jan}] :roundings roundings :cancellations cancellations
         :discounts discounts}))))

;; --- independent readings of the input, not taken from owed ---

(defn- price-of
  "The plan's price in force on the period's first day: the latest dated on or before it."
  [{:keys [start prices]} plan]
  (last (sort-by :from (filter #(and (= plan (:plan %)) (not (after? (:from %) start))) prices))))

(defn- to-yen
  "x, exact and not negative, to whole yen by the mode, with integer arithmetic only."
  [x mode]
  (let [q (if (ratio? x) (quot (numerator x) (denominator x)) x)
        r (- x q)]
    (case mode
      :down q
      :up (if (zero? r) q (inc q))
      :half-up (if (< r 1/2) q (inc q))
      :half-even (cond (< r 1/2) q (> r 1/2) (inc q) (even? q) q :else (inc q)))))

(defn- tax-added-on-exclusive
  "The tax put on top of the lines whose price is not :inclusive (absent counts as exclusive):
  each line's amount x percent / 100, rounded by the rule's mode per line or once per invoice,
  half up per line when no rule is given."
  [{:keys [tax-rates roundings] :as in} lines]
  (let [{:keys [mode tax-level]} (or (first roundings) {:mode :half-up :tax-level :per-line})
        exact (for [{:keys [plan amount]} lines
                    :when (not= :inclusive (:tax-treatment (price-of in plan)))]
                (/ (* amount (:percent (first tax-rates))) 100))]
    (if (= :per-line tax-level)
      (reduce + (map #(to-yen % mode) exact))
      (to-yen (reduce + exact) mode))))

(defn- days-in-force
  "Days of [start end) with a plan in force, walked day by day: on each day the latest of the
  plan changes up to that day and the cancellations up to the first day decides, a plan
  change winning a tie; a cancellation dated after the first day is ignored."
  [{:keys [start end changes cancellations]}]
  (let [ended (remove #(after? (:from %) start) cancellations)]
    (count (for [d (take-while #(before? % end) (iterate #(.plusDays ^LocalDate % 1) start))
                 :let [latest (last (sort-by :from (concat ended (remove #(after? (:from %) d) changes))))]
                 :when (:plan latest)]
             d))))

(defn- discount-of
  "The discount whose dates cover the period's first day and that started latest, or nil."
  [{:keys [start discounts]}]
  (last (sort-by :from (filter #(and (not (after? (:from %) start)) (after? (:until %) start)) discounts))))

;; --- invoice properties ---

(defspec ^{:doc "The total is the subtotal plus the tax."} total-is-subtotal-plus-tax runs
  (prop/for-all [in invoice-input]
    (let [{:keys [subtotal tax total]} (owed/invoice in)]
      (= total (+ subtotal tax)))))

(defspec ^{:doc "The lines sum to the total less the tax added on top of exclusive lines, that tax
  recomputed here from the lines' amounts (tax-added-on-exclusive)."}
  lines-sum-to-the-total-less-tax-on-top runs
  (prop/for-all [in invoice-input]
    (let [{:keys [lines total]} (owed/invoice in)]
      (= (reduce + (map :amount lines)) (- total (tax-added-on-exclusive in lines))))))

(defspec ^{:doc "The lines' days sum to the days of the period on which a plan was in force."}
  line-days-are-the-days-in-force runs
  (prop/for-all [in invoice-input]
    (= (days-in-force in) (reduce + (map :days (:lines (owed/invoice in)))))))

(defspec ^{:doc "Every line amount is less than one yen from yen x days / period-days x (100 - the
  discount's percent) / 100, exact (the discount is taken off before rounding)."}
  line-amounts-are-within-a-yen-of-exact runs
  (prop/for-all [{:keys [start end] :as in} invoice-input]
    (let [period-days (.between ChronoUnit/DAYS start end)
          kept (/ (- 100 (:percent (discount-of in) 0)) 100)]
      (every? (fn [{:keys [plan days amount]}]
                (< (abs (- amount (* kept (/ (* (:yen (price-of in plan)) days) period-days)))) 1))
              (:lines (owed/invoice in))))))

(defspec ^{:doc "With no discount covering the period's first day, the invoice is the one with no
  discounts at all."}
  no-covering-discount-changes-nothing runs
  (prop/for-all [in invoice-input]
    (or (some? (discount-of in)) (= (owed/invoice in) (owed/invoice (dissoc in :discounts))))))

(defspec ^{:doc "A discount never raises the total, the tax or any line."} a-discount-never-raises-a-figure runs
  (prop/for-all [in invoice-input]
    (let [with (owed/invoice in)
          without (owed/invoice (dissoc in :discounts))]
      (and (<= (:total with) (:total without)) (<= (:tax with) (:tax without))
           (every? true? (map <= (map :amount (:lines with)) (map :amount (:lines without))))))))

(defspec ^{:doc "Under a 100% discount every line stays, with its days, at zero, and the total is zero."}
  a-free-period-costs-nothing runs
  (prop/for-all [in invoice-input]
    (let [{:keys [lines total]} (owed/invoice in)]
      (or (not= 100 (:percent (discount-of in)))
          (and (= 0 total) (every? zero? (map :amount lines)) (= (days-in-force in) (reduce + (map :days lines))))))))

(defspec ^{:doc "With only the rounding mode changed, each line rounded down is at most half up and
  half even, each of which is at most rounded up."}
  rounding-modes-are-ordered runs
  (prop/for-all [in invoice-input]
    (let [level (or (:tax-level (first (:roundings in))) :per-line)
          amounts (fn [mode] (mapv :amount (:lines (owed/invoice (assoc in :roundings [{:mode mode :tax-level level :from jan}])))))
          [down half-up half-even up] (map amounts [:down :half-up :half-even :up])]
      (and (every? true? (map <= down half-up up)) (every? true? (map <= down half-even up))))))

(defspec ^{:doc "A cancellation dated after the period's first day and before its end changes
  nothing: the invoice is the same without it."}
  a-cancellation-inside-the-period-changes-nothing runs
  (prop/for-all [{:keys [start end cancellations] :as in} invoice-input]
    (every? (fn [c] (= (owed/invoice in) (owed/invoice (assoc in :cancellations (remove #{c} cancellations)))))
            (filter #(and (after? (:from %) start) (before? (:from %) end)) cancellations))))

(defspec ^{:doc "A period starting on or after a cancellation, with no plan change dated on or
  after that cancellation, has no lines and nothing to pay."}
  after-a-cancellation-nothing-is-owed runs
  (prop/for-all [{:keys [start changes cancellations] :as in} invoice-input]
    (let [{:keys [lines subtotal tax total]} (owed/invoice in)]
      (every? (fn [c] (or (after? (:from c) start)
                          (some #(not (before? (:from %) (:from c))) changes)
                          (and (empty? lines) (= 0 subtotal tax total))))
              cancellations))))

;; --- adjustment properties ---

(def ^:private adjustment-input
  "Input to owed/adjustment: an invoice owed/invoice made from invoice-input, 0-3 issued
  amounts (charges and refunds), a policy per plan, and credit entries. Precondition: the
  credit entries are valid, credit used never exceeds credit made; each issued total is its
  subtotal plus tax."
  (gen/let [in invoice-input
            issued (gen/vector (gen/let [subtotal (gen/choose -5000 20000) tax (gen/choose -500 2000)]
                                 {:subtotal subtotal :tax tax :total (+ subtotal tax)})
                               0 3)
            actions (gen/vector (gen/elements [:refund :carry-credit]) 3)
            made (gen/vector (gen/choose 1 5000) 0 3)
            used (gen/vector (gen/choose 1 5000) 0 3)]
    {:start (:start in) :invoice (owed/invoice in) :issued issued
     :policies (mapv (fn [plan action] {:plan plan :on-overpayment action :from jan}) [:a :b :c] actions)
     :credits (concat (map #(hash-map :kind :made :amount %) made)
                      ;; the uses that fit within the credit made, in order
                      (->> (map vector used (reductions + used))
                           (take-while #(<= (second %) (reduce + made)))
                           (map #(hash-map :kind :used :amount (first %)))))}))

(defspec ^{:doc "The amount due is never negative."} due-is-never-negative runs
  (prop/for-all [in adjustment-input]
    (<= 0 (:due (owed/adjustment in)))))

(defspec ^{:doc "The credit applied is not negative and exceeds neither the credit balance nor the
  charge (the difference when positive, else 0)."}
  credit-applied-is-within-balance-and-charge runs
  (prop/for-all [in adjustment-input]
    (let [{:keys [credit-applied credit-balance total]} (owed/adjustment in)]
      (and (<= 0 credit-applied credit-balance) (<= credit-applied (max total 0))))))

(defspec ^{:doc "The amount due is the charge (the difference when positive, else 0) less the credit
  applied, exactly."}
  due-is-the-charge-less-the-credit-applied runs
  (prop/for-all [in adjustment-input]
    (let [{:keys [total credit-applied due]} (owed/adjustment in)]
      (= due (- (max total 0) credit-applied)))))

(defspec ^{:doc "The adjustment's subtotal plus tax is its total."} adjustment-total-is-subtotal-plus-tax runs
  (prop/for-all [in adjustment-input]
    (let [{:keys [subtotal tax total]} (owed/adjustment in)]
      (= total (+ subtotal tax)))))

(defspec ^{:doc "When the difference is not a charge (not positive), no credit is applied and
  nothing is due."}
  no-charge-no-credit-applied-nothing-due runs
  (prop/for-all [in adjustment-input]
    (let [{:keys [total credit-applied due]} (owed/adjustment in)]
      (or (pos? total) (= 0 credit-applied due)))))

(def ^:private rounding-modes
  {:half-up java.math.RoundingMode/HALF_UP :half-even java.math.RoundingMode/HALF_EVEN
   :down java.math.RoundingMode/DOWN :up java.math.RoundingMode/UP})

(defspec ^{:doc "The shared integer rounding (owed/to-yen, for the browser too, which has no ratios
  and no BigDecimal) rounds n/d as BigDecimal does with the RoundingMode of the same name, for
  either sign."}
  integer-rounding-is-big-decimals runs
  (prop/for-all [n (gen/choose -100000 100000) d (gen/choose 1 400) mode (gen/elements modes)]
    (= (.longValue (.divide (bigdec n) (bigdec d) 0 ^java.math.RoundingMode (rounding-modes mode)))
       (owed/to-yen n d mode))))
