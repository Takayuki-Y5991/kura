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
(def all-tags (into #{:S1 :S2 :S3 :S4 :S5 :S7 :S8 :S9 :S10 :prepaid :default-rounding
                      :credit-made :credit-used :credit-left-over :free-period}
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
    :cancellation-withdrawn (update state :cancellations (partial filterv #(not= from (:from %))))
    ;; a discount on record with the same first day is corrected
    :discount (update state :discounts #(conj (vec (remove (fn [d] (= from (:from d))) %))
                                              {:percent (:percent f) :from from :until (:until f)}))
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
  "The invoice, with :tags naming the rounding and tax treatments it used, what a cancellation
  did to it, and the discount it took off."
  [state start end]
  (let [days (take-while #(.isBefore ^LocalDate % end) (days-from start))
        price (fn [plan] (governing (filter #(= plan (:plan %)) (:prices state)) start))
        rule (governing (:roundings state) start)
        ;; the discount that started last among those still running on the first day
        discount (governing (filter #(after? (:until %) start) (:discounts state)) start)
        kept (- 100 (:percent discount 0))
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
                      :amount (to-yen (/ (* (:yen (price plan)) (count run) kept) (* (count days) 100)) mode)}))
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
             (and discount (seq lines)) (conj :S8)
             (and (= 0 kept) (seq lines)) (conj :free-period))}))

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

(defn- change
  "A plan change from up to 20 days back, before any cancellation: the ledger refuses one on or after it."
  [rng state ^LocalDate signup ^LocalDate today]
  (when-let [from (free-date rng state (latest (.plusDays signup 1) (.minusDays today 20))
                             (reduce earliest today (map #(.minusDays ^LocalDate (:from %) 1) (:cancellations state))))]
    [[{:fact :plan-change :customer customer :plan (pick rng plans) :from from}]
     (cond-> #{}
       (after? today from) (conj :S1)
       (some #(after? (:from %) from) (:changes state)) (conj :S9))]))

(defn- amend
  "Moves a plan change by up to 6 days, never across a cancellation, which the ledger refuses."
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
  "A cancellation dated the day it is recorded, while the customer has a plan and none starts that day."
  [rng state today]
  (when (and (:plan (governing (concat (:cancellations state) (:changes state)) today))
             (not-any? #(= today (:from %)) (:changes state)))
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

(defn- discount
  "A discount from a day near one of the periods' first days, 1 to 75 days long, 100% half the
  time; a correction when one on record has that first day. Never one that covers, or whose
  correction stops covering, an issued period, which the ledger refuses."
  [rng state periods]
  (let [from (.plusDays ^LocalDate (first (pick rng periods)) (between rng -10 3))
        until (.plusDays from (between rng 1 75))
        percent (if (.nextBoolean rng) 100 (between rng 1 99))
        old (some #(when (= from (:from %)) %) (:discounts state))
        covers? (fn [d day] (and d (not (after? (:from d) day)) (after? (:until d) day)))]
    (when-not (some #(or (covers? {:from from :until until} %) (covers? old %)) (keys (:issued state)))
      [[{:fact :discount :customer customer :percent percent :from from :until until}] #{}])))

(defn- issue-of
  "An issue of the period [start end) as known now, with its tags, or nil when there is nothing
  to settle, unless the period has lines and nothing issued yet: that is issued as a record of zero."
  [state [start end]]
  (let [invoice (expected-invoice state start end)
        due (expected-adjustment state start invoice)
        applied (:credit-applied due)]
    (when (or (not= :none (:action due)) (and (seq (:lines invoice)) (empty? (get-in state [:issued start]))))
      [[{:fact :issue :customer customer :start start
         :expected (-> (select-keys due [:subtotal :tax :total :credit-applied])
                       (assoc :settled-as (:action due) :lines (:lines invoice)))}]
       (cond-> #{}
         (= :carry-credit (:action due)) (conj :credit-made)
         (pos? applied) (conj :credit-used)
         (and (pos? applied) (> (:credit-balance due) applied)) (conj :credit-left-over))])))

(defn- issue [rng state periods today]
  (issue-of state (pick rng (vec (remove #(after? (first %) today) periods)))))

;; --- telling a story: recordings, what is known after each, and the answers then ---

(defn- periods-from [^LocalDate signup] (vec (for [m (range 3)] [(.plusMonths signup m) (.plusMonths signup (inc m))])))

(defn- begun [opening signup periods]
  (let [state (reduce learn {} (mapcat :facts opening))]
    {:state state :recordings opening :tags #{} :key (vec (answers state signup periods))}))

(defn- told
  "The story after recording facts on today, with their tags; nil facts record nothing."
  [{:keys [state recordings tags key]} periods today [facts new-tags]]
  (let [state (reduce learn state facts)
        now (answers state today periods)]
    {:state state
     :recordings (cond-> recordings facts (conj {:on today :facts facts}))
     :tags (cond-> (into tags new-tags)
             (some #(and (seq (get-in state [:issued (:start %)]))
                         (not= :none (:action (:adjustment %)))) now) (conj :prepaid))
     :key (cond-> key facts (into now))}))

(defn- ended [seed {:keys [recordings tags key]}]
  {:seed seed :recordings recordings :answers key
   :tags (cond-> (into tags (mapcat :tags) key)
           ;; an earlier answer must survive a later one that differs
           (some #(apply not= (map :invoice %)) (vals (group-by :start key))) (conj :S7))})

(defn- day [s] (LocalDate/parse s))

(def scripted
  "Stories built on purpose for what random events reach too rarely, by name: an opening, then
  dated steps, each facts or {:issue period-start}. They are answered like any other story."
  (let [rules (fn [basic pro]
                {:on (day "2026-02-01")
                 :facts [{:fact :price :plan :basic :yen basic :from (day "2026-01-01") :tax-treatment :exclusive}
                         {:fact :price :plan :pro :yen pro :from (day "2026-01-01") :tax-treatment :exclusive}
                         {:fact :tax-rate :percent 10 :from (day "2026-01-01")}
                         {:fact :policy :plan :basic :on-overpayment :carry-credit :from (day "2026-01-01")}
                         {:fact :policy :plan :pro :on-overpayment :carry-credit :from (day "2026-01-01")}]})
        sign-up (fn [plan on] {:on (day on) :facts [{:fact :sign-up :customer customer :plan plan :from (day on)}]})]
    {;; a downgrade early in March carries most of Pro's charge, more than April on Basic uses
     :credit-left-over
     {:signup (day "2026-03-01")
      :opening [(rules 1000 6000) (sign-up :pro "2026-03-01")]
      :steps [["2026-03-02" {:issue "2026-03-01"}]
              ["2026-03-03" [{:fact :plan-change :customer customer :plan :basic :from (day "2026-03-03")}]]
              ["2026-03-04" {:issue "2026-03-01"}]
              ["2026-04-01" {:issue "2026-04-01"}]]}
     ;; the first month free, issued as a record of zero, then the second in full
     :free-first-month
     {:signup (day "2026-05-01")
      :opening [(rules 3010 6010) (sign-up :basic "2026-05-01")]
      :steps [["2026-05-02" [{:fact :discount :customer customer :percent 100 :from (day "2026-05-01")
                              :until (day "2026-06-01")}]]
              ["2026-05-03" {:issue "2026-05-01"}]
              ["2026-06-01" {:issue "2026-06-01"}]]}
     ;; a cancellation withdrawn: the next month, emptied by it, is billed again
     :withdrawn-cancellation
     {:signup (day "2026-07-01")
      :opening [(rules 3100 6200) (sign-up :basic "2026-07-01")]
      :steps [["2026-07-02" {:issue "2026-07-01"}]
              ["2026-07-20" [{:fact :cancellation :customer customer :from (day "2026-07-20") :reason :customer-request}]]
              ["2026-07-25" [{:fact :cancellation-withdrawn :customer customer :from (day "2026-07-20")}]]
              ["2026-08-01" {:issue "2026-08-01"}]]}}))

(defn- scripted-story [seed {:keys [signup opening steps]}]
  (let [periods (periods-from signup)]
    (ended seed (reduce (fn [t [on step]]
                          (told t periods (day on)
                                (if (map? step)
                                  (issue-of (:state t) (some #(when (= (day (:issue step)) (first %)) %) periods))
                                  [step #{}])))
                        (begun opening signup periods)
                        steps))))

(defn story
  "The story for a seed, or for the name of a `scripted` one:
  {:seed :tags :recordings [{:on date :facts [...]}] :answers [...]}.
  Facts are maps of the shape `kura.port/Fact`, for `customer`, and one more that is not a
  fact but an instruction to issue: {:fact :issue :customer :start period-start
  :expected {:subtotal :tax :total :settled-as :credit-applied :lines [{:plan :days :amount}]}}.
  An issue settles the adjustment as its action (:charge :refund :carry-credit, or :none for
  a record of zero); a charge applies the credit balance up to its total. Its lines are those
  of the invoice it was measured from. An issue is always recorded alone. A cancellation is dated the day it is
  recorded, and no plan change is dated on or after it: the ledger refuses one. A withdrawal, in
  a scripted story only, names a cancellation on record."
  [seed]
  (if (keyword? seed)
    (scripted-story seed (scripted seed))
    (let [rng (Random. seed)
          jan (LocalDate/of 2026 1 1)
          signup (LocalDate/of 2026 (int (between rng 3 6)) 1)
          periods (periods-from signup)
          rules (cond-> (vec (concat (for [p plans
                                           :let [yen (* 10 (between rng 100 900))]]
                                       {:fact :price :plan p :yen yen :from jan :tax-treatment (pick rng treatments)})
                                     [{:fact :tax-rate :percent (pick rng [8 10]) :from jan}]
                                     (for [p plans] {:fact :policy :plan p :on-overpayment (pick rng [:refund :carry-credit])
                                                     :from jan})))
                  (.nextBoolean rng) (conj (let [mode (pick rng modes)]
                                             {:fact :rounding :mode mode :tax-level (pick rng tax-levels) :from jan})))
          opening [{:on (LocalDate/of 2026 2 1) :facts rules}
                   {:on signup :facts [{:fact :sign-up :customer customer :plan (pick rng plans) :from signup}]}]]
      (loop [n (between rng 4 8)
             today signup
             t (begun opening signup periods)]
        (if (zero? n)
          (ended seed t)
          (let [today (.plusDays ^LocalDate today (between rng 1 12))
                state (:state t)
                ;; issue is the commonest event: credit and prepaid cases need several issues per story
                step (or (case (pick rng [:change :change :amend :future-price :rounding :issue :issue :issue :issue
                                          :cancel :tax-change :issue :issue :discount :discount])
                           :change nil
                           :cancel (cancel rng state today)
                           :amend (amend rng state signup today)
                           :future-price (future-price rng state today)
                           :rounding (rounding-rule rng state today)
                           :tax-change (tax-change rng state today)
                           :discount (discount rng state periods)
                           :issue (issue rng state periods today))
                         (change rng state signup today))]
            (recur (dec n) today (told t periods today step))))))))
