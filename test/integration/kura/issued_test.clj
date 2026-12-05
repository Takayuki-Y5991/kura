(ns kura.issued-test
  "An issued amount keeps its explanation: its lines as values, the facts and rules behind
  them as references, read back as they stood when it was issued."
  (:require [clojure.test :refer [deftest is testing]]
            [datomic.client.api :as d]
            [kura.ledger :as ledger]
            [kura.owed :as owed]
            [kura.slice-test :refer [date inst fresh-conn]])
  (:import (clojure.lang ExceptionInfo)))

(def ^:private october (date "2026-10-01"))

(defn- adjustment
  "The customer's October adjustment as known on the given date."
  [conn known-on customer]
  (let [db (ledger/as-known conn (date known-on))]
    (owed/adjustment
     {:start october
      :invoice (owed/invoice {:start october :end (date "2026-11-01")
                              :changes (ledger/plan-changes db customer)
                              :prices (ledger/prices db)
                              :tax-rates (ledger/tax-rates db)
                              :roundings (ledger/roundings db)})
      :issued (ledger/issued db customer october)
      :policies (ledger/policies db)
      :credits (ledger/credits db customer)})))

(defn- issue!
  "Issues October's adjustment as computed on the given date, and returns it."
  [conn on customer]
  (let [adj (adjustment conn on customer)]
    (ledger/issue! conn (date on) customer october adj)
    adj))

(defn- issued [conn known-on customer]
  (ledger/issued (ledger/as-known conn (date known-on)) customer october))

