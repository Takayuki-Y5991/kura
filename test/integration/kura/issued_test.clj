(ns kura.issued-test
  "An issued amount keeps its explanation: its lines as values, the facts and rules behind
  them as references, read back as they stood when it was issued."
  (:require [clojure.test :refer [deftest is testing]]
            [kura.adapter.datomic :as datomic]
            [kura.core :as core]
            [kura.port :as port]
            [kura.slice-test :refer [date]]))

(def october {:start (date "2026-10-01") :end (date "2026-11-01")})

(defn adjustment
  "The customer's October adjustment as known on the given date."
  [ledger known-on customer]
  (core/owed-as-known ledger customer october (date known-on)))

(defn issue!
  "Issues October's adjustment as computed on the given date, and returns it."
  [ledger on customer]
  (core/issue! ledger (date on) customer october))

(defn issued [ledger known-on customer]
  (get-in (adjustment ledger known-on customer) [:because :issued]))

(defn figures [lines] (mapv #(dissoc % :because) lines))
(defn- without-ids [m] (update-vals m #(dissoc % :id)))

(defn ledger-with-rules
  "October has 31 days: Basic 100 a day, Pro 200. Pro carries credit, Basic refunds."
  []
  (doto (datomic/fresh-ledger)
    (core/record! (date "2026-09-01")
                  [{:fact :price :plan :basic :yen 3100 :from (date "2026-01-01") :tax-treatment :exclusive}
                   {:fact :price :plan :pro :yen 6200 :from (date "2026-01-01") :tax-treatment :exclusive}
                   {:fact :tax-rate :percent 10 :from (date "2026-01-01")}
                   {:fact :policy :plan :pro :on-overpayment :carry-credit :from (date "2026-01-01")}
                   {:fact :policy :plan :basic :on-overpayment :refund :from (date "2026-01-01")}])))

(defn sign-up! [ledger customer plan]
  (core/record! ledger (date "2026-10-01") [{:fact :sign-up :customer customer :plan plan :from (date "2026-10-01")}]))

(defn change-plan!
  "Records a move to plan from the effective date."
  [ledger on customer plan effective]
  (core/record! ledger (date on) [{:fact :plan-change :customer customer :plan plan :from (date effective)}]))

(deftest an-issued-amount-reads-back-as-issued
  (let [ledger (ledger-with-rules)
        _ (sign-up! ledger "c1" :basic)
        _ (change-plan! ledger "2026-10-10" "c1" :pro "2026-10-15")
        adj (issue! ledger "2026-10-11" "c1")
        inv (get-in adj [:because :invoice])]
    (testing "issued on 11 October: Basic 14 days (1400) + Pro 17 days (3400) = 4800 + 480 tax"
      (is (= [{:plan :basic :days 14 :amount 1400} {:plan :pro :days 17 :amount 3400}] (figures (:lines inv))))
      (is (= {:subtotal 4800 :tax 480 :total 5280 :action :charge} (select-keys adj [:subtotal :tax :total :action]))))

    (core/record! ledger (date "2026-11-05")
                  [{:fact :price :plan :pro :yen 5890 :from (date "2026-01-01") :tax-treatment :exclusive}])
    (core/record! ledger (date "2026-11-10")
                  [{:fact :plan-change-moved :customer "c1" :from (date "2026-10-15") :to (date "2026-10-20")}])

    (testing "both corrected afterwards: today October is Basic 19 days (1900) + Pro 12 days at 5890 (2280)"
      (let [today (get-in (adjustment ledger "2026-11-10" "c1") [:because :invoice])]
        (is (= [{:plan :basic :days 19 :amount 1900} {:plan :pro :days 12 :amount 2280}] (figures (:lines today))))
        (is (not= (:lines inv) (:lines today)))
        (is (not= (:because (second (:lines inv))) (:because (second (:lines today)))))))

    (testing "the issued fact still reads back its lines and reasons exactly as issued: as known
              today, after one correction, and between issue and the corrections"
      (doseq [known-on ["2026-11-10" "2026-11-07" "2026-10-20"]
              :let [facts (issued ledger known-on "c1")
                    fact (first facts)]]
        (is (= 1 (count facts)) known-on)
        (is (= (:lines inv) (:lines fact)) known-on)
        (is (= (:because inv) (:because fact)) known-on)
        (is (= {:subtotal 4800 :tax 480 :total 5280 :settled-as :charge :credit-applied 0
                :recorded (date "2026-10-11")}
               (select-keys fact [:subtotal :tax :total :settled-as :credit-applied :recorded])))))

    (testing "read plainly: the Pro line names the plan change and price as they stood on 11 October"
      (let [fact (first (issued ledger "2026-11-10" "c1"))]
        (is (= {:plan-change {:plan :pro :from (date "2026-10-15") :recorded (date "2026-10-10")}
                :price {:plan :pro :yen 6200 :tax-treatment :exclusive :from (date "2026-01-01")
                        :recorded (date "2026-09-01")}}
               (without-ids (get-in fact [:lines 1 :because]))))
        (testing "and no rounding rule was in force, so the default reads back"
          (is (= {:tax-rate {:percent 10 :from (date "2026-01-01") :recorded (date "2026-09-01")}
                  :rounding {:mode :half-up :tax-level :per-line :default true}}
                 (-> (:because fact) (update :tax-rate dissoc :id)))))))))

(deftest a-recorded-rounding-rule-reads-back-as-the-rule
  (let [ledger (ledger-with-rules)]
    (core/record! ledger (date "2026-09-02")
                  [{:fact :rounding :mode :down :tax-level :per-invoice :from (date "2026-01-01")}])
    (sign-up! ledger "c4" :basic)
    (let [rule (get-in (issue! ledger "2026-10-02" "c4") [:because :invoice :because :rounding])]
      (core/record! ledger (date "2026-10-05")
                    [{:fact :rounding :mode :up :tax-level :per-invoice :from (date "2026-01-01")}])
      (testing "the rule as it stood when issued, though it was corrected afterwards"
        (is (= {:mode :down :tax-level :per-invoice :from (date "2026-01-01") :recorded (date "2026-09-02")}
               (dissoc rule :id)))
        (is (= rule (get-in (first (issued ledger "2026-10-05" "c4")) [:because :rounding])))
        (is (= :up (:mode (first (:roundings (port/knowledge ledger "c4" (:start october) (date "2026-10-05")))))))))))

(deftest a-credit-traces-to-the-policy-and-lines-that-made-it
  (let [ledger (ledger-with-rules)]
    (sign-up! ledger "c2" :pro)
    (issue! ledger "2026-10-02" "c2")
    (change-plan! ledger "2026-10-20" "c2" :basic "2026-10-16")
    (let [adj (issue! ledger "2026-10-21" "c2")
          pro-policy (get-in adj [:because :policy :id])
          known #(port/knowledge ledger "c2" (:start october) (date "2026-10-25"))]
      (testing "Pro 15 days (3000) + Basic 16 days (1600) = 4600 + 460 = 5060 against 6820 issued:
                1760 overpaid, and Pro carries it"
        (is (= {:total -1760 :action :carry-credit} (select-keys adj [:total :action]))))
      (core/record! ledger (date "2026-10-25")
                    [{:fact :policy :plan :pro :on-overpayment :refund :from (date "2026-01-01")}])

      (testing "from the credit entry to the issued fact that made it, then to its policy and lines,
                as they stood when it was issued although the policy has changed since"
        (let [[entry & more] (:credits (known))
              fact (->> (:issued (port/knowledge ledger "c2" (:period-start entry) (date "2026-10-25")))
                        (filter #(= (:id entry) (:id %))) first)]
          (is (nil? more))
          (is (= {:kind :made :amount 1760} (select-keys entry [:kind :amount])))
          (is (= (get-in adj [:because :policy]) (get-in fact [:because :policy])))
          (is (= {:plan :pro :on-overpayment :carry-credit :from (date "2026-01-01") :recorded (date "2026-09-01")}
                 (dissoc (get-in fact [:because :policy]) :id)))
          (is (= [{:plan :pro :days 15 :amount 3000} {:plan :basic :days 16 :amount 1600}] (figures (:lines fact))))
          (is (= :refund (:on-overpayment (first (filter #(= pro-policy (:id %)) (:policies (known))))))))))))
