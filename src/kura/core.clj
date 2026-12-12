(ns kura.core
  "The use cases: ask what is owed as known on a date and whether a customer is on record,
  record facts, issue an adjustment; create a tenant and find its ledger; say whether a caller
  may read a tenant.
  Storage is reached only through `kura.port`."
  (:require [clojure.walk :as walk]
            [kura.core.owed :as owed]
            [kura.port :as port]
            [malli.core :as m]
            [malli.error :as me])
  (:import (java.time LocalDate)))

(defn owed-as-known
  "What is left to settle for the customer's period {:start :end}, as known on the date: the
  result of `owed/adjustment`, with the invoice and the reasons under :because."
  [ledger customer-id {:keys [start end]} known-on]
  (let [known (port/knowledge ledger customer-id start known-on)]
    (owed/adjustment (assoc known :start start :invoice (owed/invoice (assoc known :start start :end end))))))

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

(defn- refuse [message data] (throw (ex-info message data)))
(defn- show [x] (pr-str (walk/postwalk #(if (instance? LocalDate %) (symbol (str %)) %) x)))

(defn- check-shape [fact]
  (when-let [explained (m/explain fact-schema fact)]
    (let [kind (when (map? fact) (:fact fact))]
      (if-let [ks (kinds kind)]
        (refuse (str "Refused " (show fact) ": " (pr-str (me/humanize explained))
                     "; a " kind " fact has exactly the keys " (pr-str ks))
                {:fact fact :errors (me/humanize explained)})
        (refuse (str "Unknown fact " (pr-str kind) " in " (show fact) "; a fact is a map whose :fact is one of "
                     (pr-str (keys kinds)))
                {:fact fact})))))

(defn- check-against-record
  "Refuses a fact that contradicts what is on record: a sign-up on a day the customer already
  has a plan change, a plan change or cancellation for a customer not on record, a move of a
  plan change that is not on record or onto a day already taken, a cancellation dated on
  or before the first day of a period already issued, which would empty that period, and a
  discount that ends on or before its first day or would change the discount of an issued period."
  [ledger recorded-on {:keys [fact customer from to] :as f}]
  (when customer
    (let [known (port/knowledge ledger customer from recorded-on)
          starts (set (map :from (:changes known)))]
      (case fact
        :sign-up (when (starts from)
                   (refuse (str "Refused " (show f) ": " customer " already has a plan change from " from
                                "; to correct its plan, record a :plan-change with that date")
                           {:fact f}))
        (:plan-change :cancellation :discount) (when (empty? starts)
                                                 (refuse (str "Refused " (show f) ": no customer " (pr-str customer)
                                                              " is on record; record a :sign-up first")
                                                         {:fact f}))
        :plan-change-moved (cond
                             (not (starts from))
                             (refuse (str "Refused " (show f) ": " customer " has no plan change from " from
                                          " to move; its plan changes start on " (show (sort starts)))
                                     {:fact f})
                             (starts to)
                             (refuse (str "Refused " (show f) ": " customer " already has a plan change from " to
                                          "; move it to a day with none")
                                     {:fact f}))
        nil)
      (when (= :cancellation fact)
        (when-let [issued (seq (sort (remove #(.isBefore ^LocalDate % from)
                                             (port/issued-periods ledger customer recorded-on))))]
          ;; shortcut: refuses even when a later sign-up keeps that period whole; compare the
          ;; period's invoice with and without the cancellation if that case is wanted
          (refuse (str "Refused " (show f) ": periods from " (show issued) " are already issued to " customer
                       ", and a cancellation dated on or before a period's first day would empty it;"
                       " a cancellation is dated after the first day of the last issued period")
                  {:fact f :issued issued})))
      (when (= :discount fact)
        (when-not (.isAfter ^LocalDate (:until f) from)
          (refuse (str "Refused " (show f) ": :until " (:until f) " is not after :from " from
                       "; :until is the first day no longer covered")
                  {:fact f}))
        ;; a new discount, or a correction of the one with the same first day
        (let [after (conj (remove #(= from (:from %)) (:discounts known)) (select-keys f [:percent :from :until]))
              applying #(select-keys (owed/discount-on % %2) [:from :percent])]
          (when-let [changed (seq (sort (filter #(not= (applying (:discounts known) %) (applying after %))
                                                (port/issued-periods ledger customer recorded-on))))]
            (refuse (str "Refused " (show f) ": it would change the discount of periods from " (show changed)
                         ", already issued to " customer "; a discount is given only for periods not yet issued")
                    {:fact f :issued changed})))))))

(defn record!
  "Validates facts and stores them as recorded on the date, all or nothing. A fact whose
  natural key is on record corrects it (see `port/Fact`)."
  [ledger recorded-on facts]
  (run! check-shape facts)
  ;; shortcut: each fact is checked against what was recorded before this list, not against
  ;; earlier facts in it; check in order if a caller needs, say, a sign-up and a move in one list
  (run! #(check-against-record ledger recorded-on %) facts)
  ;; shortcut: the checks run before the transaction, so a second writer could slip in between;
  ;; move them into the transaction when stage 2 has more than one writer
  (port/record! ledger recorded-on facts))

(defn issue!
  "Computes the customer's adjustment for the period {:start :end} as known on recorded-on,
  stores it as issued on that date and returns it, in one step, so a stale adjustment cannot
  be issued. Refuses an adjustment with nothing to settle, except a period with lines and
  nothing issued yet, such as a free one: that is issued as a record of zero."
  [ledger recorded-on customer-id {:keys [start] :as period}]
  (let [{:keys [action] {:keys [invoice issued]} :because :as adjustment}
        (owed-as-known ledger customer-id period recorded-on)]
    (when (and (contains? #{:none nil} action)
               (not (and (= :none action) (seq (:lines invoice)) (empty? issued))))
      (refuse (str "Nothing to issue: " customer-id "'s period from " start
                   (if action
                     (str " is settled as known on " recorded-on)
                     " is overpaid, but no overpayment policy is in force for its plan; record a :policy first"))
              {:customer-id customer-id :period-start start :action action}))
    ;; shortcut: as in record!, a second writer between asking and storing goes unseen
    (port/record-issued! ledger recorded-on customer-id start adjustment)
    adjustment))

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
            {:tenant tenant})))

(defn may-read?
  "Whether a caller whose checked credential names the tenant `caller` may read the ledger of
  `tenant`: its own and no other. One credential, one tenant, read only; roles come with writes."
  [caller tenant]
  (= caller tenant))

(defn ledger-of
  "The tenant's ledger, or nil when no tenant of that name exists; asking creates nothing.
  Refuses a name that is not a `Tenant` before it reaches storage."
  [tenants tenant]
  (check-tenant tenant)
  (when (contains? (port/tenant-names tenants) tenant) (port/open tenants tenant)))

(defn create-tenant!
  "Creates the tenant with an empty ledger and returns the ledger; for a tenant that exists,
  returns its ledger, losing nothing. Refuses a name that is not a `Tenant`."
  [tenants tenant]
  (check-tenant tenant)
  (port/create! tenants tenant))
