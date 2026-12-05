(ns kura.cancellation-test
  "A customer who cancels keeps the paid period, owes nothing after it, and may sign up
  again. A termination for a policy violation bills the same way."
  (:require [clojure.test :refer [deftest is testing]]
            [datomic.client.api :as d]
            [kura.ledger :as ledger]
            [kura.owed :as owed]
            [kura.slice-test :refer [date inst fresh-conn]])
  (:import (clojure.lang ExceptionInfo)))

(def ^:private periods
  {:aug ["2026-08-01" "2026-09-01"] :sep ["2026-09-01" "2026-10-01"] :oct ["2026-10-01" "2026-11-01"]})

(defn- adjustment
  "The customer's adjustment for a period as known on the given date, with its reasons."
  [conn known-on customer period]
  (let [db (ledger/as-known conn (date known-on))
        [start end] (map date (periods period))]
    (owed/adjustment
     {:start start
      :invoice (owed/invoice {:start start :end end
                              :changes (ledger/plan-changes db customer)
                              :prices (ledger/prices db)
                              :tax-rates (ledger/tax-rates db)
                              :roundings (ledger/roundings db)
                              :cancellations (ledger/cancellations db customer)})
      :issued (ledger/issued db customer start)
      :policies (ledger/policies db)
      :credits (ledger/credits db customer)})))

(defn- issue!
  "Issues the period's adjustment as computed on the given date, and returns it."
  [conn on customer period]
  (let [adj (adjustment conn on customer period)]
    (ledger/issue! conn (date on) customer (date (first (periods period))) adj)
    adj))

