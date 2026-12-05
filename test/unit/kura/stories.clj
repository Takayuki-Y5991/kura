(ns kura.stories
  "Seeded customer stories, each with the answers it must produce.
  A story is plain data: dated recordings of facts, and an answer key. The answers come
  from walking the period day by day over what the generator knew on each recorded
  date; nothing here calls kura.core or the ledger."
  (:import (java.time LocalDate)
           (java.util Random)))

(def customer "c1")
(def plans [:basic :pro])
(def modes [:half-up :half-even :down :up])
(def tax-levels [:per-line :per-invoice])
(def treatments [:exclusive :inclusive])
(def reasons [:customer-request :policy-violation])
(def all-tags (into #{:S1 :S2 :S3 :S4 :S5 :S7 :S9 :S10 :returned :prepaid :default-rounding
                      :credit-made :credit-used :credit-left-over}
                   (concat modes tax-levels treatments)))

(defn- pick [^Random rng coll] (nth coll (.nextInt rng (count coll))))
(defn- between [^Random rng lo hi] (+ lo (.nextInt rng (inc (- hi lo)))))
(defn- days-from [^LocalDate start] (iterate #(.plusDays ^LocalDate % 1) start))
(defn- after? [^LocalDate a ^LocalDate b] (.isAfter a b))

;; --- what the generator knows: facts applied to a plain map ---

(defn- learn [state {:keys [fact plan from to] :as f}]
  (case fact
    :price (update state :prices conj {:plan plan :yen (:yen f) :from from :treatment (:tax-treatment f)})
    :rounding (update state :roundings conj {:mode (:mode f) :level (:tax-level f) :from from})
    :tax-rate (update state :tax conj {:percent (:percent f) :from from})
    :policy (update state :policies conj {:plan plan :action (:on-overpayment f) :from from})
    (:sign-up :plan-change) (update state :changes conj {:plan plan :from from})
    :plan-change-moved (update state :changes (partial mapv #(if (= from (:from %)) (assoc % :from to) %)))
    :cancellation (update state :cancellations conj {:reason (:reason f) :from from})
    :issue (update-in state [:issued (:start f)] (fnil conj []) (:expected f))))

;; --- the answer key: the true plan on each day, then prepaid arithmetic ---

(defn- to-yen
  "x, exact and not negative, to whole yen by the mode, with integer arithmetic only."
  [x mode]
  (if (integer? x)
    (long x)
    (let [n (long (numerator x)) d (long (denominator x)) q (quot n d) twice-r (* 2 (rem n d))]
      (case mode
        :down q
        :up (inc q)
        :half-up (if (< twice-r d) q (inc q))
        :half-even (cond (< twice-r d) q (> twice-r d) (inc q) (even? q) q :else (inc q))))))

(defn- governing
  "The entry that started most recently on or before the day, or nil."
  [entries day]
  (reduce (fn [best e] (if (and best (after? (:from best) (:from e))) best e))
          nil
          (remove #(after? (:from %) day) entries)))

(defn- expected-invoice
  "The invoice, with :tags naming the rounding and tax treatments it used, and what a
  cancellation did to it."
  [state start end]
  (let [days (take-while #(.isBefore ^LocalDate % end) (days-from start))
        price (fn [plan] (governing (filter #(= plan (:plan %)) (:prices state)) start))
        rule (governing (:roundings state) start)
        {:keys [mode level]} (or rule {:mode :half-up :level :per-line})
        ;; one timeline of plan changes and the cancellations known by the first day, a change
        ;; winning a tie; a day governed by a cancellation has no plan
        ended (remove #(after? (:from %) start) (:cancellations state))
        timeline (concat ended (:changes state))
        runs (partition-by identity (map #(governing timeline %) days))
        lines (vec (for [run runs
                         :let [plan (:plan (first run))]
                         :when plan]
                     {:plan plan :days (count run)
                      :amount (to-yen (/ (* (:yen (price plan)) (count run)) (count days)) mode)}))
        percent (:percent (governing (:tax state) start))
        treated (group-by #(:treatment (price (:plan %))) lines)
        tax (fn [treatment divisor]
              (let [exact (map #(/ (* (:amount %) percent) divisor) (treated treatment))]
                (if (= :per-line level)
                  (reduce + (map #(to-yen % mode) exact))
                  (to-yen (reduce + exact) mode))))
        inside (tax :inclusive (+ 100 percent))
        on-top (tax :exclusive 100)
        subtotal (- (reduce + (map :amount lines)) inside)]
    {:lines lines :subtotal subtotal :tax (+ inside on-top) :total (+ subtotal inside on-top)
     :tags (cond-> (into #{mode level} (keys treated))
             (nil? rule) (conj :default-rounding)
             (some #(and (after? (:from %) start) (.isBefore ^LocalDate (:from %) end)) (:tax state)) (conj :S4)
             ;; the sign-up starts every period's days, so only a cancellation can leave none
             (empty? lines) (conj ({:customer-request :S5 :policy-violation :S10}
                                   (:reason (governing ended start))))
             (some (fn [{:keys [plan from]}]
                     (and plan (some #(not (after? (:from %) from)) (:cancellations state))))
                   (map first runs)) (conj :returned))}))

(defn- credit-balance
  "Credit carried by everything issued so far, in every period, less credit applied."
  [state]
  (reduce + (for [record (apply concat (vals (:issued state)))]
              (- (if (= :carry-credit (:settled-as record)) (- (:total record)) 0)
                 (:credit-applied record)))))

(defn- expected-adjustment [state start invoice]
  (let [issued (get-in state [:issued start])
        minus (fn [k] (- (k invoice) (reduce + (map k issued))))
        total (minus :total)
        paid-under (:plan (first (:lines invoice)))
        balance (credit-balance state)
        applied (if (pos? total) (min balance total) 0)]
    {:subtotal (minus :subtotal) :tax (minus :tax) :total total
     :action (cond (pos? total) :charge
                   (zero? total) :none
                   :else (:action (governing (filter #(= paid-under (:plan %)) (:policies state))
                                             start)))
     :credit-balance balance :credit-applied applied :due (if (pos? total) (- total applied) 0)}))

(defn- answers [state known-on periods]
  (for [[start end] periods
        :let [invoice (expected-invoice state start end)]]
    {:known-on known-on :start start :end end :tags (:tags invoice)
     :invoice (dissoc invoice :tags) :adjustment (expected-adjustment state start invoice)}))

;; --- events: each returns [facts tags], or nil when it cannot happen today ---

(defn- free-date
  "A date in [lo hi] on which no plan change starts, or nil."
  [rng state lo hi]
  (let [taken (set (map :from (:changes state)))
        free (vec (remove taken (take-while #(not (after? % hi)) (days-from lo))))]
    (when (seq free) (pick rng free))))

(defn- latest [a b] (if (after? a b) a b))
(defn- earliest [a b] (if (after? a b) b a))

(defn- change [rng state ^LocalDate signup ^LocalDate today]
  (when-let [from (free-date rng state (latest (.plusDays signup 1) (.minusDays today 20)) today)]
    [[{:fact :plan-change :customer customer :plan (pick rng plans) :from from}]
     (cond-> #{}
       (after? today from) (conj :S1)
       (some #(after? (:from %) from) (:changes state)) (conj :S9))]))

(defn- amend
  "Moves a plan change by up to 6 days, never across a cancellation: that would turn a plan
  change into a sign-up or back, which is not a correction."
  [rng state ^LocalDate signup ^LocalDate today]
  (when-let [^LocalDate old (some->> (:changes state) (map :from) (remove #{signup}) vec not-empty (pick rng))]
    (let [cancelled (map :from (:cancellations state))]
      (when-let [new (free-date rng state
                                (reduce latest (latest (.plusDays signup 1) (.minusDays old 6))
                                        (remove #(after? % old) cancelled))
                                (reduce earliest (earliest today (.plusDays old 6))
                                        (map #(.minusDays ^LocalDate % 1) (filter #(after? % old) cancelled))))]
        [[{:fact :plan-change-moved :customer customer :from old :to new}] #{:S2}]))))

(defn- cancel
  "A cancellation dated the day it is recorded, while the customer has a plan."
  [rng state today]
  (when (:plan (governing (concat (:cancellations state) (:changes state)) today))
    [[{:fact :cancellation :customer customer :from today :reason (pick rng reasons)}] #{}]))

(defn- future-price [rng state ^LocalDate today]
  (let [plan (pick rng plans)
        from (.plusMonths (.withDayOfMonth today 1) 1)]
    (when-not (some #(= [plan from] [(:plan %) (:from %)]) (:prices state))
      (let [yen (* 10 (between rng 100 900))]
        [[{:fact :price :plan plan :yen yen :from from :tax-treatment (pick rng treatments)}] #{:S3}]))))

(defn- rounding-rule [rng state ^LocalDate today]
  (let [from (.plusMonths (.withDayOfMonth today 1) 1)]
    (when-not (some #(= from (:from %)) (:roundings state))
      (let [mode (pick rng modes)]
        [[{:fact :rounding :mode mode :tax-level (pick rng tax-levels) :from from}] #{}]))))

(defn- tax-change
  "A new tax rate from a day 1 to 40 days ahead that is not a month's first, so it can fall
  inside a period; never on a day that already has a rate. 8 and 10 alternate, so it shows."
  [rng state ^LocalDate today]
  (let [taken (set (map :from (:tax state)))
        free (vec (remove #(or (= 1 (.getDayOfMonth ^LocalDate %)) (taken %))
                          (take 40 (days-from (.plusDays today 1)))))
        from (pick rng free)]
    [[{:fact :tax-rate :percent (if (= 8 (:percent (governing (:tax state) from))) 10 8) :from from}] #{}]))

(defn- issue [rng state periods today]
  (let [[start end] (pick rng (vec (remove #(after? (first %) today) periods)))
        invoice (expected-invoice state start end)
        due (expected-adjustment state start invoice)
        applied (:credit-applied due)]
    (when (not= :none (:action due))
      [[{:fact :issue :customer customer :start start
         :expected (-> (select-keys due [:subtotal :tax :total :credit-applied])
                       (assoc :settled-as (:action due) :lines (:lines invoice)))}]
       (cond-> #{}
         (= :carry-credit (:action due)) (conj :credit-made)
         (pos? applied) (conj :credit-used)
         (and (pos? applied) (> (:credit-balance due) applied)) (conj :credit-left-over))])))

(defn story
  "The story for a seed: {:seed :tags :recordings [{:on date :facts [...]}] :answers [...]}.
  Facts are maps of the shape `kura.port/Fact`, for `customer`, and one more that is not a
  fact but an instruction to issue: {:fact :issue :customer :start period-start
  :expected {:subtotal :tax :total :settled-as :credit-applied :lines [{:plan :days :amount}]}}.
  An issue settles the adjustment as its action (:charge :refund :carry-credit); a charge
  applies the credit balance up to its total. Its lines are those of the invoice it was
  measured from. An issue is always recorded alone. A cancellation is dated the day it is
  recorded; a change dated on or after it is a new sign-up."
  [seed]
  (let [rng (Random. seed)
        jan (LocalDate/of 2026 1 1)
        signup (LocalDate/of 2026 (int (between rng 3 6)) 1)
        periods (vec (for [m (range 3)] [(.plusMonths signup m) (.plusMonths signup (inc m))]))
        rules (cond-> (vec (concat (for [p plans
                                         :let [yen (* 10 (between rng 100 900))]]
                                     {:fact :price :plan p :yen yen :from jan :tax-treatment (pick rng treatments)})
                                   [{:fact :tax-rate :percent (pick rng [8 10]) :from jan}]
                                   (for [p plans] {:fact :policy :plan p :on-overpayment (pick rng [:refund :carry-credit])
                                                   :from jan})))
                (.nextBoolean rng) (conj (let [mode (pick rng modes)]
                                           {:fact :rounding :mode mode :tax-level (pick rng tax-levels) :from jan})))
        opening [{:on (LocalDate/of 2026 2 1) :facts rules}
                 {:on signup :facts [{:fact :sign-up :customer customer :plan (pick rng plans) :from signup}]}]
        state (reduce learn {} (mapcat :facts opening))]
    (loop [n (between rng 4 8)
           today signup
           state state
           recordings opening
           tags #{}
           key (vec (answers state signup periods))]
      (if (zero? n)
        {:seed seed :recordings recordings :answers key
         :tags (cond-> (into tags (mapcat :tags) key)
                 ;; an earlier answer must survive a later one that differs
                 (some #(apply not= (map :invoice %)) (vals (group-by :start key))) (conj :S7))}
        (let [today (.plusDays ^LocalDate today (between rng 1 12))
              ;; issue weighted 6x: spending a carried credit, with some left over, needs several issues per story;
              ;; the order only decides which seeds get which story (this one gives :credit-left-over 5 of 250)
              [facts new-tags] (or (case (pick rng [:change :change :amend :future-price :rounding :issue :issue :issue :issue
                                                    :cancel :tax-change :issue :issue])
                                     :change nil
                                     :cancel (cancel rng state today)
                                     :amend (amend rng state signup today)
                                     :future-price (future-price rng state today)
                                     :rounding (rounding-rule rng state today)
                                     :tax-change (tax-change rng state today)
                                     :issue (issue rng state periods today))
                                   (change rng state signup today))
              state (reduce learn state facts)
              now (answers state today periods)]
          (recur (dec n) today state
                 (cond-> recordings facts (conj {:on today :facts facts}))
                 (cond-> (into tags new-tags)
                   (some #(and (seq (get-in state [:issued (:start %)]))
                               (not= :none (:action (:adjustment %)))) now) (conj :prepaid))
                 (cond-> key facts (into now))))))))
