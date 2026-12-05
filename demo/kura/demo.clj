(ns kura.demo
  "One customer's story, told in the terminal: `clojure -M:demo`.
  `story` records it in a fresh in-memory ledger and returns what the ledger answered at
  each step; `-main` prints that. Every figure printed is read from the ledger at run time."
  (:require [clojure.string :as str]
            [datomic.client.api :as d]
            [kura.ledger :as ledger]
            [kura.owed :as owed])
  (:import (java.time LocalDate)
           (java.util Locale)))

(def customer "c1")

(defn- date [s] (LocalDate/parse s))
(defn- inst [s] (ledger/->inst (date s)))

(defn- now
  "The ledger as known today: everything recorded so far."
  [conn]
  (ledger/as-known conn (LocalDate/now)))

(defn- record! [conn on tx-data] (ledger/record! conn (date on) tx-data))

(defn- fresh-conn
  "A new, empty in-memory ledger."
  []
  (let [client (d/client {:server-type :datomic-local :system "kura-demo" :storage-dir :mem})
        db-name (str (random-uuid))]
    (d/create-database client {:db-name db-name})
    (doto (d/connect client {:db-name db-name})
      (ledger/record! (date "2026-01-01") ledger/schema))))

(defn- adjustment
  "The customer's adjustment for the month starting on start, as known on the given date.
  The invoice it was measured from is under [:because :invoice]."
  [conn known-on start]
  (let [db (ledger/as-known conn (date known-on))
        start (date start)]
    (-> (owed/adjustment
         {:start start
          :invoice (owed/invoice {:start start :end (.plusMonths start 1)
                                  :changes (ledger/plan-changes db customer)
                                  :prices (ledger/prices db)
                                  :tax-rates (ledger/tax-rates db)
                                  :roundings (ledger/roundings db)
                                  :cancellations (ledger/cancellations db customer)})
          :issued (ledger/issued db customer start)
          :policies (ledger/policies db)
          :credits (ledger/credits db customer)})
        (assoc :known-on (date known-on)))))

(defn- invoice [conn known-on start]
  (let [adj (adjustment conn known-on start)]
    (assoc (get-in adj [:because :invoice]) :known-on (:known-on adj))))

(defn- issue!
  "Issues the month's adjustment as computed on the given date, and returns it."
  [conn on start]
  (let [adj (adjustment conn on start)]
    (ledger/issue! conn (date on) customer (date start) adj)
    adj))

(defn- rules [db]
  {:prices (sort-by (juxt :plan :from) (ledger/prices db))
   :tax-rates (ledger/tax-rates db)
   :policies (sort-by :plan (ledger/policies db))})