(defn- settled [adj] (select-keys adj [:subtotal :tax :total :action :credit-applied :due]))
(defn- invoiced [adj]
  (-> (get-in adj [:because :invoice])
      (select-keys [:lines :subtotal :tax :total])
      (update :lines (partial mapv #(dissoc % :because)))))
(defn- named [adj] (some-> (get-in adj [:because :invoice :because :cancellation]) (dissoc :id)))

(defn- conn-with-rules
  "August and October have 31 days: Basic 100 a day, Pro 200; September 30 days. Both plans
  carry an overpayment as credit, so a credit from a cancellation would show."
  []
  (doto (fresh-conn)
    (ledger/record! (date "2026-07-01")
                    (into [{:tax/percent 10 :tax/effective-from (inst "2026-01-01")}]
                          (for [[plan yen] {:basic 3100 :pro 6200}
                                fact [{:price/plan plan :price/monthly-yen yen :price/tax-treatment :exclusive
                                       :price/effective-from (inst "2026-01-01")}
                                      {:policy/plan plan :policy/on-overpayment :carry-credit
                                       :policy/effective-from (inst "2026-01-01")}]]
                            fact)))))

(defn- sign-up! [conn on customer plan]
  (ledger/record! conn (date on) [{:db/id "c" :customer/id customer}
                                  {:plan-change/customer "c" :plan-change/plan plan
                                   :plan-change/effective-from (inst on)}]))

(defn- cancelled-on-20-august
  "A ledger where c1 signs up on Basic on 1 August, August (3100 + 310) is issued on
  2 August, and on 20 August a cancellation for the reason is recorded, dated that day."
  [reason]
  (doto (conn-with-rules)
    (sign-up! "2026-08-01" "c1" :basic)
    (issue! "2026-08-02" "c1" :aug)
    (ledger/record! (date "2026-08-20")
                    [{:cancellation/customer [:customer/id "c1"] :cancellation/reason reason
                      :cancellation/effective-from (inst "2026-08-20")}])))

(def ^:private full-august {:lines [{:plan :basic :days 31 :amount 3100}] :subtotal 3100 :tax 310 :total 3410})
(def ^:private nothing {:subtotal 0 :tax 0 :total 0 :action :none :credit-applied 0 :due 0})

(deftest a-cancellation-keeps-the-paid-period-and-ends-the-next
  (let [conn (cancelled-on-20-august :customer-request)]
    (testing "1: August as known on and after 20 August is still Basic 31 days, 3100 + 310 = 3410,
              all issued: nothing to adjust and no credit"
      (doseq [known-on ["2026-08-20" "2026-11-30"]
              :let [aug (adjustment conn known-on "c1" :aug)]]
        (is (= full-august (invoiced aug)) known-on)
        (is (= nothing (settled aug)) known-on)
        (is (nil? (named aug)) known-on)))
    (testing "2: September as known on 19 August is Basic 30 days, 3100 + 310 = 3410 due"
      (let [sep (adjustment conn "2026-08-19" "c1" :sep)]
        (is (= {:lines [{:plan :basic :days 30 :amount 3100}] :subtotal 3100 :tax 310 :total 3410} (invoiced sep)))
        (is (= {:subtotal 3100 :tax 310 :total 3410 :action :charge :credit-applied 0 :due 3410} (settled sep)))))
    (testing "1, 2: as known on 20 August September has no lines and nothing due"
      (let [sep (adjustment conn "2026-08-20" "c1" :sep)]
        (is (= {:lines [] :subtotal 0 :tax 0 :total 0} (invoiced sep)))
        (is (= nothing (settled sep)))
        (testing "4: and names the cancellation, as the ledger reads it"
          (is (= {:from (date "2026-08-20") :reason :customer-request :recorded (date "2026-08-20")} (named sep)))
          (is (= [(get-in sep [:because :invoice :because :cancellation])]
                 (ledger/cancellations (d/db conn) "c1"))))
        (testing "so issuing September is refused"
          (is (thrown-with-msg? ExceptionInfo #"Nothing to issue"
                                (ledger/issue! conn (date "2026-08-21") "c1" (date "2026-09-01") sep))))))
    (testing "no credit arises"
      (is (empty? (ledger/credits (d/db conn) "c1"))))))

(deftest a-termination-bills-like-a-cancellation
  (let [request (cancelled-on-20-august :customer-request)
        violation (cancelled-on-20-august :policy-violation)]
    (testing "5: the same figures for August and September, as known before and after 20 August"
      (doseq [known-on ["2026-08-19" "2026-08-20" "2026-11-30"]
              period [:aug :sep]
              :let [[by-request by-violation] (map #(adjustment % known-on "c1" period) [request violation])]]
        (is (= (settled by-request) (settled by-violation)) [known-on period])
        (is (= (invoiced by-request) (invoiced by-violation)) [known-on period])))
    (testing "5: September names the termination with its reason"
      (is (= {:from (date "2026-08-20") :reason :policy-violation :recorded (date "2026-08-20")}
             (named (adjustment violation "2026-08-20" "c1" :sep)))))
    (testing "no credit arises from either reason"
      (is (empty? (ledger/credits (d/db request) "c1")))
      (is (empty? (ledger/credits (d/db violation) "c1"))))))

(deftest a-sign-up-after-a-cancellation
  (let [soon (doto (cancelled-on-20-august :customer-request) (sign-up! "2026-08-25" "c1" :pro))
        later (cancelled-on-20-august :customer-request)]
    (testing "3: a sign-up on 25 August, inside the paid period, is a plan change there:
              Basic 24 days (2400) + Pro 7 days (1400) = 3800 + 380 = 4180, less 3410 issued: 770"
      (let [aug (adjustment soon "2026-08-25" "c1" :aug)]
        (is (= {:lines [{:plan :basic :days 24 :amount 2400} {:plan :pro :days 7 :amount 1400}]
                :subtotal 3800 :tax 380 :total 4180}
               (invoiced aug)))
        (is (= {:subtotal 700 :tax 70 :total 770 :action :charge :credit-applied 0 :due 770} (settled aug)))
        (is (nil? (named aug)))))
    (testing "3: and September is Pro in full, 6200 + 620, after the cancellation"
      (let [sep (adjustment soon "2026-08-25" "c1" :sep)]
        (is (= {:lines [{:plan :pro :days 30 :amount 6200}] :subtotal 6200 :tax 620 :total 6820} (invoiced sep)))
        (is (= :customer-request (:reason (named sep))))))

    (sign-up! later "2026-10-10" "c1" :pro)
    (testing "3: a sign-up on 10 October is charged from its own date: Pro 22 days, 4400 + 440 = 4840;
              September stays empty"
      (let [adj (issue! later "2026-10-10" "c1" :oct)
            inv (get-in adj [:because :invoice])]
        (is (= {:lines [{:plan :pro :days 22 :amount 4400}] :subtotal 4400 :tax 440 :total 4840} (invoiced adj)))
        (is (= {:subtotal 4400 :tax 440 :total 4840 :action :charge :credit-applied 0 :due 4840} (settled adj)))
        (is (= nothing (settled (adjustment later "2026-10-10" "c1" :sep))))
        (testing "4: issued, it reads back with the cancellation behind it, as when it was issued"
          (let [[fact & more] (ledger/issued (d/db later) "c1" (date "2026-10-01"))]
            (is (nil? more))
            (is (= (:lines inv) (:lines fact)))
            (is (= (:because inv) (:because fact)))
            (is (= {:from (date "2026-08-20") :reason :customer-request :recorded (date "2026-08-20")}
                   (dissoc (get-in fact [:because :cancellation]) :id)))))))
    (testing "no credit arises"
      (is (empty? (ledger/credits (d/db later) "c1")))
      (is (empty? (ledger/credits (d/db soon) "c1"))))))
