(ns kura.core.collection
  "Collecting what was issued through the payment port (`port/Payments`): the actions of the
  renewal's collection steps (`kura.core.renewal`). An attempt is on record, under its key,
  before the port is asked, and its answer after, so a run stopped between the two finds the
  attempt unanswered and asks again under the same key, which the port answers as the first
  time without charging again. A declined amount is tried again on the days of the tenant's
  retry rule (`port/Fact` :retries) after its first decline, and when the rule's last attempt
  is declined too, the customer is cancelled from the end of its last issued period."
  (:require [kura.core :as core]
            [kura.core.calendar :as calendar]
            [kura.port :as port])
  (:import (java.time LocalDate)))

(defn- rule-on
  "The retry rule in force on the day (the latest whose :from is not after it), or nil."
  [rules ^LocalDate day]
  (last (sort-by :from (remove #(.isAfter ^LocalDate (:from %) day) rules))))

(defn- cancel-from
  "The day after the customer's last issued period: the end of that period, as `calendar/month-end`."
  [ledger customer known today]
  (when-let [last-start (last (sort (port/issued-periods ledger customer today)))]
    (calendar/month-end (calendar/anchor-of known) last-start)))

(defn- cancelled-by?
  "Whether the customer is cancelled from the day or earlier as known now, or a cancellation for a
  failed payment from that day was ever on record, so a withdrawn one is not made again."
  [ledger customer known ^LocalDate day]
  (or (some #(not (.isAfter ^LocalDate (:from %) day)) (:cancellations known))
      (some #(and (= :cancellation (:fact %)) (= :payment-failed (:reason %)) (= day (:from %)))
            (port/history ledger customer))))

(defn- step-for
  "What to do next for one amount due, given its attempts: :new for a first attempt or a retry
  whose day has come, :pending for an attempt not answered, :give-up once the retry rule's last
  attempt is declined, or nil (paid, or a retry not due yet, or declined with no retry rule)."
  [{:keys [attempts]} retry-rules ^LocalDate today]
  (let [declined (filter #(= :declined (:outcome %)) attempts)
        {:keys [days] :as rule} (some->> (first declined) :answered (rule-on retry-rules))]
    (cond (empty? attempts) :new
          (some #(= :paid (:outcome %)) attempts) nil
          (nil? (:outcome (last attempts))) :pending
          (nil? rule) nil
          (< (dec (count declined)) (count days))
          (when-not (.isBefore today (.plusDays ^LocalDate (:answered (first declined)) (nth days (dec (count declined)))))
            :new)
          :else :give-up)))

(defn next-collection
  "The customer's next amount to act on, from `port/collections`: issued as a charge with
  something due on a day the tenant's renewal was on, with :step as `step-for` says, and for
  :pending its attempt under :attempt, for :give-up the day to cancel from under :cancel-from;
  or nil. An amount given up on is passed over once the customer is cancelled by then."
  [ledger customer today]
  (let [{:keys [renewals retries] :as known} (port/knowledge ledger customer today today)]
    (first (for [{:keys [due recorded attempts] :as entry} (port/collections ledger customer)
                 :when (and (pos? due) (core/renewing? renewals recorded))
                 :let [step (step-for entry retries today)
                       day (when (= :give-up step) (cancel-from ledger customer known today))]
                 :when (and step (not (and day (cancelled-by? ledger customer known day))))]
             (assoc entry :step step :attempt (last attempts) :cancel-from day)))))

(def actions
  "The collection's actions, by name, over the renewal's {:ledger :customer :today} with
  :payments (a `port/Payments`, nil for no collection) and :new-key (a function of no
  arguments returning a new key for an attempt)."
  {:next-collection (fn [{:keys [ledger customer today payments] :as ctx}]
                      (if-let [{:keys [step] :as entry} (when payments (next-collection ledger customer today))]
                        [step (assoc ctx :entry entry)]
                        [:none ctx]))
   :record-attempt (fn [{:keys [ledger today new-key] {:keys [id start due] :as entry} :entry :as ctx}]
                     (let [attempt {:key (new-key) :start start :amount due}]
                       (port/record-attempt! ledger today id attempt)
                       [:recorded (assoc ctx :entry (assoc entry :attempt attempt))]))
   :charge (fn [{:keys [customer payments] {{:keys [key amount]} :attempt} :entry :as ctx}]
             (try [:answered (assoc ctx :answer (port/charge! payments key customer amount))]
                  ;; no answer: the attempt stays on record unanswered, for the next run
                  (catch Exception _ [:no-answer ctx])))
   ;; the last retry declined: the customer is cancelled from the end of its last issued period
   :cancel (fn [{:keys [ledger customer today] {:keys [cancel-from]} :entry :as ctx}]
             (core/record! ledger today [{:fact :cancellation :customer customer :from cancel-from :reason :payment-failed}])
             [:cancelled ctx])
   :record-answer (fn [{:keys [ledger today answer] {:keys [id] {:keys [key]} :attempt} :entry :as ctx}]
                    (port/record-attempt! ledger today id (assoc answer :key key))
                    [:recorded ctx])})