(defn story
  "Records the story in a fresh ledger and returns what the ledger answered at each step."
  []
  (let [conn (fresh-conn)
        _ (record! conn "2026-06-15"
                   [{:price/plan :basic :price/monthly-yen 3100 :price/tax-treatment :exclusive
                     :price/effective-from (inst "2026-01-01")}
                    {:price/plan :pro :price/monthly-yen 6200 :price/tax-treatment :exclusive
                     :price/effective-from (inst "2026-01-01")}
                    ;; mis-entered on purpose: the price rise to 6510 typed with two digits swapped
                    {:db/id "rise" :price/plan :pro :price/monthly-yen 5610 :price/tax-treatment :exclusive
                     :price/effective-from (inst "2026-09-01")}
                    {:tax/percent 10 :tax/effective-from (inst "2026-01-01")}
                    {:policy/plan :basic :policy/on-overpayment :carry-credit
                     :policy/effective-from (inst "2026-01-01")}
                    {:policy/plan :pro :policy/on-overpayment :carry-credit
                     :policy/effective-from (inst "2026-01-01")}])
        rules-first (rules (now conn))
        _ (record! conn "2026-07-01" [{:db/id "c" :customer/id customer}
                                      {:plan-change/customer "c" :plan-change/plan :basic
                                       :plan-change/effective-from (inst "2026-07-01")}])
        july-first (issue! conn "2026-07-02" "2026-07-01")
        _ (record! conn "2026-07-20" [{:plan-change/customer [:customer/id customer] :plan-change/plan :pro
                                       :plan-change/effective-from (inst "2026-07-11")}])
        ;; both asked after the change was recorded: "before" is the database value as of 19 July
        july-before (invoice conn "2026-07-19" "2026-07-01")
        july-after (invoice conn "2026-07-20" "2026-07-01")
        july-adjustment (issue! conn "2026-07-21" "2026-07-01")
        august (issue! conn "2026-08-01" "2026-08-01")
        rise (->> (:prices rules-first) (filter #(= (date "2026-09-01") (:from %))) first)
        _ (record! conn "2026-08-20" [[:db/add (:id rise) :price/monthly-yen 6510]])
        rise-corrected (->> (ledger/prices (now conn)) (filter #(= (:id rise) (:id %))) first)
        september-before (invoice conn "2026-08-19" "2026-09-01")
        september-after (invoice conn "2026-08-20" "2026-09-01")
        september (issue! conn "2026-09-01" "2026-09-01")
        _ (record! conn "2026-09-12" [{:plan-change/customer [:customer/id customer] :plan-change/plan :basic
                                       :plan-change/effective-from (inst "2026-09-10")}])
        downgrade (issue! conn "2026-09-13" "2026-09-01")
        october (issue! conn "2026-10-01" "2026-10-01")
        _ (record! conn "2026-10-14" [{:cancellation/customer [:customer/id customer]
                                       :cancellation/reason :customer-request
                                       :cancellation/effective-from (inst "2026-10-14")}])
        cancellation (first (ledger/cancellations (now conn) customer))
        october-after-cancel (adjustment conn "2026-10-14" "2026-10-01")
        november-before (adjustment conn "2026-10-13" "2026-11-01")
        november-after (adjustment conn "2026-10-14" "2026-11-01")
        db (now conn)]
    {:rules rules-first
     :july-first july-first
     :july-before july-before :july-after july-after :july-adjustment july-adjustment
     :august august
     :rise rise :rise-corrected rise-corrected
     :september-before september-before :september-after september-after
     :september september :downgrade downgrade :october october
     :cancellation cancellation :october-after-cancel october-after-cancel
     :november-before november-before :november-after november-after
     ;; read back from the ledger as it stands at the end, after everything above
     :explained (let [september (ledger/issued db customer (date "2026-09-01"))
                      credit (first (filter #(= :carry-credit (:settled-as %)) september))
                      before? #(neg? (compare (:recorded %) (:recorded credit)))]
                  (assoc credit :already-issued
                         (reduce + (map :total (filter before? september)))))
     :credits (sort-by :recorded (ledger/credits db customer))
     :plan-changes (sort-by :recorded (ledger/plan-changes db customer))}))

;; --- printing ---

(defn- yen [n] (String/format Locale/US "%,d" (to-array [n])))
(defn- line-text [{:keys [plan days amount]}] (format "%s %d days %s" (name plan) days (yen amount)))

(defn- summary
  "An invoice in one line: its lines, subtotal, tax and total."
  [{:keys [lines subtotal tax total]}]
  (if (empty? lines)
    "no lines, nothing to charge"
    (str (str/join " + " (map line-text lines))
         (when (next lines) (str " = " (yen subtotal)))
         " + tax " (yen tax) " = " (yen total) " yen")))

(defn- side-by-side
  "Two invoices for the same month, as known on two dates, in two columns."
  [a b]
  (let [row (fn [label x y] (println (format "     %-10s%-24s%s" label x y)))
        cell (fn [inv plan] (if-let [{:keys [days amount]} (some #(when (= plan (:plan %)) %) (:lines inv))]
                              (format "%2d days %9s" days (yen amount))
                              ""))
        total (fn [inv k] (format "%17s" (yen (k inv))))]
    (row "" (str "as known " (:known-on a)) (str "as known " (:known-on b)))
    (doseq [plan (distinct (map :plan (concat (:lines a) (:lines b))))]
      (row (name plan) (cell a plan) (cell b plan)))
    (doseq [k [:subtotal :tax :total]]
      (row (name k) (total a k) (total b k)))))

(defn- settled
  "What an issued adjustment settled."
  [{:keys [total action]}]
  (case action
    :charge (str (yen total) " yen charged")
    :carry-credit (str (yen (- total)) " yen overpaid, carried as credit")
    :refund (str (yen (- total)) " yen overpaid, refunded")
    :none "nothing to settle"))

(defn- issued-total [adj] (reduce + (map :total (get-in adj [:because :issued]))))

(defn- explain
  "An issued fact's lines and reasons, as read back from the ledger."
  [{:keys [recorded subtotal tax total settled-as lines already-issued]
    {:keys [tax-rate rounding policy]} :because}]
  (println (format "   Issued %s, settled as %s:" recorded (name settled-as)))
  (println (format "     the invoice as known then %s - %s already issued = %s yen"
                   (yen (+ already-issued total)) (yen already-issued) (yen total)))
  (println (format "     (subtotal %s, tax %s)" (yen subtotal) (yen tax)))
  (println "   Lines of the invoice it was measured from, and what each rests on:")
  (doseq [{:keys [plan days amount] {:keys [plan-change price]} :because} lines]
    (println (format "     %-6s %2d days %7s" (name plan) days (yen amount)))
    (println (format "       plan change: %s from %s, recorded %s"
                     (name (:plan plan-change)) (:from plan-change) (:recorded plan-change)))
    (println (format "       price: %s a month (%s) from %s, recorded %s"
                     (yen (:yen price)) (name (:tax-treatment price)) (:from price) (:recorded price))))
  (println "     for the whole invoice:")
  (println (format "       tax rate: %d%% from %s, recorded %s"
                   (:percent tax-rate) (:from tax-rate) (:recorded tax-rate)))
  (println (format "       rounding: %s, %s%s" (name (:mode rounding)) (name (:tax-level rounding))
                   (if (:default rounding)
                     " (the default: no rounding rule recorded)"
                     (format " from %s, recorded %s" (:from rounding) (:recorded rounding)))))
  (println (format "       on overpayment (%s): %s from %s, recorded %s"
                   (name (:plan policy)) (name (:on-overpayment policy)) (:from policy) (:recorded policy))))

(defn -main [& _]
  (let [{:keys [rules july-first july-before july-after july-adjustment august rise rise-corrected
                september-before september-after september downgrade october cancellation
                october-after-cancel november-before november-after explained credits]
         [sign-up upgrade down] :plan-changes} (story)
        inv #(get-in % [:because :invoice])
        on :known-on]
    (println "Kura demo: one customer's story, recorded in a fresh in-memory ledger.")
    (println "Each step shows what was recorded on which date, then what the ledger")
    (println "answers. Amounts are in yen; prices are monthly, tax is added on top.")

    (println (format "\n1. Rules, recorded as data on %s" (:recorded (first (:prices rules)))))
    (doseq [{:keys [plan from] :as price} (:prices rules)]
      (println (format "     price   %-6s %6s yen a month, from %s" (name plan) (yen (:yen price)) from)))
    (doseq [{:keys [percent from]} (:tax-rates rules)]
      (println (format "     tax     %d%%, from %s" percent from)))
    (doseq [{:keys [plan on-overpayment from]} (:policies rules)]
      (println (format "     policy  %-6s on overpayment: %s, from %s" (name plan) (name on-overpayment) from)))
    (println (format "   The %s price from %s is mis-entered; step 4 corrects it."
                     (name (:plan rise)) (:from rise)))
    (let [{:keys [mode tax-level]} (get-in (inv july-first) [:because :rounding])]
      (println (format "   No rounding rule is recorded, so the default applies: %s, %s."
                       (name mode) (name tax-level))))

    (println "\n2. Sign-up and the first month")
    (println (format "   %s  recorded: %s signs up on %s from %s"
                     (:recorded sign-up) customer (name (:plan sign-up)) (:from sign-up)))
    (println (format "   %s  July issued: %s" (on july-first) (summary (inv july-first))))

    (println "\n3. A backdated plan change")
    (println (format "   %s  recorded: %s moved to %s from %s"
                     (:recorded upgrade) customer (name (:plan upgrade)) (:from upgrade)))
    (println "   The same question about July, asked after that recording, of the ledger")
    (println "   as it was on two dates:")
    (side-by-side july-before july-after)
    (println (format "   %s  adjustment issued: %s - %s already issued:"
                     (on july-adjustment) (yen (:total july-after)) (yen (issued-total july-adjustment))))
    (println (format "     %s. The %s issued first is not rewritten."
                     (settled july-adjustment) (yen (issued-total july-adjustment))))

    (println "\n4. A rule changed as data, no code changed")
    (println (format "   %s  August issued: %s" (on august) (summary (inv august))))
    (println (format "   %s  recorded: the %s price from %s is %s, not %s"
                     (:recorded rise-corrected) (name (:plan rise)) (:from rise)
                     (yen (:yen rise-corrected)) (yen (:yen rise))))
    (println "   September, both asked after the correction:")
    (doseq [s [september-before september-after]]
      (println (format "     as known %s: %s" (on s) (summary s))))
    (println (format "   The %s view still answers %s; nothing was rewritten."
                     (on september-before) (yen (:total september-before))))

    (println "\n5. A downgrade, the overpayment carried as credit")
    (println (format "   %s  September issued: %s" (on september) (summary (inv september))))
    (println (format "   %s  recorded: %s moved to %s from %s"
                     (:recorded down) customer (name (:plan down)) (:from down)))
    (println "   September is now:")
    (println (format "     %s" (summary (inv downgrade))))
    (println (format "   %s  adjustment issued: %s - %s already issued:"
                     (on downgrade) (yen (:total (inv downgrade))) (yen (issued-total downgrade))))
    (let [paid-under (name (get-in downgrade [:because :policy :plan]))]
      (println (format "     %s. The policy is %s's:" (settled downgrade) paid-under))
      (println (format "     September was paid under %s, the plan in force on its first day."
                       paid-under)))
    (println (format "   %s  October issued: %s" (on october) (summary (inv october))))
    (println (format "     October's invoice %s; credit %s applied; %s due"
                     (yen (:total (inv october))) (yen (:credit-applied october)) (yen (:due october))))

    (println "\n6. A cancellation")
    (println (format "   %s  recorded: %s cancels from %s (%s)"
                     (:recorded cancellation) customer (:from cancellation) (name (:reason cancellation))))
    (println "   The rule: a cancellation keeps the paid month whole, with no refund and")
    (println "   no credit. Months that start on or after it are not charged.")
    (println (format "   October, paid before the cancellation, as known %s:" (on october-after-cancel)))
    (println (format "     still %s" (summary (inv october-after-cancel))))
    (println (format "     %s: no refund and no credit" (settled october-after-cancel)))
    (println "   November, as known on two dates:")
    (doseq [nov [november-before november-after]]
      (println (format "     %s: %s, due %s" (on nov) (summary (inv nov)) (yen (:due nov)))))

    (println "\n7. One issued figure, explained")
    (println "   September's credit, read back today, showing the facts and rules as")
    (println "   they stood when it was issued:")
    (explain explained)
    (println "   Credit entries, read off issued facts (no balance is stored):")
    (doseq [{:keys [kind amount period-start recorded]} credits]
      (println (format "     %-4s %s yen, period %s, recorded %s" (name kind) (yen amount) period-start recorded)))
    (println (format "   Balance as known %s: %s yen"
                     (on november-after) (yen (:credit-balance november-after))))))
