(ns kura.core
  "The use cases: ask what is owed as known on a date and whether a customer is on record,
  record facts, sign a customer up under a new id, issue an adjustment, read a customer's
  history; create a tenant and find its ledger; say which scopes a caller lacks for a request. A
  refusal is an ex-info whose data has :kura/refusal, one of :invalid, :forbidden, :not-found or
  :conflict.
  Storage is reached only through `kura.port`."
  (:require [clojure.string :as str]
            [clojure.walk :as walk]
            [kura.core.owed :as owed]
            [kura.port :as port]
            [malli.core :as m]
            [malli.error :as me])
  (:import (java.time Clock LocalDate)
           (java.util Random)))

(defn- refuse [message data] (throw (ex-info message data)))
(defn- show [x] (pr-str (walk/postwalk #(if (instance? LocalDate %) (symbol (str %)) %) x)))

(defn month-end
  "The day one month from start ends on, for a customer whose anchor day is anchor (1 to 31, or
  nil for none): from a day on the anchor's schedule (the anchor day, or a shorter month's last
  day), the next such day, so an anchor of 31 runs 31 January to 28 February to 31 March, as
  Stripe bills; from any other day, the same day of the next month (`plusMonths`). Anchors 1 to
  28 are always the latter."
  [anchor ^LocalDate start]
  (let [day (.getDayOfMonth start)
        same-day (.plusMonths start 1)]
    (if (and anchor (or (= anchor day) (and (= day (.lengthOfMonth start)) (< day anchor))))
      (.withDayOfMonth same-day (min anchor (.lengthOfMonth same-day)))
      same-day)))

(defn renewing?
  "Whether the renewal rule in force on the day (the latest whose :from is not after it) says
  on, among a ledger's renewal rules (`port/knowledge`'s :renewals). No rule is off."
  [renewals ^LocalDate day]
  (boolean (:on (last (sort-by :from (remove #(.isAfter ^LocalDate (:from %) day) renewals))))))

(defn anchor-of
  "The customer's anchor day in its knowledge: the one recorded at its first issue, or else the
  day of the month of its first day of service, its earliest plan change; nil when it has none."
  [{:keys [anchor-day changes]}]
  (or anchor-day (when-let [froms (seq (map :from changes))] (.getDayOfMonth ^LocalDate (first (sort froms))))))

(defn- check-anchored!
  "Refuses (:invalid) a period whose end is not `month-end` of its start for the customer."
  [known {:keys [start end] :as period}]
  (let [anchor (anchor-of known)
        expected (month-end anchor start)]
    (when-not (= end expected)
      (refuse (str "Refused " (show period) ": one month from " start " ends on " expected
                   " for this customer, whose anchor day is " anchor)
              {:kura/refusal :invalid :period period :anchor-day anchor :end expected}))
    anchor))

(defn- owed-from [known {:keys [start end]}]
  (owed/adjustment (assoc known :start start :invoice (owed/invoice (assoc known :start start :end end)))))

(defn owed-as-known
  "What is left to settle for the customer's period {:start :end}, as known on the date: the
  result of `owed/adjustment`, with the invoice and the reasons under :because. Any period."
  [ledger customer-id {:keys [start] :as period} known-on]
  (owed-from (port/knowledge ledger customer-id start known-on) period))

(defn owed-for-month
  "`owed-as-known` for a period that is one month for the customer's anchor day (`month-end`),
  as `owed` over HTTP and issuing take; refuses (:invalid) any other."
  [ledger customer-id {:keys [start] :as period} known-on]
  (let [known (port/knowledge ledger customer-id start known-on)]
    (check-anchored! known period)
    (owed-from known period)))

(defn on-record?
  "Whether the customer is on record as known on the date. Every customer comes on record
  with a sign-up, which is a plan change, so this asks whether it has one. `owed-as-known`
  alone cannot tell such a customer from one with nothing to bill in the period."
  [ledger customer-id known-on]
  ;; the port asks for a period's start; plan changes do not depend on it
  (boolean (seq (:changes (port/knowledge ledger customer-id known-on known-on)))))

(def ^:private fact-schema (m/schema port/Fact))
(def ^:private kinds (into {} (map (fn [[kind _ schema]] [kind (mapv first (m/children schema))]))
                           (m/children fact-schema)))

(defn- check-shape [fact]
  (when-let [explained (m/explain fact-schema fact)]
    (let [kind (when (map? fact) (:fact fact))]
      (if-let [ks (kinds kind)]
        (refuse (str "Refused " (show fact) ": " (pr-str (me/humanize explained))
                     "; a " kind " fact has exactly the keys " (pr-str ks))
                {:kura/refusal :invalid :fact fact :errors (me/humanize explained)})
        (refuse (str "Unknown fact " (pr-str kind) " in " (show fact) "; a fact is a map whose :fact is one of "
                     (pr-str (keys kinds)))
                {:kura/refusal :invalid :fact fact})))))

(defn- check-priced
  "Refuses (:conflict) the fact when its plan has no price in force on the day, among the
  prices given. Asked of the invoice itself, for one day from that day, so the
  rule and its message are the ones `owed` and issuing refuse with."
  [prices plan ^LocalDate day f]
  (try (owed/invoice {:start day :end (.plusDays day 1) :changes [{:plan plan :from day}] :prices prices})
       (catch clojure.lang.ExceptionInfo e
         ;; a missing tax rate is not this check's business: only the price is asked
         (when (= :price (:missing (ex-data e)))
           (refuse (str "Refused " (show f) ": " (ex-message e)) (assoc (ex-data e) :fact f))))))

(defn- check-against-record
  "Refuses a fact that contradicts what is on record: a sign-up or plan change to a plan with
  no price in force on its first day, a move of a plan change to a day on which its plan has
  none (prices in the same list count, `listed-prices`), a sign-up for a customer already on
  record, a plan change, cancellation or withdrawal for a customer not on record, a move of a
  plan change that is not on record or onto a day already taken, a withdrawal of a cancellation
  that is not on record, a plan change or a move with either day on or after a cancellation of
  the customer (a cancellation is final for its id unless withdrawn), a
  cancellation dated on or before a plan change of the customer, a cancellation dated on
  or before the first day of a period already issued, which would empty that period, and a
  discount that ends on or before its first day or would change the discount of an issued period.
  `known` is the customer's knowledge the fact meets: as recorded, or as a list's earlier facts leave it."
  ([ledger recorded-on {:keys [customer from] :as f}]
   (check-against-record ledger recorded-on f [] (when customer (port/knowledge ledger customer from recorded-on))))
  ([ledger recorded-on {:keys [fact customer from to plan] :as f} listed-prices known]
  (when customer
    (let [starts (set (map :from (:changes known)))
          ;; the prices after this list: a listed price corrects one on record with its plan and day
          prices (concat (remove (fn [p] (some #(= (select-keys % [:plan :from]) (select-keys p [:plan :from])) listed-prices))
                                 (:prices known))
                         listed-prices)]
      (case fact
        :sign-up (cond
                   (starts from)
                   (refuse (str "Refused " (show f) ": " customer " already has a plan change from " from
                                "; to correct its plan, record a :plan-change with that date")
                           {:kura/refusal :conflict :fact f})
                   (seq starts)
                   (refuse (str "Refused " (show f) ": " customer " is already on record, from " (first (sort starts))
                                "; a sign-up makes a new customer, under a new id")
                           {:kura/refusal :conflict :fact f}))
        (:plan-change :plan-change-moved :cancellation :cancellation-withdrawn :discount)
        (when (empty? starts)
          (refuse (str "Refused " (show f) ": no customer " (pr-str customer) " is on record; record a :sign-up first")
                  {:kura/refusal :not-found :fact f}))
        nil)
      (when (#{:sign-up :plan-change} fact) (check-priced prices plan from f))
      (when (= :plan-change-moved fact)
        (cond
          (not (starts from))
          (refuse (str "Refused " (show f) ": " customer " has no plan change from " from
                       " to move; its plan changes start on " (show (sort starts)))
                  {:kura/refusal :conflict :fact f})
          (starts to)
          (refuse (str "Refused " (show f) ": " customer " already has a plan change from " to
                       "; move it to a day with none")
                  {:kura/refusal :conflict :fact f})))
      ;; a cancellation is final for its id: no plan change, or move's day, on or after it
      (when-let [cancelled (and (#{:plan-change :plan-change-moved} fact)
                                (first (sort (map :from (:cancellations known)))))]
        (when (some #(not (.isBefore ^LocalDate % cancelled)) (remove nil? [from to]))
          (refuse (str "Refused " (show f) ": " customer " is cancelled from " cancelled
                       ", and a cancellation is final: a plan change, or either day of a move, is dated before it;"
                       " withdraw the cancellation if the customer goes on without a gap, or sign them up again as a new customer")
                  {:kura/refusal :conflict :fact f :cancelled cancelled})))
      (when (= :cancellation fact)
        (when-let [issued (seq (sort (remove #(.isBefore ^LocalDate % from)
                                             (port/issued-periods ledger customer recorded-on))))]
          (refuse (str "Refused " (show f) ": periods from " (show issued) " are already issued to " customer
                       ", and a cancellation dated on or before a period's first day would empty it;"
                       " a cancellation is dated after the first day of the last issued period")
                  {:kura/refusal :conflict :fact f :issued issued}))
        ;; strictly after: a plan change on the cancellation's own day would stay in force (`owed/invoice`)
        (when-let [later (seq (sort (remove #(.isBefore ^LocalDate % from) starts)))]
          (refuse (str "Refused " (show f) ": " customer " has plan changes from " (show later)
                       ", and a cancellation dated on or before a plan change would leave it in force;"
                       " a cancellation is dated after the customer's last plan change")
                  {:kura/refusal :conflict :fact f :changes later})))
      ;; a withdrawal names a cancellation on record by its natural key, as a move names a plan change
      (when (and (= :cancellation-withdrawn fact) (not-any? #(= from (:from %)) (:cancellations known)))
        (refuse (str "Refused " (show f) ": " customer " has no cancellation from " from " to withdraw"
                     (when-let [on (seq (sort (map :from (:cancellations known))))] (str "; its cancellations are from " (show on))))
                {:kura/refusal :conflict :fact f}))
      (when (= :discount fact)
        (when-not (.isAfter ^LocalDate (:until f) from)
          (refuse (str "Refused " (show f) ": :until " (:until f) " is not after :from " from
                       "; :until is the first day no longer covered")
                  {:kura/refusal :invalid :fact f}))
        ;; a new discount, or a correction of the one with the same first day
        (let [after (conj (remove #(= from (:from %)) (:discounts known)) (select-keys f [:percent :from :until]))
              applying #(select-keys (owed/discount-on % %2) [:from :percent])]
          (when-let [changed (seq (sort (filter #(not= (applying (:discounts known) %) (applying after %))
                                                (port/issued-periods ledger customer recorded-on))))]
            (refuse (str "Refused " (show f) ": it would change the discount of periods from " (show changed)
                         ", already issued to " customer "; a discount is given only for periods not yet issued")
                    {:kura/refusal :conflict :fact f :issued changed}))))
      (when (= :plan-change-moved fact)
        (check-priced prices (:plan (first (filter #(= from (:from %)) (:changes known)))) to f))))))

(defn- natural-keys
  "The natural keys a fact writes or names (`port/Fact`); a move names its two days."
  [{:keys [fact customer plan from to]}]
  (case fact
    (:sign-up :plan-change) [[:plan-change customer from]]
    :plan-change-moved [[:plan-change customer from] [:plan-change customer to]]
    (:cancellation :cancellation-withdrawn) [[:cancellation customer from]]
    (:price :policy) [[fact plan from]]
    [[fact customer from]]))

(defn- after
  "The customer's knowledge as the fact leaves it, in what `check-against-record` reads."
  [known {:keys [fact from to] :as f}]
  (let [put (fn [k v] (update known k #(conj (vec (remove (fn [x] (= from (:from x))) %)) v)))]
    (case fact
      (:sign-up :plan-change) (put :changes (select-keys f [:plan :from]))
      :plan-change-moved (update known :changes (partial map #(if (= from (:from %)) (assoc % :from to) %)))
      :cancellation (put :cancellations (select-keys f [:from :reason]))
      :cancellation-withdrawn (update known :cancellations (partial remove #(= from (:from %))))
      :discount (put :discounts (select-keys f [:percent :from :until])))))

(defn record!
  "Validates facts and stores them as recorded on the date, all or nothing, as one write. A fact
  whose natural key is on record corrects it (see `port/Fact`). Each fact is checked against the
  record as the facts ahead of it in the list leave it, so a list records what its facts sent
  one by one would, or nothing; only the list's prices count wherever they stand. Refuses
  (:conflict) a fact naming a natural key an earlier fact of the list names, unless the two are
  equal: one transaction cannot hold both, so they are separate writes."
  [ledger recorded-on facts]
  (run! check-shape facts)
  ;; the check and the write as one step: no other writer of the ledger between them (`port/alone`)
  (port/alone
   ledger
   (fn []
     (let [listed-prices (map #(dissoc % :fact) (filter #(= :price (:fact %)) facts))]
       (reduce (fn [{:keys [known named]} {:keys [customer] :as f}]
                 (let [k (when customer (or (known customer) (port/knowledge ledger customer (:from f) recorded-on)))]
                   (check-against-record ledger recorded-on f listed-prices k)
                   ;; the adapter writes the whole list against the record before it
                   (when-let [[key earlier] (some #(when-let [e (named %)] (when (not= e f) [% e])) (natural-keys f))]
                     (refuse (str "Refused " (show f) ": " (show earlier) " ahead of it in the same list names "
                                  (show key) " too, and one write cannot hold both; send them as separate writes")
                             {:kura/refusal :conflict :fact f :with earlier}))
                   {:known (cond-> known customer (assoc customer (after k f)))
                    :named (into named (map #(vector % f)) (natural-keys f))}))
               {:known {} :named {}} facts))
     (port/record! ledger recorded-on facts))))

(defn check-month!
  "Refuses (:invalid) a period {:start :end} that cannot be one whole month for any customer, read
  before any storage call: its end the same day of the next month (`plusMonths`), or, from a
  month's last day, a later day of the next month, which an anchor day of 29 to 31 gives
  (`month-end`). Which of these is the customer's is asked once its anchor is read."
  [{:keys [start end] :as period}]
  (when-not (and (map? period) (= #{:start :end} (set (keys period)))
                 (instance? LocalDate start) (instance? LocalDate end)
                 (let [^LocalDate start start ^LocalDate end end same-day (.plusMonths start 1)]
                   (or (= end same-day)
                       (and (= (.getDayOfMonth start) (.lengthOfMonth start))
                            (= (.withDayOfMonth end 1) (.withDayOfMonth same-day 1))
                            (> (.getDayOfMonth end) (.getDayOfMonth same-day))))))
    (refuse (str "Refused " (show period) ": a period is {:start :end}, one whole month from any day,"
                 " its end the same day of the next month")
            {:kura/refusal :invalid :period period})))

(defn- check-no-overlap
  "Refuses (:conflict) a period that overlaps one already issued to the customer, other than the
  same period: what was issued is kept by its first day, so an overlap would bill its days twice.
  An issued period's end is `month-end` of its first day for the customer's anchor."
  [ledger recorded-on customer-id anchor {:keys [^LocalDate start ^LocalDate end]}]
  (when-let [overlapping (seq (sort (filter (fn [^LocalDate issued]
                                              (and (not= issued start) (.isBefore issued end)
                                                   (.isBefore start (month-end anchor issued))))
                                            (port/issued-periods ledger customer-id recorded-on))))]
    (refuse (str "Refused the period from " start " to " end " for " customer-id ": it overlaps the period"
                 (when (next overlapping) "s") " from " (str/join ", " overlapping) " already issued")
            {:kura/refusal :conflict :customer-id customer-id :period-start start :overlapping (vec overlapping)})))



(defn issue!
  "Computes the customer's adjustment for the period {:start :end} as known on recorded-on,
  stores it as issued on that date and returns it, in one step, so a stale adjustment cannot
  be issued. Refuses an adjustment with nothing to settle, except a period with lines and
  nothing issued yet, such as a free one: that is issued as a record of zero. The
  period is one whole month for the customer's anchor day (`check-month!`, `month-end`), and
  one that overlaps a period already issued to the customer, other than the same period, is
  refused (`check-no-overlap`). The issue records the anchor day, so the first one fixes it."
  [ledger recorded-on customer-id {:keys [start] :as period}]
  (check-month! period)
  ;; asking and storing as one step, as in record!
  (port/alone
   ledger
   (fn []
     (let [known (port/knowledge ledger customer-id start recorded-on)
           anchor (check-anchored! known period)
           _ (check-no-overlap ledger recorded-on customer-id anchor period)
           {:keys [action] {:keys [invoice issued]} :because :as adjustment} (owed-from known period)]
       (when (and (contains? #{:none nil} action)
                  (not (and (= :none action) (seq (:lines invoice)) (empty? issued))))
         (refuse (str "Nothing to issue: " customer-id "'s period from " start
                      (if action
                        (str " is settled as known on " recorded-on)
                        " is overpaid, but no overpayment policy is in force for its plan; record a :policy first"))
                 {:kura/refusal :conflict :customer-id customer-id :period-start start :action action}))
       (port/record-issued! ledger recorded-on customer-id start adjustment anchor)
       adjustment))))

(defn history
  "Every write made about the customer, in the order recorded (`port/history`). Refuses
  (:not-found) a customer never on record: every customer comes on record with a sign-up, which
  is the first entry, so an empty history is one."
  [ledger customer-id]
  (or (seq (port/history ledger customer-id))
      (refuse (str "no customer " (pr-str customer-id) " is on record")
              {:kura/refusal :not-found :customer-id customer-id})))

(defn rule-history
  "Every write of a tenant-wide rule, in the order recorded (`port/rule-history`); empty for a
  ledger with none, which is a state, not a missing thing."
  [ledger]
  (vec (port/rule-history ledger)))

(def ^:private later-kinds [:plan-change :plan-change-moved :cancellation :cancellation-withdrawn :discount])
(def ^:private rule-kinds
  "The tenant-wide rules: no customer, they bind every customer of the tenant."
  [:price :tax-rate :policy :rounding :renewal :retries])

(defn missing-scopes
  "The scopes a caller holding `scopes` (strings) lacks for the request on today, as a sorted set,
  empty when it may. The request is a fact to record, :issue for issuing, or :audit or :audit-rules
  for reading a customer's history or the rules', which need \"ledger:audit\" and only it (they show
  other callers' names and values as they stood before a correction); today does not matter to them. Issuing needs
  \"ledger:issue\" and only it (it fixes an amount for good). A tenant-wide rule
  needs \"ledger:rules\" (it changes what every customer owes), a customer's fact
  \"ledger:write\"; either needs \"ledger:backdate\" too for one reaching a day before today, its :from
  or, for a move, its :to. Reads no ledger. With an
  idempotency key, a sign-up's backdate is left out: one already recorded under the key is
  answered as the first time, whatever its first day, so `sign-up!` asks it once it has read
  the key (author, 2026-12-13)."
  ([scopes fact today] (missing-scopes scopes fact today nil))
  ([scopes write ^LocalDate today key]
   (let [{:keys [from to] :as fact} (when (map? write) write)
         backdated (and (not (and key (= :sign-up (:fact fact))))
                        (some #(and (instance? LocalDate %) (.isBefore ^LocalDate % today)) [from to]))
         needs (case write
                 :issue ["ledger:issue"]
                 (:audit :audit-rules) ["ledger:audit"]
                 (cond-> [(if (some #{(:fact fact)} rule-kinds) "ledger:rules" "ledger:write")]
                   backdated (conj "ledger:backdate")))]
     (into (sorted-set) (remove (set scopes)) needs))))

(defn check-scopes!
  "Refuses (:forbidden) a caller holding `scopes` that lacks any of `missing-scopes` for the
  request; the message names today for a write."
  ([scopes write today] (check-scopes! scopes write today nil))
  ([scopes write today key]
   (when-let [missing (seq (missing-scopes scopes write today key))]
     (refuse (str "the caller lacks the scope " (str/join " and " missing)
                  (cond (= :audit write) " to read a customer's history"
                        (= :audit-rules write) " to read the rules' history"
                        (= :issue write) " to issue on "
                        (some #{(:fact write)} rule-kinds) " to record this rule on "
                        :else " to record this fact on ")
                  (when-not (#{:audit :audit-rules} write) today))
             {:kura/refusal :forbidden :missing (set missing)}))))

(defn sign-up!
  "Signs a new customer up as recorded on today, under an id from `new-id` (a function of no
  arguments, such as `new-customer-id` closed over a clock), and returns {:customer-id
  :recorded-on}. `details` is the rest of the sign-up, {:plan :from}: the id and the kind of fact
  are not the caller's to give. With an idempotency key (a string, or nil for none), a sign-up
  already recorded under that key is answered as it was the first time, with its id and date,
  if it sent the same details, and refused as a conflict if it sent others; nothing new is
  recorded either way. A new customer is recorded only for a caller holding the `scopes` it
  needs (`check-scopes!`); one already recorded under the key needs no more than ledger:write."
  [ledger today new-id details key scopes]
  (when (or (not (map? details)) (contains? details :fact) (contains? details :customer))
    (refuse (str "Refused " (show details) ": a sign-up is a map of exactly the keys [:plan :from];"
                 " the customer's id is made here")
            {:kura/refusal :invalid :details details}))
  (let [fact (assoc details :fact :sign-up :customer (new-id))
        recorded {:customer-id (:customer fact) :recorded-on today}]
    (if-not key
      (do (check-scopes! scopes fact today) (record! ledger today [fact]) recorded)
      (do
        (check-shape fact)
        (check-scopes! scopes fact today key)
        (port/alone
         ledger
         (fn []
           ;; what was first recorded under the key: found now, or found by the write, when another
           ;; process recorded it between the question and the write
           (if-let [{:keys [customer] :as first-time}
                    (or (port/sign-up-under ledger key)
                        (do (check-scopes! scopes fact today)
                            (check-against-record ledger today fact)
                            (port/record-sign-up! ledger today fact key details)))]
             (if (= details (:details first-time))
               {:customer-id customer :recorded-on (:recorded-on first-time)}
               (refuse (str "Refused " (show details) ": the idempotency key was used for another sign-up, "
                            (show (:details first-time)) "; send a new key for a new sign-up")
                       {:kura/refusal :conflict :details details}))
             recorded)))))))

(defn check-later!
  "Refuses (:invalid) anything but a later fact about a customer: a plan change, a move of one,
  a cancellation, a withdrawal of one or a discount, a map without :customer, which is given
  apart. Pure."
  [fact]
  (when-not (and (map? fact) (some #{(:fact fact)} later-kinds) (not (contains? fact :customer)))
    (refuse (str "Refused " (show fact) ": a later fact is a map whose :fact is one of " (pr-str later-kinds)
                 ", without :customer")
            {:kura/refusal :invalid :fact fact})))

(defn record-later!
  "Records one later fact about the customer (`check-later!`), as recorded on today. Tenant-wide
  rules and sign-ups are not recorded here."
  [ledger today customer fact]
  (check-later! fact)
  (record! ledger today [(assoc fact :customer customer)]))

(defn check-rule!
  "Refuses (:invalid) anything but a tenant-wide rule: a price, a tax rate, an overpayment
  policy, a rounding rule, a renewal rule or a retry rule. Pure."
  [rule]
  (when-not (and (map? rule) (some #{(:fact rule)} rule-kinds))
    (refuse (str "Refused " (show rule) ": a rule is a map whose :fact is one of " (pr-str rule-kinds))
            {:kura/refusal :invalid :fact rule})))

(defn record-rule!
  "Records one tenant-wide rule (`check-rule!`), as recorded on today. A rule with the natural
  key of one on record corrects it. Customer facts are not recorded here."
  [ledger today rule]
  (check-rule! rule)
  (record! ledger today [rule]))

(def CustomerId
  "A customer id as the service makes it and as HTTP takes it: cus_ and a ULID, 26 characters
  of Crockford's base32, upper case, the first 0 to 7. Every one is also a `Customer`."
  [:re {:error/message "should be cus_ followed by a ULID: 26 characters of 0-9 and A-Z without I, L, O or U, upper case"}
   #"^cus_[0-7][0-9A-HJKMNP-TV-Z]{25}\z"])

(def ^:private crockford "0123456789ABCDEFGHJKMNPQRSTVWXYZ")

(defn new-customer-id
  "A new `CustomerId`: the clock's millisecond in its first 48 bits and 80 bits from `random`."
  [^Clock clock ^Random random]
  (let [bits (.or (.shiftLeft (BigInteger/valueOf (.millis clock)) 80) (BigInteger. 80 random))]
    (apply str "cus_" (for [i (range 25 -1 -1)]
                        (.charAt ^String crockford (.intValue (.and (.shiftRight bits (* 5 i)) (BigInteger/valueOf 31))))))))

(def Tenant
  "A tenant's name: 2 to 32 lowercase letters, digits and hyphens, starting with a letter and not
  ending with a hyphen. It becomes part of a database name, so nothing else reaches storage."
  ;; \z, not $: $ also matches before a final newline
  [:re {:error/message "should be 2 to 32 lowercase letters, digits or hyphens, starting with a letter and not ending with a hyphen"}
   #"^[a-z][a-z0-9-]{0,30}[a-z0-9]\z"])

(def Customer
  "The customer id rule, `port/Customer`, which every fact's :customer follows; here for callers
  that reach only the core, such as the HTTP adapter."
  port/Customer)

(def ^:private tenant? (m/validator Tenant))

(defn- check-tenant [tenant]
  (when-not (tenant? tenant)
    (refuse (str "Refused tenant " (pr-str tenant) ": a tenant's name "
                 (-> Tenant second :error/message))
            {:kura/refusal :invalid :tenant tenant})))

(defn ledger-of
  "The tenant's ledger, or nil when no tenant of that name exists; asking creates nothing.
  Refuses a name that is not a `Tenant` before it reaches storage."
  [tenants tenant]
  (check-tenant tenant)
  (when (contains? (port/tenant-names tenants) tenant) (port/open tenants tenant)))

(defn acting-as
  "The ledger, its writes on record as made by who: over HTTP, the caller the access
  token names. A ledger held by code, as in the tests and the demo, need not act as anyone."
  [ledger who]
  (port/acting-as ledger who))

(defn create-tenant!
  "Creates the tenant with an empty ledger and returns the ledger; for a tenant that exists,
  returns its ledger, losing nothing. Refuses a name that is not a `Tenant`."
  [tenants tenant]
  (check-tenant tenant)
  (port/create! tenants tenant))
