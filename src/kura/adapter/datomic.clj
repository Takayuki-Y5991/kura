(ns kura.adapter.datomic
  "The Ledger port on Datomic, common to both bindings: the schema, the readers, the writes and
  the ledger record. Reaches Datomic only through the `Api` protocol, which
  `kura.adapter.datomic-local` and `kura.adapter.datomic-pro` extend. A ledger is one connection
  to one database; which database is the bindings' business, never a query's."
  (:require [clojure.edn]
            [clojure.set :as set]
            [kura.port :as port])
  (:import (java.time LocalDate ZoneOffset)
           (java.util Date)
           (java.util.concurrent ConcurrentHashMap)
           (java.util.function Function)))

(defprotocol Api
  "The calls where Datomic's client API, used on Datomic Local, and the peer API differ,
  dispatched on the connection or database value. Everything else in this namespace is shared."
  (db-of [conn] "The current database value.")
  (transact-data [conn tx-data] "Transacts tx-data, waiting for the result.")
  (q* [db query args] "Runs the query with db as its first input.")
  (as-of [db t] "The database as of t: a transaction or an instant.")
  (t-of [conn tx] "The t of the transaction tx.")
  (history [db] "The database with every assertion and retraction ever made, each with its transaction."))

(defn- q [query db & args] (q* db query args))