(defn- figures [lines] (mapv #(dissoc % :because) lines))
(defn- without-ids [m] (update-vals m #(dissoc % :id)))

(defn- conn-with-rules
  "October has 31 days: Basic 100 a day, Pro 200. Pro carries credit, Basic refunds."
  []
  (doto (fresh-conn)
    (ledger/record! (date "2026-09-01")
                    [{:price/plan :basic :price/monthly-yen 3100 :price/tax-treatment :exclusive
                      :price/effective-from (inst "2026-01-01")}
                     {:price/plan :pro :price/monthly-yen 6200 :price/tax-treatment :exclusive
                      :price/effective-from (inst "2026-01-01")}
                     {:tax/percent 10 :tax/effective-from (inst "2026-01-01")}
                     {:policy/plan :pro :policy/on-overpayment :carry-credit
                      :policy/effective-from (inst "2026-01-01")}
                     {:policy/plan :basic :policy/on-overpayment :refund
                      :policy/effective-from (inst "2026-01-01")}])))

(defn- sign-up! [conn customer plan]
  (ledger/record! conn (date "2026-10-01")
                  [{:db/id "c" :customer/id customer}
                   {:plan-change/customer "c" :plan-change/plan plan
                    :plan-change/effective-from (inst "2026-10-01")}]))

(defn- change-plan!
  "Records a move to plan from the effective date, and returns the plan change's id."
  [conn on customer plan effective]
  (-> (ledger/record! conn (date on)
                      [{:db/id "pc" :plan-change/customer [:customer/id customer]
                        :plan-change/plan plan :plan-change/effective-from (inst effective)}])
      :tempids (get "pc")))

(deftest an-issued-amount-reads-back-as-issued
  (let [conn (conn-with-rules)
        _ (sign-up! conn "c1" :basic)
        to-pro (change-plan! conn "2026-10-10" "c1" :pro "2026-10-15")
        adj (issue! conn "2026-10-11" "c1")
        inv (get-in adj [:because :invoice])
        pro-price (get-in inv [:lines 1 :because :price :id])]
    (testing "issued on 11 October: Basic 14 days (1400) + Pro 17 days (3400) = 4800 + 480 tax"
      (is (= [{:plan :basic :days 14 :amount 1400} {:plan :pro :days 17 :amount 3400}] (figures (:lines inv))))
      (is (= {:subtotal 4800 :tax 480 :total 5280 :action :charge} (select-keys adj [:subtotal :tax :total :action]))))

    (ledger/record! conn (date "2026-11-05") [[:db/add pro-price :price/monthly-yen 5890]])
    (ledger/record! conn (date "2026-11-10") [[:db/add to-pro :plan-change/effective-from (inst "2026-10-20")]])

    (testing "both corrected afterwards: today October is Basic 19 days (1900) + Pro 12 days at 5890 (2280)"
      (let [today (get-in (adjustment conn "2026-11-10" "c1") [:because :invoice])]
        (is (= [{:plan :basic :days 19 :amount 1900} {:plan :pro :days 12 :amount 2280}] (figures (:lines today))))
        (is (not= (:lines inv) (:lines today)))
        (is (not= (:because (second (:lines inv))) (:because (second (:lines today)))))))

    (testing "the issued fact still reads back its lines and reasons exactly as issued: as known
              today, after one correction, and between issue and the corrections"
      (doseq [known-on ["2026-11-10" "2026-11-07" "2026-10-20"]
              :let [facts (issued conn known-on "c1")
                    fact (first facts)]]
        (is (= 1 (count facts)) known-on)
        (is (= (:lines inv) (:lines fact)) known-on)
        (is (= (:because inv) (:because fact)) known-on)
        (is (= {:subtotal 4800 :tax 480 :total 5280 :settled-as :charge :credit-applied 0
                :recorded (date "2026-10-11")}
               (select-keys fact [:subtotal :tax :total :settled-as :credit-applied :recorded])))))

    (testing "read plainly: the Pro line names the plan change and price as they stood on 11 October"
      (let [fact (first (issued conn "2026-11-10" "c1"))]
        (is (= {:plan-change {:plan :pro :from (date "2026-10-15") :recorded (date "2026-10-10")}
                :price {:plan :pro :yen 6200 :tax-treatment :exclusive :from (date "2026-01-01")
                        :recorded (date "2026-09-01")}}
               (without-ids (get-in fact [:lines 1 :because]))))
        (testing "and no rounding rule was in force, so the default reads back"
          (is (= {:tax-rate {:percent 10 :from (date "2026-01-01") :recorded (date "2026-09-01")}
                  :rounding {:mode :half-up :tax-level :per-line :default true}}
                 (-> (:because fact) (update :tax-rate dissoc :id)))))))))

(deftest a-recorded-rounding-rule-reads-back-as-the-rule
  (let [conn (conn-with-rules)]
    (ledger/record! conn (date "2026-09-02")
                    [{:rounding/mode :down :rounding/tax-level :per-invoice
                      :rounding/effective-from (inst "2026-01-01")}])
    (sign-up! conn "c4" :basic)
    (let [rule (get-in (issue! conn "2026-10-02" "c4") [:because :invoice :because :rounding])]
      (ledger/record! conn (date "2026-10-05") [[:db/add (:id rule) :rounding/mode :up]])
      (testing "the rule as it stood when issued, though it was corrected afterwards"
        (is (= {:mode :down :tax-level :per-invoice :from (date "2026-01-01") :recorded (date "2026-09-02")}
               (dissoc rule :id)))
        (is (= rule (get-in (first (issued conn "2026-10-05" "c4")) [:because :rounding])))
        (is (= :up (:mode (first (ledger/roundings (d/db conn))))))))))

(deftest a-credit-traces-to-the-policy-and-lines-that-made-it
  (let [conn (conn-with-rules)]
    (sign-up! conn "c2" :pro)
    (issue! conn "2026-10-02" "c2")
    (change-plan! conn "2026-10-20" "c2" :basic "2026-10-16")
    (let [adj (issue! conn "2026-10-21" "c2")
          pro-policy (get-in adj [:because :policy :id])]
      (testing "Pro 15 days (3000) + Basic 16 days (1600) = 4600 + 460 = 5060 against 6820 issued:
                1760 overpaid, and Pro carries it"
        (is (= {:total -1760 :action :carry-credit} (select-keys adj [:total :action]))))
      (ledger/record! conn (date "2026-10-25") [[:db/add pro-policy :policy/on-overpayment :refund]])

      (testing "from the credit entry to the issued fact that made it, then to its policy and lines,
                as they stood when it was issued although the policy has changed since"
        (let [db (d/db conn)
              [entry & more] (ledger/credits db "c2")
              fact (->> (ledger/issued db "c2" (:period-start entry)) (filter #(= (:id entry) (:id %))) first)]
          (is (nil? more))
          (is (= {:kind :made :amount 1760} (select-keys entry [:kind :amount])))
          (is (= (get-in adj [:because :policy]) (get-in fact [:because :policy])))
          (is (= {:plan :pro :on-overpayment :carry-credit :from (date "2026-01-01") :recorded (date "2026-09-01")}
                 (dissoc (get-in fact [:because :policy]) :id)))
          (is (= [{:plan :pro :days 15 :amount 3000} {:plan :basic :days 16 :amount 1600}] (figures (:lines fact))))
          (is (= :refund (:on-overpayment (first (filter #(= pro-policy (:id %)) (ledger/policies db)))))))))))

(deftest an-issued-fact-from-before-still-reads-back
  (let [conn (conn-with-rules)]
    (sign-up! conn "c3" :basic)
    ;; the shape before issue 8, written by hand on purpose: amounts only
    (ledger/record! conn (date "2026-10-02")
                    [{:issued/customer [:customer/id "c3"] :issued/period-start (inst "2026-10-01")
                      :issued/subtotal 3100 :issued/tax 310 :issued/total 3410}])
    (testing "it reads back with the keys it has, no lines and no reasons"
      (is (= [{:subtotal 3100 :tax 310 :total 3410 :recorded (date "2026-10-02")}]
             (map #(dissoc % :id) (issued conn "2026-10-02" "c3")))))
    (testing "it counts in the adjustment, so nothing is left to issue, and issuing nothing is refused"
      (let [adj (adjustment conn "2026-10-02" "c3")]
        (is (= :none (:action adj)))
        (is (thrown-with-msg? ExceptionInfo #"Nothing to issue"
                              (ledger/issue! conn (date "2026-10-03") "c3" october adj)))
        (is (thrown-with-msg? ExceptionInfo #"Nothing to issue"
                              (ledger/issue! conn (date "2026-10-03") "c3" october (assoc adj :action nil))))))
    (change-plan! conn "2026-10-10" "c3" :pro "2026-10-15")
    (testing "Basic 14 days (1400) + Pro 17 days (3400) = 5280 with tax, less 3410 issued: 1870 charged"
      (is (= {:subtotal 1700 :tax 170 :total 1870 :action :charge}
             (select-keys (issue! conn "2026-10-11" "c3") [:subtotal :tax :total :action]))))
    (testing "the old fact and the new one read back side by side, only the new one with lines"
      (is (= #{[3410 nil] [1870 [{:plan :basic :days 14 :amount 1400} {:plan :pro :days 17 :amount 3400}]]}
             (set (map (juxt :total #(some-> (:lines %) figures)) (issued conn "2026-10-11" "c3"))))))))
