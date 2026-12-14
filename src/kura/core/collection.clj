(ns kura.core.collection
  "Collecting what was issued through the payment port (`port/Payments`): the actions of the
  renewal's collection steps (`kura.core.renewal`). An attempt is on record, under its key,
  before the port is asked, and its answer after, so a run stopped between the two finds the
  attempt unanswered and asks again under the same key, which the port answers as the first
  time without charging again."
  (:require [kura.core :as core]
            [kura.port :as port]))

(defn next-collection
  "The customer's first amount to collect, from `port/collections`: issued as a charge with
  something due on a day the tenant's renewal was on, and not answered yet; with its unanswered
  attempt under :attempt, or none. A declined attempt is an answer: it is not asked again."
  [ledger customer today]
  (let [renewals (:renewals (port/knowledge ledger customer today today))]
    (first (for [{:keys [due recorded attempts] :as entry} (port/collections ledger customer)
                 :when (and (pos? due) (core/renewing? renewals recorded) (not (some :outcome attempts)))]
             (assoc entry :attempt (last attempts))))))

(def actions
  "The collection's actions, by name, over the renewal's {:ledger :customer :today} with
  :payments (a `port/Payments`, nil for no collection) and :new-key (a function of no
  arguments returning a new key for an attempt)."
  {:next-collection (fn [{:keys [ledger customer today payments] :as ctx}]
                      (if-let [{:keys [attempt] :as entry} (when payments (next-collection ledger customer today))]
                        [(if attempt :pending :new) (assoc ctx :entry entry)]
                        [:none ctx]))
   :record-attempt (fn [{:keys [ledger today new-key] {:keys [id start due] :as entry} :entry :as ctx}]
                     (let [attempt {:key (new-key) :start start :amount due}]
                       (port/record-attempt! ledger today id attempt)
                       [:recorded (assoc ctx :entry (assoc entry :attempt attempt))]))
   :charge (fn [{:keys [customer payments] {{:keys [key amount]} :attempt} :entry :as ctx}]
             (try [:answered (assoc ctx :answer (port/charge! payments key customer amount))]
                  ;; no answer: the attempt stays on record unanswered, for the next run
                  (catch Exception _ [:no-answer ctx])))
   :record-answer (fn [{:keys [ledger today answer] {:keys [id] {:keys [key]} :attempt} :entry :as ctx}]
                    (port/record-attempt! ledger today id (assoc answer :key key))
                    [:recorded ctx])})