(def schema
  [{:db/ident :customer/id :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   ;; the day of the month the customer's periods follow (1 to 31), recorded with its first issue
   {:db/ident :customer/anchor-day :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}
   {:db/ident :plan-change/customer :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident :plan-change/plan :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}
   {:db/ident :plan-change/effective-from :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}
   {:db/ident :price/plan :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}
   {:db/ident :price/monthly-yen :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}
   {:db/ident :price/effective-from :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}
   ;; :exclusive adds tax on top, :inclusive carves it out. A price without it predates the attribute.
   {:db/ident :price/tax-treatment :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}
   {:db/ident :tax/percent :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}
   {:db/ident :tax/effective-from :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}
   ;; One company-wide rule: mode :half-up :half-even :down :up, tax level :per-line or :per-invoice.
   {:db/ident :rounding/mode :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}
   {:db/ident :rounding/tax-level :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}
   {:db/ident :rounding/effective-from :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}
   ;; One company-wide rule: renewal on or off for months whose first day is on or after the day.
   {:db/ident :renewal/on :db/valueType :db.type/boolean
    :db/cardinality :db.cardinality/one}
   {:db/ident :renewal/effective-from :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}
   ;; One company-wide rule: the days after a payment's first decline to collect it again, an
   ;; edn vector of rising whole days as a string, as one value the rule corrects whole.
   {:db/ident :retries/days :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}
   {:db/ident :retries/effective-from :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}
   ;; A plan's policy for a period that turns out to have been overpaid: :refund or :carry-credit.
   {:db/ident :policy/plan :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}
   {:db/ident :policy/on-overpayment :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}
   {:db/ident :policy/effective-from :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}
   ;; One attempt to collect what an issued entry left due, recorded before the payment port is
   ;; asked, under the key it is asked with; its outcome (:paid or :declined) and the gateway's
   ;; reference are recorded once it answers. The period's first day is kept for the history.
   {:db/ident :collection/key :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :collection/issued :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident :collection/period-start :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}
   {:db/ident :collection/amount :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}
   {:db/ident :collection/outcome :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}
   {:db/ident :collection/reference :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}
   ;; What was actually charged or credited. Kept as issued, never recomputed.
   {:db/ident :issued/customer :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident :issued/period-start :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}
   {:db/ident :issued/subtotal :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}
   {:db/ident :issued/tax :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}
   {:db/ident :issued/total :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}
   ;; How the amount was settled: :charge :refund :carry-credit, and the credit used against it.
   ;; An issued fact without them predates the attributes and made and used no credit.
   {:db/ident :issued/settled-as :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}
   {:db/ident :issued/credit-applied :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}
   ;; What was issued and why: the invoice's lines as computed (values), and references to the facts and rules
   ;; behind them, read back as of the issuing transaction. An issued fact without them predates them.
   {:db/ident :issued/lines :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/many :db/isComponent true}
   {:db/ident :issued-line/plan :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}
   {:db/ident :issued-line/days :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}
   {:db/ident :issued-line/amount :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}
   {:db/ident :issued-line/plan-change :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident :issued-line/price :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident :issued/tax-rate :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident :issued/policy :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one}
   ;; The rounding rule when one was in force; the mode and tax level used are always written,
   ;; because the default rounding has no entity to point at.
   {:db/ident :issued/rounding :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident :issued/rounding-mode :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}
   {:db/ident :issued/tax-level :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}
   ;; The cancellation behind an issued amount, when one decided it.
   {:db/ident :issued/cancellation :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one}
   ;; A customer's cancellation, dated the day it was made: reason :customer-request,
   ;; :policy-violation or :payment-failed, always written. All bill the same way.
   {:db/ident :cancellation/customer :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident :cancellation/effective-from :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}
   {:db/ident :cancellation/reason :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}
   ;; A percentage off a customer's periods whose first day is in [effective-from until): 1 to 100.
   {:db/ident :discount/customer :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident :discount/percent :db/valueType :db.type/long
    :db/cardinality :db.cardinality/one}
   {:db/ident :discount/effective-from :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}
   {:db/ident :discount/until :db/valueType :db.type/instant
    :db/cardinality :db.cardinality/one}
   ;; The discount behind an issued amount, when one applied.
   {:db/ident :issued/discount :db/valueType :db.type/ref
    :db/cardinality :db.cardinality/one}
   ;; The idempotency key a customer was signed up under, if any, unique so that Datomic
   ;; itself refuses a second customer under it, and what that sign-up sent, to compare a retry
   ;; with: `request-string` of its plan and first day. Written once, with the sign-up.
   {:db/ident :customer/sign-up-key :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one :db/unique :db.unique/value}
   {:db/ident :customer/sign-up-request :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}
   ;; Who made a write, on its transaction beside the recorded time, when the ledger that
   ;; wrote acts as someone (`port/acting-as`). A transaction without it was made by no one named.
   {:db/ident :tx/by :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one}])


;; shortcut: calendar dates are stored as UTC midnight, revisit when time zones matter
(defn ->inst [^LocalDate date]
  (Date/from (.toInstant (.atStartOfDay date ZoneOffset/UTC))))

(defn- ->date [^Date inst]
  (.toLocalDate (.atZone (.toInstant inst) ZoneOffset/UTC)))

(defn- latest
  "The time of the last transaction."
  [db]
  ;; shortcut: scans every transaction, cache the latest instant when the ledger grows
  (ffirst (q '[:find (max ?i) :where [_ :db/txInstant ?i]] db)))

(defn transact!
  "Transacts tx-data as recorded on the given date (Datomic's own transaction time), made by
  by, when given, a string kept on the transaction (:tx/by). Refuses a date later than today
  or earlier than the last one recorded, which Datomic cannot take."
  ([conn recorded-on tx-data] (transact! conn recorded-on tx-data nil))
  ([conn ^LocalDate recorded-on tx-data by]
  (let [today (LocalDate/now ZoneOffset/UTC)
        last-on (->date (latest (db-of conn)))]
    (when (.isAfter recorded-on today)
      (throw (ex-info (str "Recorded date " recorded-on " is later than today, " today
                           "; the recorded date is the day of recording, today or earlier")
                      {:recorded-on recorded-on :today today})))
    (when (.isBefore recorded-on last-on)
      (throw (ex-info (str "Recorded date " recorded-on " is earlier than " last-on ", the last date recorded;"
                           " the ledger records in date order, so record it on " last-on " or later")
                      {:recorded-on recorded-on :last-recorded last-on}))))
  (transact-data conn (conj (vec tx-data) (cond-> {:db/id "datomic.tx" :db/txInstant (->inst recorded-on)}
                                             by (assoc :tx/by by))))))

(defn up-to-date!
  "Gives the database the attributes of `schema` it lacks, by transacting the whole schema as
  recorded on the date; asserting an attribute as it is changes nothing. A database that has
  them all is left as it is, with no transaction. Returns the transaction's result, or nil."
  [conn recorded-on]
  (let [has (set (map first (q '[:find ?i :where [_ :db/ident ?i]] (db-of conn))))]
    (when-not (every? (comp has :db/ident) schema)
      (transact! conn recorded-on schema))))

(defn- transact-issued!
  "Records a result of `owed/adjustment` as issued to the customer for the period starting
  on the given date, in one transaction: its amounts, action and credit applied, the lines
  of the invoice it was measured from, and references to the facts and rules behind them; and the
  customer's anchor day."
  [conn recorded-on by customer-id ^LocalDate period-start adjustment anchor-day]
  (let [{:keys [action] {:keys [invoice policy]} :because} adjustment
        {:keys [tax-rate rounding cancellation discount]} (:because invoice)]
    (transact! conn recorded-on
               ;; the same anchor day again asserts nothing, so the first issue's stays
               [{:db/id [:customer/id customer-id] :customer/anchor-day anchor-day}
                (cond-> {:issued/customer [:customer/id customer-id]
                         :issued/period-start (->inst period-start)
                         :issued/subtotal (:subtotal adjustment)
                         :issued/tax (:tax adjustment)
                         :issued/total (:total adjustment)
                         :issued/settled-as action
                         :issued/credit-applied (:credit-applied adjustment)
                         :issued/lines (mapv (fn [{:keys [plan days amount because]}]
                                               {:issued-line/plan plan :issued-line/days days
                                                :issued-line/amount amount
                                                :issued-line/plan-change (-> because :plan-change :id)
                                                :issued-line/price (-> because :price :id)})
                                             (:lines invoice))
                         :issued/tax-rate (:id tax-rate)
                         :issued/rounding-mode (:mode rounding)
                         :issued/tax-level (:tax-level rounding)}
                  policy (assoc :issued/policy (:id policy))
                  cancellation (assoc :issued/cancellation (:id cancellation))
                  discount (assoc :issued/discount (:id discount))
                  (:id rounding) (assoc :issued/rounding (:id rounding)))]
               by)))

(declare in-recording-order)

(defn- collections
  "Every issued entry of the customer that settled as a charge, with what it left due and its
  collection attempts, as the store holds them now: [{:id :start :recorded :due :attempts
  [{:key :amount :outcome :reference}]}], in recording order; :outcome and :reference only
  once answered."
  [conn customer-id]
  (let [db (db-of conn)
        ;; the attempts' order is their keys' transactions', since the keys are random
        attempts (group-by first (q '[:find ?i ?k ?amount ?tx :in $ ?cid
                                      :where [?c :customer/id ?cid] [?i :issued/customer ?c]
                                      [?a :collection/issued ?i] [?a :collection/key ?k ?tx] [?a :collection/amount ?amount]]
                                    db customer-id))
        answers (into {} (map (fn [[k o r inst]] [k {:outcome o :reference r :answered (->date inst)}]))
                      (q '[:find ?k ?o ?r ?inst
                           :where [?a :collection/key ?k] [?a :collection/outcome ?o ?tx] [?a :collection/reference ?r]
                           [?tx :db/txInstant ?inst]]
                         db))
        t (memoize #(t-of conn %))]
    (->> (q '[:find ?i ?start ?total ?applied ?tx ?inst :in $ ?cid
              :where [?c :customer/id ?cid] [?i :issued/customer ?c] [?i :issued/settled-as :charge ?tx]
              [?i :issued/period-start ?start] [?i :issued/total ?total] [?i :issued/credit-applied ?applied]
              [?tx :db/txInstant ?inst]]
            db customer-id)
         (map (fn [[i start total applied tx inst]]
                {:id i :start (->date start) :due (- total applied) :tx tx :recorded (->date inst)
                 :attempts (vec (for [[_ k amount] (sort-by (comp t #(nth % 3)) (attempts i))] (merge {:key k :amount amount} (answers k))))}))
         (in-recording-order conn))))

(defn as-known
  "The database as it was known on the given date: everything recorded on or before it."
  [conn ^LocalDate known-on]
  (let [db (db-of conn)
        ;; the day's last moment: as of an instant, Datomic keeps only the first of the transactions
        ;; stamped with it, and every recording on a date is stamped with that date's midnight
        at (Date. (dec (.getTime (->inst (.plusDays known-on 1)))))]
    ;; Datomic Local rejects as-of a time after the last transaction ("Db not yet available"),
    ;; and nothing later is known anyway, so the current value is the answer.
    (if (pos? (compare at (latest db))) db (as-of db at))))

(defn- stamped
  "Entries read with :txs, the transactions that asserted their values as they stand in db, with
  :recorded, the date of the last of them, and :recorded-by, who made it when it was made by
  someone, instead of :txs. The last is the one with the greatest t: transactions of
  one date all carry its midnight, so among those the log is asked (`t-of`), entity ids being
  opaque."
  [conn db entries]
  (let [txs (distinct (mapcat :txs entries))
        ;; the attribute found by its ident, not named in the clause: a database as known before the
        ;; start that gave it :tx/by (`up-to-date!`) refuses a clause or `get-else` naming it
        by (into {} (q '[:find ?tx ?by :in $ [?tx ...] :where [?a :db/ident :tx/by] [?tx ?a ?by]] db txs))
        stamps (into {} (map (fn [[tx at]] [tx {:at at :by (by tx)}]))
                     (q '[:find ?tx ?at :in $ [?tx ...] :where [?tx :db/txInstant ?at]] db txs))
        last-of (fn [txs]
                  (let [at (:at (stamps (apply max-key #(.getTime ^Date (:at (stamps %))) txs)))
                        ties (distinct (filter #(= at (:at (stamps %))) txs))]
                    (if (next ties) (apply max-key #(t-of conn %) ties) (first ties))))]
    (map (fn [{:keys [txs] :as entry}]
           (let [{:keys [at by]} (stamps (last-of txs))]
             (cond-> (assoc (dissoc entry :txs) :recorded (->date at))
               by (assoc :recorded-by by))))
         entries)))

(defn- anchor-day
  "The customer's recorded anchor day in db, or nil. The attribute is found by its ident, not
  named in the clause: a database as known before the start that gave it one refuses a clause
  naming it (`up-to-date!`)."
  [db customer-id]
  (ffirst (q '[:find ?d :in $ ?cid
               :where [?a :db/ident :customer/anchor-day] [?c :customer/id ?cid] [?c ?a ?d]]
             db customer-id)))

(defn plan-changes
  "Every plan change for a customer in the given database value."
  [conn db customer-id]
  (->> (q '[:find ?e ?plan ?from ?t1 ?t2
            :in $ ?cid
            :where
            [?c :customer/id ?cid]
            [?e :plan-change/customer ?c]
            [?e :plan-change/plan ?plan ?t1]
            [?e :plan-change/effective-from ?from ?t2]]
          db customer-id)
       (map (fn [[e plan from t1 t2]]
              {:id e :plan plan :from (->date from) :txs [t1 t2]}))
       (stamped conn db)))

(defn cancellations
  "Every cancellation for a customer in the given database value."
  [conn db customer-id]
  (->> (q '[:find ?e ?reason ?from ?t1 ?t2
            :in $ ?cid
            :where
            [?c :customer/id ?cid]
            [?e :cancellation/customer ?c]
            [?e :cancellation/reason ?reason ?t1]
            [?e :cancellation/effective-from ?from ?t2]]
          db customer-id)
       (map (fn [[e reason from t1 t2]]
              {:id e :from (->date from) :reason reason :txs [t1 t2]}))
       (stamped conn db)))

(defn discounts
  "Every discount for a customer in the given database value."
  [conn db customer-id]
  (->> (q '[:find ?e ?percent ?from ?until ?t1 ?t2 ?t3
            :in $ ?cid
            :where
            [?c :customer/id ?cid]
            [?e :discount/customer ?c]
            [?e :discount/percent ?percent ?t1]
            [?e :discount/effective-from ?from ?t2]
            [?e :discount/until ?until ?t3]]
          db customer-id)
       (map (fn [[e percent from until t1 t2 t3]]
              {:id e :percent percent :from (->date from) :until (->date until) :txs [t1 t2 t3]}))
       (stamped conn db)))

(defn prices
  "Every price rule in the given database value. :tax-treatment is present only when recorded."
  [conn db]
  (let [treatments (into {} (map (fn [[e treatment t]] [e [treatment t]]))
                         (q '[:find ?e ?treatment ?t
                              :where
                              [?e :price/tax-treatment ?treatment ?t]]
                            db))]
    (->> (q '[:find ?e ?plan ?yen ?from ?t1 ?t2
              :where
              [?e :price/plan ?plan]
              [?e :price/monthly-yen ?yen ?t1]
              [?e :price/effective-from ?from ?t2]]
            db)
         (map (fn [[e plan yen from t1 t2]]
                (let [[treatment t3] (treatments e)]
                  (cond-> {:id e :plan plan :yen yen :from (->date from) :txs (cond-> [t1 t2] t3 (conj t3))}
                    treatment (assoc :tax-treatment treatment)))))
         (stamped conn db))))

(defn tax-rates
  "Every tax-rate rule in the given database value."
  [conn db]
  (->> (q '[:find ?e ?percent ?from ?t1 ?t2
            :where
            [?e :tax/percent ?percent ?t1]
            [?e :tax/effective-from ?from ?t2]]
          db)
       (map (fn [[e percent from t1 t2]]
              {:id e :percent percent :from (->date from) :txs [t1 t2]}))
       (stamped conn db)))

(defn roundings
  "Every rounding rule in the given database value."
  [conn db]
  (->> (q '[:find ?e ?mode ?level ?from ?t1 ?t2 ?t3
            :where
            [?e :rounding/mode ?mode ?t1]
            [?e :rounding/tax-level ?level ?t2]
            [?e :rounding/effective-from ?from ?t3]]
          db)
       (map (fn [[e mode level from t1 t2 t3]]
              {:id e :mode mode :tax-level level :from (->date from) :txs [t1 t2 t3]}))
       (stamped conn db)))

(defn renewals
  "Every renewal rule in the given database value. Its attributes are found by their idents: a
  database as known before the start that gave them refuses a clause naming them (`up-to-date!`)."
  [conn db]
  (->> (q '[:find ?e ?on ?from ?t1 ?t2
            :where
            [?a :db/ident :renewal/on] [?b :db/ident :renewal/effective-from]
            [?e ?a ?on ?t1]
            [?e ?b ?from ?t2]]
          db)
       (map (fn [[e on from t1 t2]] {:id e :on on :from (->date from) :txs [t1 t2]}))
       (stamped conn db)))

(defn retry-rules
  "Every retry rule in the given database value, its days a vector. Its attributes are found by
  their idents, as `renewals`' are."
  [conn db]
  (->> (q '[:find ?e ?days ?from ?t1 ?t2
            :where
            [?a :db/ident :retries/days] [?b :db/ident :retries/effective-from]
            [?e ?a ?days ?t1]
            [?e ?b ?from ?t2]]
          db)
       (map (fn [[e days from t1 t2]] {:id e :days (clojure.edn/read-string days) :from (->date from) :txs [t1 t2]}))
       (stamped conn db)))

(defn policies
  "Every plan policy in the given database value."
  [conn db]
  (->> (q '[:find ?e ?plan ?action ?from ?t1 ?t2
            :where
            [?e :policy/plan ?plan]
            [?e :policy/on-overpayment ?action ?t1]
            [?e :policy/effective-from ?from ?t2]]
          db)
       (map (fn [[e plan action from t1 t2]]
              {:id e :plan plan :on-overpayment action :from (->date from) :txs [t1 t2]}))
       (stamped conn db)))

(defn- as-issued
  "An issued fact's lines and reasons in the shape `owed` produced them, each referenced fact
  and rule as it stood at the issuing transaction tx. Lines are in effective-date order."
  [conn db customer-id tx {:issued/keys [lines tax-rate rounding policy cancellation discount rounding-mode tax-level]}]
  ;; shortcut: runs the readers on the database as of each issued fact and picks by id, so a read
  ;; costs several whole-table queries per fact; pull the referenced entities if reads get slow
  (let [then (as-of db tx)
        pick (fn [rules ref] (some #(when (= (:db/id ref) (:id %)) %) rules))
        changes (plan-changes conn then customer-id)
        rules (prices conn then)]
    {:lines (->> lines
                 (map (fn [{:issued-line/keys [plan days amount plan-change price]}]
                        {:plan plan :days days :amount amount
                         :because {:plan-change (pick changes plan-change) :price (pick rules price)}}))
                 ;; a kept line's plan change starts on its own day, so this is the order issued
                 (sort-by (comp :from :plan-change :because))
                 vec)
     :because (cond-> {:tax-rate (pick (tax-rates conn then) tax-rate)
                       :rounding (if rounding
                                   (pick (roundings conn then) rounding)
                                   {:mode rounding-mode :tax-level tax-level :default true})}
                policy (assoc :policy (pick (policies conn then) policy))
                cancellation (assoc :cancellation (pick (cancellations conn then customer-id) cancellation))
                discount (assoc :discount (pick (discounts conn then customer-id) discount)))}))

(defn issued
  "Everything issued to a customer for the period starting on the given date.
  :settled-as and :credit-applied are present only when recorded; :lines and :because
  (tax rate, rounding, and the policy, cancellation and discount when one decided it) only when issued
  with `issue!`; :recorded-by only when it was made by someone."
  [conn db customer-id ^LocalDate period-start]
  (->> (q '[:find (pull ?e [:db/id :issued/settled-as :issued/credit-applied
                            :issued/tax-rate :issued/rounding :issued/policy :issued/cancellation :issued/discount
                            :issued/rounding-mode :issued/tax-level
                            {:issued/lines [:issued-line/plan :issued-line/days :issued-line/amount
                                            :issued-line/plan-change :issued-line/price]}])
            ?subtotal ?tax ?total ?t
            :in $ ?cid ?start
            :where
            [?c :customer/id ?cid]
            [?e :issued/customer ?c]
            [?e :issued/period-start ?start]
            [?e :issued/subtotal ?subtotal]
            [?e :issued/tax ?tax]
            [?e :issued/total ?total ?t]]
          db customer-id (->inst period-start))
       ;; ?e is read through the pull: Datomic Local fails a :find naming ?e both bare and in a pull
       (map (fn [[fact subtotal tax total tx]]
              (cond-> (merge {:subtotal subtotal :tax tax :total total :txs [tx] :tx tx}
                             (set/rename-keys (select-keys fact [:db/id :issued/settled-as :issued/credit-applied])
                                              {:db/id :id :issued/settled-as :settled-as
                                               :issued/credit-applied :credit-applied}))
                (:issued/rounding-mode fact) (merge (as-issued conn db customer-id tx fact)))))
       (stamped conn db)))

(defn credits
  "A customer's credit entries from every period: :made by an issued fact settled as
  :carry-credit (its total, negated), :used by an issued fact's credit applied."
  [conn db customer-id]
  (->> (q '[:find (pull ?e [:db/id :issued/settled-as :issued/credit-applied]) ?start ?total ?t
            :in $ ?cid
            :where
            [?c :customer/id ?cid]
            [?e :issued/customer ?c]
            [?e :issued/period-start ?start]
            [?e :issued/total ?total ?t]]
          db customer-id)
       (mapcat (fn [[{:keys [db/id issued/settled-as issued/credit-applied]} start total tx]]
                 (let [entry {:id id :period-start (->date start) :txs [tx] :tx tx}]
                   (cond-> []
                     (= :carry-credit settled-as) (conj (assoc entry :kind :made :amount (- total)))
                     (pos? (or credit-applied 0)) (conj (assoc entry :kind :used :amount credit-applied))))))
       (stamped conn db)))

(defn- in-recording-order
  "Entries read with the :tx that recorded them, in recording order and the same day's in
  transaction order, without :tx. A query's order is not fixed. Datomic promises that each
  transaction's t is greater than any before it; entity ids, the transaction's included, are
  opaque (https://docs.datomic.com/glossary.html#t)."
  [conn entries]
  (map #(dissoc % :tx) (sort-by (juxt :recorded #(t-of conn (:tx %))) entries)))

(def ^:private told
  "The attributes a history tells, as the keys of the fact they belong to; the entity's kind is the
  attribute's namespace (`kind-of`). References (customer, lines, rules) are not told."
  {:plan-change/plan :plan :plan-change/effective-from :from
   :cancellation/reason :reason :cancellation/effective-from :from
   :discount/percent :percent :discount/effective-from :from :discount/until :until
   :issued/period-start :start :issued/subtotal :subtotal :issued/tax :tax :issued/total :total
   :issued/settled-as :settled-as :issued/credit-applied :credit-applied
   :price/plan :plan :price/monthly-yen :yen :price/tax-treatment :tax-treatment :price/effective-from :from
   :tax/percent :percent :tax/effective-from :from
   :policy/plan :plan :policy/on-overpayment :on-overpayment :policy/effective-from :from
   :rounding/mode :mode :rounding/tax-level :tax-level :rounding/effective-from :from
   :renewal/on :on :renewal/effective-from :from
   :retries/days :days :retries/effective-from :from
   :collection/period-start :start :collection/amount :amount :collection/key :key
   :collection/outcome :outcome :collection/reference :reference})

(defn- kind-of [attr] (let [kind (keyword (namespace attr))] (get {:tax :tax-rate} kind kind)))

;; a list is one transaction, and its order is not stored: its facts come by kind, then by the day
;; each names, then by plan
(def ^:private kind-rank
  {:sign-up 0 :plan-change 0 :plan-change-moved 0 :cancellation 1 :cancellation-withdrawn 1 :discount 2 :issued 3
   :collection 4 :collected 4
   :price 0 :tax-rate 1 :policy 2 :rounding 3 :renewal 4 :retries 5})

(defn- told-by
  "What one write did to one entity, whose told values were `before` and are `after`, as entries
  in the words of `port/Fact`: the fact as it would be sent, and under :before the fact as it
  stood when the write changed one on record."
  [before after {:keys [kind sign-up?]}]
  (cond
    (empty? before) [(assoc after :fact (if (and (= :plan-change kind) sign-up?) :sign-up kind))]
    ;; a collection attempt's second write is its answer, a fact of its own
    (= :collection kind) [(assoc (select-keys after [:start :key :outcome :reference]) :fact :collected)]
    ;; every value retracted: only a withdrawal does that
    (empty? after) [{:fact :cancellation-withdrawn :from (:from before) :before before}]
    ;; a natural key holds its day, so only a move changes one
    :else (cond-> []
            (not= (:from before) (:from after))
            (conj {:fact :plan-change-moved :from (:from before) :to (:from after) :before before})
            (not= (dissoc before :from) (dissoc after :from))
            (conj (assoc after :fact kind :before before)))))

(defn- told-history
  "The writes in datoms, [entity attribute value tx added?] read from the store's history, as
  `told-by` entries, oldest first, each with :recorded and, when made by someone, :recorded-by.
  signed-up holds the transactions whose plan change is a sign-up."
  [conn db datoms signed-up]
  (let [writes (for [[[e tx] ds] (group-by (juxt first #(nth % 3)) (filter (comp told second) datoms))
                     :let [values (fn [added?] (into {} (for [[_ a v _ op] ds :when (= added? op)]
                                                          [(told a) (cond (instance? Date v) (->date v)
                                                                          (= :retries/days a) (clojure.edn/read-string v)
                                                                          :else v)])))]]
                 {:e e :tx tx :txs [tx] :kind (kind-of (second (first ds)))
                  :added (values true) :retracted (values false) :sign-up? (contains? signed-up tx)})
        ;; one t per transaction: sort-by would ask for it at every comparison, a log read each on Local
        t (memoize #(t-of conn %))]
    (->> (sort-by (juxt :recorded (comp t :tx)) (stamped conn db writes))
         ;; each entity's values folded through its writes, in recording order
         (reduce (fn [[state entries] {:keys [e tx added retracted recorded recorded-by] :as w}]
                   (let [before (get state e)
                         after (merge (apply dissoc before (keys retracted)) added)]
                     [(assoc state e after)
                      (into entries (map #(cond-> (assoc % :recorded recorded :tx tx) recorded-by (assoc :recorded-by recorded-by)))
                            (told-by before after w))]))
                 [{} []])
         second
         (sort-by (juxt :recorded (comp t :tx) (comp kind-rank :fact) :from :plan))
         (map #(dissoc % :tx)))))

(defn customer-history
  "Every write about the customer as `told-history` entries. Read from the store's history through
  the entities that ever named the customer, so another customer's facts and the rules never come in."
  [conn customer-id]
  (let [db (db-of conn)
        h (history db)]
    (told-history conn db
                  (q '[:find ?e ?attr ?v ?tx ?added
                       :in $ ?cid
                       :where [?c :customer/id ?cid]
                       (or-join [?e ?c]
                                [?e :plan-change/customer ?c] [?e :cancellation/customer ?c]
                                [?e :discount/customer ?c] [?e :issued/customer ?c]
                                (and [?e :collection/issued ?i] [?i :issued/customer ?c]))
                       [?e ?a ?v ?tx ?added]
                       [?a :db/ident ?attr]]
                     h customer-id)
                  ;; the transaction that brought the customer on record: its plan change is the sign-up
                  (set (map first (q '[:find ?tx :in $ ?cid :where [?c :customer/id ?cid ?tx true]] h customer-id))))))

(defn rule-history
  "Every write of a rule (price, tax rate, policy, rounding, renewal) as `told-history` entries. Read through
  the entities that ever held a rule's day, which no customer's fact holds."
  [conn]
  (let [db (db-of conn)]
    (told-history conn db
                  (q '[:find ?e ?attr ?v ?tx ?added
                       :where (or [?e :price/effective-from] [?e :tax/effective-from]
                                  [?e :policy/effective-from] [?e :rounding/effective-from]
                                  [?e :renewal/effective-from] [?e :retries/effective-from])
                       [?e ?a ?v ?tx ?added]
                       [?a :db/ident ?attr]]
                     (history db))
                  #{})))

(defn- entity
  "m as the entity on record that matches the where clauses on ?e, or else as a new one named
  by key, so the same key twice in one list is one entity."
  [db key where m]
  (assoc m :db/id (or (ffirst (q {:find '[?e] :where where} db)) (pr-str key))))

(defn- tx-data
  "One fact of the shape `port/Fact` as transaction data. A fact whose natural key is on
  record updates that entity: Datomic keeps the old values, so a correction adds history. A
  withdrawal retracts the cancellation's datoms, which history keeps too."
  [db {:keys [fact customer plan from] :as f}]
  (let [from (some-> from ->inst)
        c (str "customer " customer)
        of-customer (fn [kind] [['?c :customer/id customer] ['?e (keyword kind "customer") '?c]
                                ['?e (keyword kind "effective-from") from]])]
    (case fact
      (:sign-up :plan-change)
      [{:db/id c :customer/id customer}
       (entity db [:plan-change customer from] (of-customer "plan-change")
               {:plan-change/customer c :plan-change/plan plan :plan-change/effective-from from})]
      :plan-change-moved
      [[:db/add (ffirst (q {:find '[?e] :where (of-customer "plan-change")} db))
        :plan-change/effective-from (->inst (:to f))]]
      :cancellation
      [{:db/id c :customer/id customer}
       (entity db [:cancellation customer from] (of-customer "cancellation")
               {:cancellation/customer c :cancellation/reason (:reason f) :cancellation/effective-from from})]
      ;; its own datoms, the reason as it stands now: as of a day before, the cancellation is still
      ;; there. Not :db/retractEntity, which would also retract the :issued/cancellation naming it
      :cancellation-withdrawn
      (let [[e cid reason] (first (q {:find '[?e ?c ?reason]
                                      :where (conj (of-customer "cancellation") '[?e :cancellation/reason ?reason])} db))]
        [[:db/retract e :cancellation/customer cid]
         [:db/retract e :cancellation/effective-from from]
         [:db/retract e :cancellation/reason reason]])
      :discount
      [{:db/id c :customer/id customer}
       (entity db [:discount customer from] (of-customer "discount")
               {:discount/customer c :discount/percent (:percent f) :discount/effective-from from
                :discount/until (->inst (:until f))})]
      :price
      [(entity db [:price plan from] [['?e :price/plan plan] ['?e :price/effective-from from]]
               {:price/plan plan :price/monthly-yen (:yen f) :price/tax-treatment (:tax-treatment f)
                :price/effective-from from})]
      :policy
      [(entity db [:policy plan from] [['?e :policy/plan plan] ['?e :policy/effective-from from]]
               {:policy/plan plan :policy/on-overpayment (:on-overpayment f) :policy/effective-from from})]
      :tax-rate
      [(entity db [:tax-rate from] [['?e :tax/effective-from from]]
               {:tax/percent (:percent f) :tax/effective-from from})]
      :rounding
      [(entity db [:rounding from] [['?e :rounding/effective-from from]]
               {:rounding/mode (:mode f) :rounding/tax-level (:tax-level f) :rounding/effective-from from})]
      :retries
      [(entity db [:retries from] [['?e :retries/effective-from from]]
               {:retries/days (pr-str (vec (:days f))) :retries/effective-from from})]
      :renewal
      [(entity db [:renewal from] [['?e :renewal/effective-from from]]
               {:renewal/on (:on f) :renewal/effective-from from})])))

;; shortcut: one lock per connection inside this process, so one Kura process per store; a second
;; process slips between a check and its write. The upgrade: a transaction function that refuses a
;; stale basis (the check's t), which holds across processes but needs Kura's code on the Pro transactor
(defonce ^:private locks (ConcurrentHashMap.))
(defn- lock-of [conn] (.computeIfAbsent ^ConcurrentHashMap locks conn (reify Function (apply [_ _] (Object.)))))

(defn- request-string
  "What a sign-up sent, plan and first day, as stored: an edn vector of two strings, so any plan
  name reads back as the same keyword."
  [{:keys [plan from]}]
  (pr-str [(subs (str plan) 1) (str from)]))

(defn- request-of [s]
  (let [[plan from] (clojure.edn/read-string s)] {:plan (keyword plan) :from (LocalDate/parse from)}))

(defn- sign-up-under
  "What was first recorded under the key, in the database as it is now: {:customer :details
  :recorded-on}, or nil."
  [conn k]
  (when-let [[id request inst] (first (q '[:find ?id ?request ?inst :in $ ?k
                                           :where [?c :customer/sign-up-key ?k ?tx] [?c :customer/id ?id]
                                           [?c :customer/sign-up-request ?request] [?tx :db/txInstant ?inst]]
                                         (db-of conn) k))]
    {:customer id :details (request-of request) :recorded-on (->date inst)}))

;; by: who its writes are made by (`port/acting-as`), or nil for no one
(defrecord DatomicLedger [conn by]
  port/Ledger
  (knowledge [_ customer-id period-start known-on]
    (let [db (as-known conn known-on)]
      {:changes (plan-changes conn db customer-id) :prices (prices conn db) :tax-rates (tax-rates conn db)
       :roundings (roundings conn db) :renewals (renewals conn db) :retries (retry-rules conn db) :cancellations (cancellations conn db customer-id)
       :policies (policies conn db) :discounts (discounts conn db customer-id)
       :issued (in-recording-order conn (issued conn db customer-id period-start))
       :anchor-day (anchor-day db customer-id)
       :credits (in-recording-order conn (credits conn db customer-id))}))
  (record! [_ recorded-on facts]
    (let [db (db-of conn)]
      (transact! conn recorded-on (mapcat #(tx-data db %) facts) by)
      nil))
  (record-issued! [_ recorded-on customer-id period-start adjustment anchor-day]
    (transact-issued! conn recorded-on by customer-id period-start adjustment anchor-day)
    nil)
  (issued-periods [_ customer-id known-on]
    (set (map (comp ->date first)
              (q '[:find ?start :in $ ?cid
                   :where [?c :customer/id ?cid] [?e :issued/customer ?c] [?e :issued/period-start ?start]]
                 (as-known conn known-on) customer-id))))
  (customers [_ known-on]
    (set (map first (q '[:find ?id :where [_ :customer/id ?id]] (as-known conn known-on)))))
  (collections [_ customer-id] (collections conn customer-id))
  (record-attempt! [_ recorded-on issued-id {:keys [key start amount outcome reference]}]
    (transact! conn recorded-on [(cond-> {:collection/key key}
                                   amount (assoc :collection/issued issued-id :collection/period-start (->inst start)
                                                 :collection/amount amount)
                                   outcome (assoc :collection/outcome outcome :collection/reference reference))]
               by)
    nil)
  (history [_ customer-id] (customer-history conn customer-id))
  (rule-history [_] (rule-history conn))
  ;; both bindings hand out one connection per database (Local's client and Pro's peer cache it),
  ;; so every ledger of one database in this process shares the lock
  (alone [_ f] (locking (lock-of conn) (f)))
  (sign-up-under [_ k] (sign-up-under conn k))
  (record-sign-up! [_ recorded-on {:keys [customer] :as fact} k details]
    (try (transact! conn recorded-on (conj (vec (tx-data (db-of conn) fact))
                                           {:db/id (str "customer " customer) :customer/sign-up-key k
                                            :customer/sign-up-request (request-string details)})
                  by)
         nil
         ;; Datomic refuses a second customer under the key, as when another process recorded it
         ;; first: what that one recorded is the answer, and the caller goes on as for a retry.
         ;; shortcut: tried with two writers in one process only; a Pro peer in another process might
         ;; not see the winner yet when it reads again, and the refusal would be a 500: sync first then
         (catch Exception e (or (sign-up-under conn k) (throw e)))))
  ;; the same connection, so the same lock (`alone`), whoever the ledger acts as
  (acting-as [this who] (assoc this :by who)))
