(ns kura.port
  "What the core needs from storage, in billing terms: the Ledger protocol, the shapes of the
  facts it records, and the Tenants protocol, which gives each tenant its ledger."
  (:import (java.time LocalDate)))

(defprotocol Ledger
  (knowledge [ledger customer-id period-start known-on]
    "Everything known on known-on that bears on the customer and the period starting on
    period-start, as one plain map: :changes :prices :tax-rates :roundings :renewals :retries :cancellations
    :policies :discounts, :issued for that period, :credits from every period, and
    :anchor-day, the customer's anchor day as its first issue recorded it, or nil.")
  (record! [ledger recorded-on facts]
    "Stores facts of the shape `Fact` as recorded on the date, all or nothing. A fact whose
    natural key is on record corrects that fact. Refuses a date earlier than the last one
    recorded or later than today.")
  (record-issued! [ledger recorded-on customer-id period-start adjustment anchor-day]
    "Stores a result of `owed/adjustment` as issued for the period starting on period-start, and
    the customer's anchor day, in one write. The anchor day is recorded once: the first issue's
    stays.")
  ;; every write about the customer, corrections and withdrawals too, which `knowledge` cannot show:
  ;; it reads one date's values as they stand, and two writes of one date are one value to it
  (history [ledger customer-id]
    "Every write made about the customer, in the order recorded, as maps in the words of `Fact`
    without :customer: :fact (:sign-up, :plan-change, :plan-change-moved, :cancellation,
    :cancellation-withdrawn, :discount, :issued with :start and the amounts issued,
    :collection, an attempt to collect, with :start, :amount and :key, or :collected, its
    answer, with :start, :key, :outcome and :reference) and its values; :before, the fact as it stood, when the write changed or withdrew one on record;
    :recorded, and :recorded-by when made by someone. The facts of one list, whose order is not
    kept, come by kind, then by :from. A correction that changes nothing has no entry. Empty for a
    customer never on record.")
  ;; a customer's history leaves the rules out, and `knowledge` shows them only as they stand
  (rule-history [ledger]
    "Every write of a tenant-wide rule, in the order recorded, as maps in the words of `Fact`:
    :fact (:price, :tax-rate, :policy, :rounding, :renewal or :retries) and its values; :before, the rule as it stood,
    when the write corrected one on record; :recorded, and :recorded-by when made by someone. The
    rules of one list come by kind, then by :from, then by :plan. A correction that changes nothing
    has no entry. Empty for a ledger with no rule on record.")
  ;; the fourth read: a late cancellation is checked against every issued period, and
  ;; `knowledge` names only one
  (issued-periods [ledger customer-id known-on]
    "The first day of every period issued to the customer, as known on the date, as a set.")
  ;; the fifth read: the renewal goes through every customer, and no other read lists them
  (customers [ledger known-on]
    "The id of every customer on record as known on the date, as a set; empty for none.")
  ;; collection asks a payment port, outside the ledger: the attempt is on record before the call
  ;; and its answer after, so a run stopped between them finds the attempt and asks again
  (collections [ledger customer-id]
    "Every amount issued to the customer as a charge, as the ledger holds it now, in the order
    issued: [{:id :start :recorded :due :attempts [{:key :amount :outcome :reference
    :answered}]}], :due the charge less credit applied, the attempts in the order recorded,
    :outcome (:paid or :declined), :reference and :answered (the day recorded) only once the
    payment port answered.")
  (record-attempt! [ledger recorded-on issued-id attempt]
    "Records an attempt to collect the issued entry, {:key :start :amount}, or, for the
    attempt under :key, its answer {:key :outcome :reference}.")
  ;; the core checks a fact against the record and then writes it; two writers at once
  ;; could both pass a check only one should pass
  (alone [ledger f]
    "Calls f, a function of no arguments, while no other `alone` call on the same ledger runs,
    and returns what it returns. Two ledgers of the same tenant opened apart are the same ledger.")
  ;; a sign-up sent again under the same idempotency key finds the first
  (sign-up-under [ledger key]
    "What was first recorded under the idempotency key, read from the ledger as it is now, not
    as known on a date: {:customer the id, :details {:plan :from} as first sent, :recorded-on},
    or nil.")
  (record-sign-up! [ledger recorded-on fact key details]
    "Stores the :sign-up fact as recorded on the date, with the key and what was sent (`details`,
    {:plan :from}), in one write. Returns nil, or, when the key turns out to be taken already, as
    by another process, what was recorded under it (as `sign-up-under`), storing nothing.")
  ;; who made each write, kept with it; on the ledger value, so no write changes its arguments
  (acting-as [ledger who]
    "The same ledger, whose writes are on record as made by who, a string, in the same write: read
    back as :recorded-by on each fact, rule and issued entry it made. A ledger not acting as anyone
    writes as before, and its writes are read back without :recorded-by. Shares `alone` with every
    other ledger of the same tenant."))

(defprotocol Payments
  (charge! [payments key customer-id yen]
    "Asks for yen from the customer under key, and returns {:outcome :paid or :declined
    :reference string}. A key asked again is answered as the first time, and charges nothing
    more. Throws when no answer comes, such as on a timeout, whether or not it charged."))

(defprotocol Tenants
  "The tenants of one service, each with a ledger of its own that no other tenant's question
  reaches. A tenant is named by a string `kura.core` has checked against `kura.core/Tenant`."
  (tenant-names [tenants] "The name of every tenant, as a set.")
  (open [tenants tenant] "The ledger of a tenant that exists. Creates nothing.")
  (create! [tenants tenant]
    "Creates the tenant with an empty ledger and returns the ledger. For a tenant that exists,
    returns its ledger as it stands."))

(def ^:private date [:fn {:error/message "should be a java.time.LocalDate"} #(instance? LocalDate %)])

(def Customer
  "A customer id: 1 to 64 ASCII letters, digits, hyphens, underscores and dots, starting with a
  letter or digit; case-sensitive. These are the URL's unreserved characters without ~, so an id
  sits in a path as it is, and the first character keeps . and .. out."
  ;; \z, not $: $ also matches before a final newline
  [:re {:error/message "should be 1 to 64 ASCII letters, digits, hyphens, underscores or dots, starting with a letter or digit"}
   #"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}\z"])

(def Plan
  "A plan's name: a keyword without a namespace whose name is 1 to 32 lowercase ASCII
  letters, digits and hyphens, starting with a letter, as a tenant's name is. It is a rule of
  every fact that names a plan, so a request cannot make a plan of any string."
  [:fn {:error/message "should be a plan name: 1 to 32 lowercase letters, digits or hyphens, starting with a letter"}
   #(and (simple-keyword? %) (some? (re-matches #"[a-z][a-z0-9-]{0,31}" (name %))))])

(def ^:private yen
  ;; at most 1,000,000,000 yen a month (author, 2026-12-13): the invoice then stays far inside a
  ;; long (a period's total is at most twice that); a larger price overflowed it, a 500
  [:int {:min 0 :max 1000000000 :error/message "should be a whole number of yen from 0 to 1,000,000,000"}])

(defn- fact [kind & entries] [kind (into [:map {:closed true} [:fact [:= kind]]] entries)])

(def Fact
  "A fact or rule, as a Malli schema dispatched on :fact. Its natural key, which a later fact
  with the same key corrects: a sign-up or plan change (customer, from); a price or policy
  (plan, from); a tax rate, rounding, renewal or retry rule (from); a cancellation or discount (customer, from).
  :plan-change-moved changes the date of the customer's plan change from :from to :to.
  :cancellation-withdrawn takes the customer's cancellation from :from off the record from then on;
  as known before, it stands.
  A discount takes :percent off every period whose first day is in [:from :until)."
  [:multi {:dispatch :fact}
   (fact :sign-up [:customer Customer] [:plan Plan] [:from date])
   (fact :plan-change [:customer Customer] [:plan Plan] [:from date])
   (fact :plan-change-moved [:customer Customer] [:from date] [:to date])
   (fact :price [:plan Plan] [:yen yen] [:from date] [:tax-treatment [:enum :exclusive :inclusive]])
   (fact :tax-rate [:percent [:int {:min 0 :max 100 :error/message "should be a whole percent from 0 to 100"}]] [:from date])
   (fact :policy [:plan Plan] [:on-overpayment [:enum :refund :carry-credit]] [:from date])
   (fact :rounding [:mode [:enum :half-up :half-even :down :up]] [:tax-level [:enum :per-line :per-invoice]]
         [:from date])
   ;; renewal is on, or off, for months whose first day is on or after :from (kura.core.renewal)
   (fact :renewal [:on :boolean] [:from date])
   ;; the days after a payment's first decline to collect it again (kura.core.collection)
   (fact :retries [:days [:and [:sequential {:max 10} [:int {:min 1 :max 60}]]
                          [:fn {:error/message "should rise, each day later than the one before"}
                           #(or (empty? %) (apply < %))]]]
         [:from date])
   (fact :cancellation [:customer Customer] [:from date] [:reason [:enum :customer-request :policy-violation :payment-failed]])
   (fact :cancellation-withdrawn [:customer Customer] [:from date])
   (fact :discount [:customer Customer] [:percent [:int {:min 1 :max 100 :error/message "should be a whole percent from 1 to 100"}]] [:from date] [:until date])])
