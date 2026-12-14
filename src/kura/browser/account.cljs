(ns kura.browser.account
  "What the operator's page reads off a customer's history, the API's answer as JSON: the
  customer's months (`months`), where its account stands (`summary`), one row per month of what
  was issued and collected (`statement`), and the invoice worked out again from the reasons the
  server gave (`invoice-here`). Pure: no DOM and no fetch, so the shared tests run it on Node."
  (:require [kura.core.calendar :as calendar]
            [kura.core.owed :as owed]))

(defn- after? [a b] (pos? (compare a b)))

(defn plan-changes
  "The customer's plan changes as they stand after every write: {from plan}. A correction
  replaces the plan of its day, a move takes it to another day."
  [history]
  (reduce (fn [changes {:keys [fact plan from to]}]
            (case fact
              ("sign-up" "plan-change") (assoc changes from plan)
              "plan-change-moved" (-> changes (dissoc from) (assoc to (get changes from)))
              changes))
          (sorted-map) history))

(defn cancellations
  "The customer's cancellations as they stand: {from reason}; a withdrawn one is gone."
  [history]
  (reduce (fn [cancelled {:keys [fact from reason]}]
            (case fact
              "cancellation" (assoc cancelled from reason)
              "cancellation-withdrawn" (dissoc cancelled from)
              cancelled))
          (sorted-map) history))

(defn months
  "The customer's months from its first day of service, by its anchor day (`calendar/anchor-of`,
  `calendar/month-end`), up to the one after today's: [{:start :end}]."
  [history today]
  ;; shortcut: the anchor from the plan changes on the history, not the anchor day the first issue
  ;; recorded, which differs only when a plan change earlier than every other came after it; the
  ;; API then refuses the month (400, naming the anchor), which the page shows
  (let [froms (keys (plan-changes history))]
    (when (seq froms)
      (let [anchor (calendar/anchor-of {:changes (map #(hash-map :from %) froms)})
            starts (iterate #(calendar/month-end anchor %) (first froms))
            [past [next-month]] (split-with #(not (after? % today)) starts)]
        (mapv (fn [start] {:start start :end (calendar/month-end anchor start)}) (concat past [next-month]))))))

(defn- payments
  "The collection attempts on the history, by the start of the month they collect for:
  {start [{:key :amount :outcome}]}, in the order made; :outcome nil while unanswered."
  [history]
  (let [attempts (reduce (fn [m {:keys [fact key start amount outcome]}]
                           (case fact
                             "collection" (assoc m key {:key key :start start :amount amount :order (count m)})
                             "collected" (assoc-in m [key :outcome] outcome)
                             m))
                         {} history)]
    (update-vals (group-by :start (sort-by :order (vals attempts))) vec)))

(defn payment-of
  "A month's collection in a word: :paid when an attempt was paid, else the last answer
  (:declined), :pending when the last attempt is unanswered, nil when none was made; with the
  number of attempts."
  [attempts]
  (when (seq attempts)
    {:state (cond (some #(= "paid" (:outcome %)) attempts) :paid
                  (:outcome (peek attempts)) (keyword (:outcome (peek attempts)))
                  :else :pending)
     :attempts (count attempts)}))

(defn statement
  "One row per month, newest first: the customer's months up to its cancellation, if any (a
  month that starts on or after it is not billed), and any month issued off them, each
  with what was issued for it (its issues' totals and the credit they applied, summed), how
  it was settled, and its collection (`payment-of`)."
  [history today]
  (let [issues (group-by :start (filter #(= "issued" (:fact %)) history))
        paid (payments history)
        [cancelled-from] (last (cancellations history))
        computed (cond->> (months history today)
                   cancelled-from (filter #(neg? (compare (:start %) cancelled-from))))
        anchor (calendar/anchor-of {:changes (map #(hash-map :from %) (keys (plan-changes history)))})
        extra (for [start (keys issues) :when (not-any? #(= start (:start %)) computed)]
                {:start start :end (calendar/month-end anchor start)})]
    (->> (concat computed extra)
         (sort-by :start)
         reverse
         (mapv (fn [{:keys [start] :as month}]
                 (let [issued (get issues start)]
                   (cond-> month
                     (seq issued) (assoc :issued (reduce + (map :total issued))
                                         :credit-applied (reduce + (map #(:credit-applied % 0) issued))
                                         :settled-as (:settled-as (peek issued))
                                         :issues (count issued))
                     (get paid start) (assoc :payment (payment-of (get paid start))))))))))

(defn summary
  "Where the account stands on today: :status (:active, :cancelling from a day after today, or
  :cancelled), the cancellation that decides it, the plan in force today, the first day of
  service, the credit balance read off the issued entries (made by an issue settled as
  carry-credit, used by any issue's credit applied), and the last answer of a collection."
  [history today]
  (let [changes (plan-changes history)
        [from reason] (last (cancellations history))
        last-answer (last (filter #(= "collected" (:fact %)) history))
        issued (filter #(= "issued" (:fact %)) history)]
    {:status (cond (nil? from) :active (after? from today) :cancelling :else :cancelled)
     :cancellation (when from {:from from :reason reason})
     :plan (some->> changes (remove #(after? (key %) today)) last val)
     :since (first (keys changes))
     :credit (- (reduce + (for [{:keys [settled-as total]} issued :when (= "carry-credit" settled-as)] (- total)))
                (reduce + (map #(:credit-applied % 0) issued)))
     :last-payment (when last-answer {:outcome (keyword (:outcome last-answer)) :on (:recorded last-answer)
                                      :start (:start last-answer)})}))

(defn month-of
  "The start of the month in months that holds the day, or nil."
  [months day]
  (:start (last (filter #(not (after? (:start %) day)) months))))

(defn- keywords [m ks] (reduce (fn [m k] (if (string? (get m k)) (update m k keyword) m)) m ks))

(defn invoice-here
  "The invoice for the period, reckoned here by `owed/invoice` from the reasons the server gave
  under :because: each line's plan change and price, and the tax rate, rounding, discount and
  cancellation it applied. JSON's strings are keywords again where the core compares keywords."
  [{:keys [start end]} {:keys [lines because]}]
  (let [{:keys [tax-rate rounding discount cancellation]} because]
    (owed/invoice {:start start :end end
                   :changes (map #(keywords (get-in % [:because :plan-change]) [:plan]) lines)
                   :prices (map #(keywords (get-in % [:because :price]) [:plan :tax-treatment]) lines)
                   :tax-rates (remove nil? [tax-rate])
                   ;; the default rounding, used when none is in force, has no :from and is the core's own
                   :roundings (if (:default rounding) [] [(keywords rounding [:mode :tax-level])])
                   :discounts (remove nil? [discount])
                   :cancellations (remove nil? [(some-> cancellation (keywords [:reason]))])})))
