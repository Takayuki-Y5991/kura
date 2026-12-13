(ns kura.core.owed
  "Pure billing arithmetic: facts and rules in, an invoice out. No database, no clock, and
  nothing of the service but one convention: an invoice that needs a rule the
  ledger lacks is refused with an ex-info marked `:kura/refusal :conflict` (issue 22), since
  only the invoice knows which plans get a line."
  (:import (java.math RoundingMode)
           (java.time.temporal ChronoUnit)))

(defn- days [a b] (.between ChronoUnit/DAYS a b))
(defn- later [a b] (if (pos? (compare a b)) a b))
(defn- earlier [a b] (if (neg? (compare a b)) a b))

(defn- in-force
  "The rule with the latest :from that is not after date."
  [rules date]
  (->> rules (remove #(pos? (compare (:from %) date))) (sort-by :from) last))

(defn discount-on
  "The discount for a period starting on date: of those whose [:from :until) holds the date,
  the one that started latest, or nil."
  [discounts date]
  (in-force (filter #(pos? (compare (:until %) date)) discounts) date))

(def ^:private default-rounding
  "Used when no rounding rule is in force."
  {:mode :half-up :tax-level :per-line :default true})

(def ^:private modes
  {:half-up RoundingMode/HALF_UP :half-even RoundingMode/HALF_EVEN
   :down RoundingMode/DOWN :up RoundingMode/UP})

(defn- to-yen
  "An exact amount (integer or ratio) rounded to whole yen by the mode."
  [x mode]
  (if (ratio? x)
    (long (.divide (bigdec (numerator x)) (bigdec (denominator x)) 0 ^RoundingMode (modes mode)))
    (long x)))

(defn- missing
  "Refuses an invoice that needs a rule none of which is in force on the period's first day:
  the ledger lacks it, which the caller can mend by recording it (issue 22)."
  [what date data]
  (throw (ex-info (str "No " what " is in force on " date "; record one taking effect on or before it first")
                  (assoc data :kura/refusal :conflict :missing-on date))))

(defn invoice
  "Invoice for the half-open period [start end).
  changes:   [{:plan keyword :from LocalDate}]
  prices:    [{:plan keyword :yen monthly-yen :from LocalDate :tax-treatment keyword}]
  tax-rates: [{:percent long :from LocalDate}]
  roundings: [{:mode keyword :tax-level keyword :from LocalDate}]
  cancellations: [{:from LocalDate :reason keyword}], optional
  discounts: [{:percent long :from LocalDate :until LocalDate}], optional
  Prices, tax, rounding and the discount are those in force on the first day of the period.
  The latest cancellation dated on or before that day ends every plan change dated before
  it; one dated inside the period is ignored, so the paid period is kept whole. When it
  ended any plan change, it is named under :because :cancellation.
  A discount takes its percent off each line's exact amount, before tax; it is named under
  :because :discount. Amounts stay exact until one rounding step; an :inclusive price carves
  its tax out, any other price adds it on top.
  Each line, and the tax, carries under :because the exact inputs that produced it.
  A line whose plan has no price in force, or lines with no tax rate in force, are refused
  (`missing`) rather than computed."
  [{:keys [start end changes prices tax-rates roundings cancellations discounts]}]
  (let [period-days (days start end)
        cancellation (in-force cancellations start)
        ;; shortcut: a plan change dated on or after a cancellation counts as a new sign-up even if
        ;; recorded before it; make sign-up its own fact if scheduled plan changes are introduced
        ended? #(and cancellation (neg? (compare (:from %) (:from cancellation))))
        rounding (or (in-force roundings start) default-rounding)
        round #(to-yen % (:mode rounding))
        price (fn [plan] (in-force (filter #(= plan (:plan %)) prices) start))
        discount (discount-on discounts start)
        ;; whole periods only, like prices and tax: a discount never splits a period (S8)
        kept (if discount (/ (- 100 (:percent discount)) 100) 1)
        lines (vec (for [[{:keys [plan from] :as change} nxt] (partition 2 1 [nil] (sort-by :from (remove ended? changes)))
                         :let [n (days (later from start) (earlier (or (:from nxt) end) end))
                               rule (price plan)]
                         :when (pos? n)
                         :let [_ (when-not rule (missing (str "price for plan " plan) start {:missing :price :plan plan}))]]
                     {:plan plan :days n :amount (round (* kept (/ (* (:yen rule) n) period-days)))
                      :because {:plan-change change :price rule}}))
        ;; the rate in force on the first day taxes the whole period, as with prices; not split (S4, decided 2026-12-05)
        rate (in-force tax-rates start)
        _ (when (and (seq lines) (not rate)) (missing "tax rate" start {:missing :tax-rate}))
        percent (:percent rate)
        inclusive? #(= :inclusive (get-in % [:because :price :tax-treatment]))
        exact-tax #(/ (* (:amount %) percent) (if (inclusive? %) (+ 100 percent) 100))
        tax-on (fn [lines] (case (:tax-level rounding)
                             :per-line (reduce + (map (comp round exact-tax) lines))
                             :per-invoice (round (reduce + (map exact-tax lines)))))
        added (tax-on (remove inclusive? lines))
        tax (+ added (tax-on (filter inclusive? lines)))
        total (+ (reduce + (map :amount lines)) added)]
    {:lines lines :subtotal (- total tax) :tax tax :total total
     :because (cond-> {:tax-rate rate :rounding rounding}
                (some ended? changes) (assoc :cancellation cancellation)
                discount (assoc :discount discount))}))

(defn adjustment
  "What to settle for a period now: the invoice as currently known, minus everything
  already issued for that period. Issued amounts are taken as recorded; they are not
  recomputed. An overpayment follows the policy of the plan the period was paid under,
  which is the plan in force on its first day.
  invoice:  result of `invoice`
  issued:   [{:subtotal :tax :total}]
  policies: [{:plan keyword :on-overpayment keyword :from LocalDate}]
  credits:  [{:kind :made|:used :amount positive-long}], the customer's, from every period
  Credit is applied after tax, like a payment, up to a charge: :credit-balance is the
  balance before this adjustment, :due the charge less :credit-applied. The subtotal,
  tax and total are the difference before credit."
  [{:keys [start invoice issued policies credits]}]
  (let [minus (fn [k] (- (k invoice) (reduce + (map k issued))))
        difference (minus :total)
        paid-under (:plan (first (:lines invoice)))
        policy (in-force (filter #(= paid-under (:plan %)) policies) start)
        balance (reduce + (map #(case (:kind %) :made (:amount %) :used (- (:amount %))) credits))
        applied (if (pos? difference) (min balance difference) 0)]
    (cond-> {:subtotal (minus :subtotal) :tax (minus :tax) :total difference
             :action (cond (pos? difference) :charge
                           (zero? difference) :none
                           :else (:on-overpayment policy))
             :credit-balance balance :credit-applied applied :due (- (max difference 0) applied)
             :because {:invoice invoice :issued issued :credits credits}}
      (neg? difference) (assoc-in [:because :policy] policy))))
