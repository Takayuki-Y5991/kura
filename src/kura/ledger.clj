(ns kura.ledger
  "Reads and writes billing facts in Datomic. The only namespace that touches storage."
  (:require [clojure.set :as set]
            [datomic.client.api :as d])
  (:import (java.time LocalDate ZoneOffset)
           (java.util Date)))

(def schema
  [{:db/ident :customer/id :db/valueType :db.type/string
    :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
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
   ;; A plan's policy for a period that turns out to have been overpaid: :refund or :carry-credit.
   {:db/ident :policy/plan :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}
   {:db/ident :policy/on-overpayment :db/valueType :db.type/keyword
    :db/cardinality :db.cardinality/one}
   {:db/ident :policy/effective-from :db/valueType :db.type/instant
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
    :db/cardinality :db.cardinality/one}])

;; shortcut: calendar dates are stored as UTC midnight, revisit when time zones matter
(defn ->inst [^LocalDate date]
  (Date/from (.toInstant (.atStartOfDay date ZoneOffset/UTC))))

(defn- ->date [^Date inst]
  (.toLocalDate (.atZone (.toInstant inst) ZoneOffset/UTC)))

(defn record!
  "Transacts tx-data as recorded on the given date (Datomic's own transaction time)."
  [conn recorded-on tx-data]
  (d/transact conn {:tx-data (conj (vec tx-data)
                                   {:db/id "datomic.tx" :db/txInstant (->inst recorded-on)})}))

(defn as-known
  "The database as it was known on the given date."
  [conn known-on]
  (let [db (d/db conn)
        at (->inst known-on)
        latest (ffirst (d/q '[:find (max ?i) :where [_ :db/txInstant ?i]] db))]
    ;; Datomic Local rejects as-of a time after the last transaction ("Db not yet available"),
    ;; and nothing later is known anyway, so the current value is the answer.
    ;; shortcut: scans every transaction, cache the latest instant when the ledger grows
    (if (pos? (compare at latest)) db (d/as-of db at))))

(defn- recorded
  "The date an entity last changed, from the transaction times of its attributes."
  [& insts]
  (->date (last (sort insts))))

(defn plan-changes
  "Every plan change for a customer in the given database value."
  [db customer-id]
  (->> (d/q '[:find ?e ?plan ?from ?w1 ?w2
              :in $ ?cid
              :where
              [?c :customer/id ?cid]
              [?e :plan-change/customer ?c]
              [?e :plan-change/plan ?plan ?t1]
              [?e :plan-change/effective-from ?from ?t2]
              [?t1 :db/txInstant ?w1]
              [?t2 :db/txInstant ?w2]]
            db customer-id)
       (map (fn [[e plan from w1 w2]]
              {:id e :plan plan :from (->date from) :recorded (recorded w1 w2)}))))

(defn prices
  "Every price rule in the given database value. :tax-treatment is present only when recorded."
  [db]
  (let [treatments (into {} (map (fn [[e treatment w]] [e [treatment w]]))
                         (d/q '[:find ?e ?treatment ?w
                                :where
                                [?e :price/tax-treatment ?treatment ?t]
                                [?t :db/txInstant ?w]]
                              db))]
    (->> (d/q '[:find ?e ?plan ?yen ?from ?w1 ?w2
                :where
                [?e :price/plan ?plan]
                [?e :price/monthly-yen ?yen ?t1]
                [?e :price/effective-from ?from ?t2]
                [?t1 :db/txInstant ?w1]
                [?t2 :db/txInstant ?w2]]
              db)
         (map (fn [[e plan yen from w1 w2]]
                (let [[treatment w3] (treatments e)]
                  (cond-> {:id e :plan plan :yen yen :from (->date from)
                           :recorded (recorded w1 w2 (or w3 w1))}
                    treatment (assoc :tax-treatment treatment))))))))

(defn tax-rates
  "Every tax-rate rule in the given database value."
  [db]
  (->> (d/q '[:find ?e ?percent ?from ?w1 ?w2
              :where
              [?e :tax/percent ?percent ?t1]
              [?e :tax/effective-from ?from ?t2]
              [?t1 :db/txInstant ?w1]
              [?t2 :db/txInstant ?w2]]
            db)
       (map (fn [[e percent from w1 w2]]
              {:id e :percent percent :from (->date from) :recorded (recorded w1 w2)}))))

(defn roundings
  "Every rounding rule in the given database value."
  [db]
  (->> (d/q '[:find ?e ?mode ?level ?from ?w1 ?w2 ?w3
              :where
              [?e :rounding/mode ?mode ?t1]
              [?e :rounding/tax-level ?level ?t2]
              [?e :rounding/effective-from ?from ?t3]
              [?t1 :db/txInstant ?w1]
              [?t2 :db/txInstant ?w2]
              [?t3 :db/txInstant ?w3]]
            db)
       (map (fn [[e mode level from w1 w2 w3]]
              {:id e :mode mode :tax-level level :from (->date from)
               :recorded (recorded w1 w2 w3)}))))

(defn policies
  "Every plan policy in the given database value."
  [db]
  (->> (d/q '[:find ?e ?plan ?action ?from ?w1 ?w2
              :where
              [?e :policy/plan ?plan]
              [?e :policy/on-overpayment ?action ?t1]
              [?e :policy/effective-from ?from ?t2]
              [?t1 :db/txInstant ?w1]
              [?t2 :db/txInstant ?w2]]
            db)
       (map (fn [[e plan action from w1 w2]]
              {:id e :plan plan :on-overpayment action :from (->date from)
               :recorded (recorded w1 w2)}))))

(defn issued
  "Everything issued to a customer for the period starting on the given date.
  :settled-as and :credit-applied are present only when recorded."
  [db customer-id ^LocalDate period-start]
  (->> (d/q '[:find (pull ?e [:db/id :issued/settled-as :issued/credit-applied]) ?subtotal ?tax ?total ?when
              :in $ ?cid ?start
              :where
              [?c :customer/id ?cid]
              [?e :issued/customer ?c]
              [?e :issued/period-start ?start]
              [?e :issued/subtotal ?subtotal]
              [?e :issued/tax ?tax]
              [?e :issued/total ?total ?t]
              [?t :db/txInstant ?when]]
            db customer-id (->inst period-start))
       ;; ?e is read through the pull: Datomic Local fails a :find naming ?e both bare and in a pull
       (map (fn [[fact subtotal tax total at]]
              (merge {:subtotal subtotal :tax tax :total total :recorded (->date at)}
                     (set/rename-keys fact {:db/id :id :issued/settled-as :settled-as
                                            :issued/credit-applied :credit-applied}))))))

(defn credits
  "A customer's credit entries from every period: :made by an issued fact settled as
  :carry-credit (its total, negated), :used by an issued fact's credit applied."
  [db customer-id]
  (->> (d/q '[:find (pull ?e [:db/id :issued/settled-as :issued/credit-applied]) ?start ?total ?when
              :in $ ?cid
              :where
              [?c :customer/id ?cid]
              [?e :issued/customer ?c]
              [?e :issued/period-start ?start]
              [?e :issued/total ?total ?t]
              [?t :db/txInstant ?when]]
            db customer-id)
       (mapcat (fn [[{:keys [db/id issued/settled-as issued/credit-applied]} start total at]]
                 (let [entry {:id id :period-start (->date start) :recorded (->date at)}]
                   (cond-> []
                     (= :carry-credit settled-as) (conj (assoc entry :kind :made :amount (- total)))
                     (pos? (or credit-applied 0)) (conj (assoc entry :kind :used :amount credit-applied))))))))
