(ns kura.core.renewal
  "Renewal: issuing each customer's next month once it begins, for a tenant whose renewal rule
  says on, and collecting what is due (`kura.core.collection`), as a workflow defined as data
  (`kura.core.workflow`). The workflow's state is the ledger alone: each step reads what the
  ledger holds, so a run stopped anywhere resumes by running again, and running it twice on
  one day issues nothing twice."
  (:require [kura.core :as core]
            [kura.core.calendar :as calendar]
            [kura.core.collection :as collection]
            [kura.core.workflow :as workflow]
            [kura.port :as port])
  (:import (java.time LocalDate)))

(def renewal
  "One customer's renewal: find the next month; issue it when it has begun, then look again, so
  months missed while the service was down are issued in order; a month with nothing to settle,
  as after a cancellation, ends the issuing, with no error. Then collect what is due: each
  attempt is on record before the payment port is asked, so a run stopped after the port
  charged finds it and asks again under its key, which charges nothing more. A port that does
  not answer leaves the attempt for the next run. A declined amount is tried again on the
  retry rule's days; after its last decline, the customer is cancelled."
  {:start :find-next
   :steps {:find-next {:action :next-month :then {:due :issue :not-due :collect-next}}
           :issue {:action :issue :then {:issued :find-next :nothing-to-settle :collect-next}}
           :collect-next {:action :next-collection :then {:none :done :new :record-attempt :pending :charge :give-up :cancel}}
           :cancel {:action :cancel :then {:cancelled :collect-next}}
           :record-attempt {:action :record-attempt :then {:recorded :charge}}
           :charge {:action :charge :then {:answered :record-answer :no-answer :done}}
           :record-answer {:action :record-answer :then {:recorded :collect-next}}}})

(defn next-month
  "The customer's next month to renew as known on today, {:start :end}, or nil: on its anchor's
  schedule (`calendar/month-end`), after the last month issued, or else from its first day of
  service, the first month that has begun by today and whose first day renewal is on for."
  [ledger customer ^LocalDate today]
  (let [issued (sort (port/issued-periods ledger customer today))
        {:keys [changes renewals] :as known} (port/knowledge ledger customer today today)
        anchor (calendar/anchor-of known)
        first-day (if (seq issued)
                    (calendar/month-end anchor (last issued))
                    (first (sort (map :from changes))))]
    (when first-day
      (when-let [start (->> (iterate #(calendar/month-end anchor %) first-day)
                            (take-while #(not (.isAfter ^LocalDate % today)))
                            (filter #(core/renewing? renewals %))
                            first)]
        {:start start :end (calendar/month-end anchor start)}))))

(def actions
  "The renewal's actions, by name, over {:ledger :customer :today}: its own, issuing, and
  `collection/actions`."
  (merge
   collection/actions
   {:next-month (fn [{:keys [ledger customer today] :as ctx}]
                  (if-let [period (next-month ledger customer today)]
                    [:due (assoc ctx :period period)]
                    [:not-due ctx]))
    :issue (fn [{:keys [ledger customer today period] :as ctx}]
             (try (core/issue! ledger today customer period)
                  [:issued ctx]
                  (catch clojure.lang.ExceptionInfo e
                    ;; issue!'s "nothing to issue" for a settled month; any other refusal stands, an
                    ;; overpaid one with no policy included
                    (if (and (= :conflict (:kura/refusal (ex-data e))) (= :none (:action (ex-data e))))
                      [:nothing-to-settle ctx]
                      (throw e)))))}))

(def by
  "Who the renewal's writes are on record as made by."
  "renewal")

(defn renew!
  "Runs the renewal on today for every customer of the ledger, its writes made by `by`, and
  returns one result of `workflow/run` per customer, by id; a customer whose run failed has
  {:error message} instead, and the others still run. opts: :payments and :new-key as in
  `collection/actions` (no collection without :payments); :budget as in `workflow/run`, shared by every
  customer, so a test can stop the whole run before any step."
  ([ledger today] (renew! ledger today {}))
  ([ledger today {:keys [payments new-key budget]}]
   ;; shortcut: reads every customer of a tenant whose renewal is off, as its rule is read with a
   ;; customer's knowledge; a read of the tenant's rules alone when tenants grow large
   (let [ledger (core/acting-as ledger by)]
     (into (sorted-map)
           (for [customer (sort (port/customers ledger today))]
             [customer (try (workflow/run renewal actions {:ledger ledger :customer customer :today today
                                                           :payments payments :new-key new-key}
                                          budget)
                            (catch clojure.lang.ExceptionInfo e {:error (ex-message e)}))])))))
