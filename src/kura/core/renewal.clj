(ns kura.core.renewal
  "Renewal: issuing each customer's next month once it begins, for a tenant whose renewal rule
  says on, as a workflow defined as data (`kura.core.workflow`). The workflow's state is the
  ledger alone: each step reads what the ledger holds, so a run stopped anywhere resumes by
  running again, and running it twice on one day issues nothing twice."
  (:require [kura.core :as core]
            [kura.core.workflow :as workflow]
            [kura.port :as port])
  (:import (java.time LocalDate)))

(def renewal
  "One customer's renewal: find the next month; issue it when it has begun, then look again, so
  months missed while the service was down are issued in order. A month with nothing to settle,
  as after a cancellation, ends the run, with no error."
  {:start :find-next
   :steps {:find-next {:action :next-month :then {:due :issue :not-due :done}}
           :issue {:action :issue :then {:issued :find-next :nothing-to-settle :done}}}})

(defn- renewing?
  "Whether the renewal rule in force on the day (the latest whose :from is not after it) says on.
  No rule is off."
  [renewals ^LocalDate day]
  (:on (last (sort-by :from (remove #(.isAfter ^LocalDate (:from %) day) renewals)))))

(defn next-month
  "The customer's next month to renew as known on today, {:start :end}, or nil: on its anchor's
  schedule (`core/month-end`), after the last month issued, or else from its first day of
  service, the first month that has begun by today and whose first day renewal is on for."
  [ledger customer ^LocalDate today]
  (let [issued (sort (port/issued-periods ledger customer today))
        {:keys [changes renewals] :as known} (port/knowledge ledger customer today today)
        anchor (core/anchor-of known)
        first-day (if (seq issued)
                    (core/month-end anchor (last issued))
                    (first (sort (map :from changes))))]
    (when first-day
      (when-let [start (->> (iterate #(core/month-end anchor %) first-day)
                            (take-while #(not (.isAfter ^LocalDate % today)))
                            (filter #(renewing? renewals %))
                            first)]
        {:start start :end (core/month-end anchor start)}))))

(def actions
  "The renewal's actions, by name, over {:ledger :customer :today}."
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
                     (throw e)))))})

(def by
  "Who the renewal's writes are on record as made by."
  "renewal")

(defn renew!
  "Runs the renewal on today for every customer of the ledger, its writes made by `by`, and
  returns one result of `workflow/run` per customer, by id; a customer whose run failed has
  {:error message} instead, and the others still run. budget as in `workflow/run`, shared by
  every customer, so a test can stop the whole run before any step."
  ([ledger today] (renew! ledger today nil))
  ([ledger today budget]
   ;; shortcut: reads every customer of a tenant whose renewal is off, as its rule is read with a
   ;; customer's knowledge; a read of the tenant's rules alone when tenants grow large
   (let [ledger (core/acting-as ledger by)]
     (into (sorted-map)
           (for [customer (sort (port/customers ledger today))]
             [customer (try (workflow/run renewal actions {:ledger ledger :customer customer :today today} budget)
                            (catch clojure.lang.ExceptionInfo e {:error (ex-message e)}))])))))
