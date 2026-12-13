(ns kura.cancellation-test
  "A customer who cancels keeps the paid period, owes nothing after it, and may sign up
  again under a new id. A termination for a policy violation bills the same way. A cancellation
  withdrawn counts for nothing from the withdrawal on."
  (:require [clojure.test :refer [deftest is testing]]
            [kura.system :as system]
            [kura.core :as core]
            [kura.port :as port]
            [kura.slice-test :refer [date]])
  (:import (clojure.lang ExceptionInfo)))

(def ^:private periods
  {:aug ["2026-08-01" "2026-09-01"] :sep ["2026-09-01" "2026-10-01"] :oct ["2026-10-01" "2026-11-01"]})

(defn- adjustment
  "The customer's adjustment for a period as known on the given date, with its reasons."
  [ledger known-on customer period]
  (core/owed-as-known ledger customer (zipmap [:start :end] (map date (periods period))) (date known-on)))

(defn- issue!
  "Issues the period's adjustment as computed on the given date, and returns it."
  [ledger on customer period]
  (core/issue! ledger (date on) customer (zipmap [:start :end] (map date (periods period)))))

(defn- settled [adj] (select-keys adj [:subtotal :tax :total :action :credit-applied :due]))
(defn- invoiced [adj]
  (-> (get-in adj [:because :invoice])
      (select-keys [:lines :subtotal :tax :total])
      (update :lines (partial mapv #(dissoc % :because)))))
(defn- named [adj] (some-> (get-in adj [:because :invoice :because :cancellation]) (dissoc :id)))
(defn- credits [ledger customer] (get-in (adjustment ledger "2026-11-30" customer :aug) [:because :credits]))

(defn- ledger-with-rules
  "August and October have 31 days: Basic 100 a day, Pro 200; September 30 days. Both plans
  carry an overpayment as credit, so a credit from a cancellation would show."
  []
  (doto (system/ledger)
    (core/record! (date "2026-07-01")
                  (into [{:fact :tax-rate :percent 10 :from (date "2026-01-01")}]
                        (for [[plan yen] {:basic 3100 :pro 6200}
                              fact [{:fact :price :plan plan :yen yen :from (date "2026-01-01") :tax-treatment :exclusive}
                                    {:fact :policy :plan plan :on-overpayment :carry-credit :from (date "2026-01-01")}]]
                          fact)))))

(defn- sign-up! [ledger on customer plan]
  (core/record! ledger (date on) [{:fact :sign-up :customer customer :plan plan :from (date on)}]))

(defn- cancelled-on-20-august
  "A ledger where c1 signs up on Basic on 1 August, August (3100 + 310) is issued on
  2 August, and on 20 August a cancellation for the reason is recorded, dated that day."
  [reason]
  (doto (ledger-with-rules)
    (sign-up! "2026-08-01" "c1" :basic)
    (issue! "2026-08-02" "c1" :aug)
    (core/record! (date "2026-08-20")
                  [{:fact :cancellation :customer "c1" :from (date "2026-08-20") :reason reason}])))

(def ^:private full-august {:lines [{:plan :basic :days 31 :amount 3100}] :subtotal 3100 :tax 310 :total 3410})
(def ^:private nothing {:subtotal 0 :tax 0 :total 0 :action :none :credit-applied 0 :due 0})

(deftest a-cancellation-keeps-the-paid-period-and-ends-the-next
  (let [ledger (cancelled-on-20-august :customer-request)]
    (testing "1: August as known on and after 20 August is still Basic 31 days, 3100 + 310 = 3410,
              all issued: nothing to adjust and no credit"
      (doseq [known-on ["2026-08-20" "2026-11-30"]
              :let [aug (adjustment ledger known-on "c1" :aug)]]
        (is (= full-august (invoiced aug)) known-on)
        (is (= nothing (settled aug)) known-on)
        (is (nil? (named aug)) known-on)))
    (testing "2: September as known on 19 August is Basic 30 days, 3100 + 310 = 3410 due"
      (let [sep (adjustment ledger "2026-08-19" "c1" :sep)]
        (is (= {:lines [{:plan :basic :days 30 :amount 3100}] :subtotal 3100 :tax 310 :total 3410} (invoiced sep)))
        (is (= {:subtotal 3100 :tax 310 :total 3410 :action :charge :credit-applied 0 :due 3410} (settled sep)))))
    (testing "1, 2: as known on 20 August September has no lines and nothing due"
      (let [sep (adjustment ledger "2026-08-20" "c1" :sep)]
        (is (= {:lines [] :subtotal 0 :tax 0 :total 0} (invoiced sep)))
        (is (= nothing (settled sep)))
        (testing "4: and names the cancellation, as the ledger reads it"
          (is (= {:from (date "2026-08-20") :reason :customer-request :recorded (date "2026-08-20")} (named sep)))
          (is (= [(get-in sep [:because :invoice :because :cancellation])]
                 (:cancellations (port/knowledge ledger "c1" (date "2026-09-01") (date "2026-11-30"))))))
        (testing "so issuing September is refused"
          (is (thrown-with-msg? ExceptionInfo #"Nothing to issue"
                                (issue! ledger "2026-08-21" "c1" :sep))))))
    (testing "no credit arises"
      (is (empty? (credits ledger "c1"))))))

(deftest a-termination-bills-like-a-cancellation
  (let [request (cancelled-on-20-august :customer-request)
        violation (cancelled-on-20-august :policy-violation)]
    (testing "5: the same figures for August and September, as known before and after 20 August"
      (doseq [known-on ["2026-08-19" "2026-08-20" "2026-11-30"]
              period [:aug :sep]
              :let [[by-request by-violation] (map #(adjustment % known-on "c1" period) [request violation])]]
        (is (= (settled by-request) (settled by-violation)) (str known-on " " period))
        (is (= (invoiced by-request) (invoiced by-violation)) (str known-on " " period))))
    (testing "5: September names the termination with its reason"
      (is (= {:from (date "2026-08-20") :reason :policy-violation :recorded (date "2026-08-20")}
             (named (adjustment violation "2026-08-20" "c1" :sep)))))
    (testing "no credit arises from either reason"
      (is (empty? (credits request "c1")))
      (is (empty? (credits violation "c1"))))))

(defn- stored-sign-up!
  "A sign-up written to storage past the core's checks, as one recorded before a cancellation
  was final for its id."
  [ledger on customer plan]
  (port/record! ledger (date on) [{:fact :sign-up :customer customer :plan plan :from (date on)}]))

(deftest a-sign-up-after-a-cancellation-under-the-same-id-on-record-still-reads-as-a-return
  ;; the core refuses one now: a returning customer signs up under a new id
  (let [soon (doto (cancelled-on-20-august :customer-request) (stored-sign-up! "2026-08-25" "c1" :pro))
        later (cancelled-on-20-august :customer-request)]
    (is (thrown-with-msg? ExceptionInfo #"c1 is already on record, from 2026-08-01; a sign-up makes a new customer"
                          (sign-up! later "2026-10-10" "c1" :pro)))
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

    (stored-sign-up! later "2026-10-10" "c1" :pro)
    (testing "3: a sign-up on 10 October is charged from its own date: Pro 22 days, 4400 + 440 = 4840;
              September stays empty"
      (let [adj (issue! later "2026-10-10" "c1" :oct)
            inv (get-in adj [:because :invoice])]
        (is (= {:lines [{:plan :pro :days 22 :amount 4400}] :subtotal 4400 :tax 440 :total 4840} (invoiced adj)))
        (is (= {:subtotal 4400 :tax 440 :total 4840 :action :charge :credit-applied 0 :due 4840} (settled adj)))
        (is (= nothing (settled (adjustment later "2026-10-10" "c1" :sep))))
        (testing "4: issued, it reads back with the cancellation behind it, as when it was issued"
          (let [[fact & more] (get-in (adjustment later "2026-11-30" "c1" :oct) [:because :issued])]
            (is (nil? more))
            (is (= (:lines inv) (:lines fact)))
            (is (= (:because inv) (:because fact)))
            (is (= {:from (date "2026-08-20") :reason :customer-request :recorded (date "2026-08-20")}
                   (dissoc (get-in fact [:because :cancellation]) :id)))))))
    (testing "no credit arises"
      (is (empty? (credits later "c1")))
      (is (empty? (credits soon "c1"))))))

(def ^:private withdrawal {:fact :cancellation-withdrawn :customer "c1" :from (date "2026-08-20")})

(deftest a-withdrawn-cancellation-counts-for-nothing-from-the-withdrawal-on
  (let [ledger (doto (cancelled-on-20-august :customer-request)
                 (core/record! (date "2026-08-25") [withdrawal]))]
    (testing "1: as known on 25 August, September is Basic 30 days again, 3100 + 310 = 3410 due, and names no cancellation"
      (let [sep (adjustment ledger "2026-08-25" "c1" :sep)]
        (is (= {:lines [{:plan :basic :days 30 :amount 3100}] :subtotal 3100 :tax 310 :total 3410} (invoiced sep)))
        (is (= {:subtotal 3100 :tax 310 :total 3410 :action :charge :credit-applied 0 :due 3410} (settled sep)))
        (is (nil? (named sep)))
        (is (empty? (:cancellations (port/knowledge ledger "c1" (date "2026-09-01") (date "2026-08-25")))))))
    (testing "2: as known on 24 August, before the withdrawal, the cancellation stands and is named"
      (let [sep (adjustment ledger "2026-08-24" "c1" :sep)]
        (is (= nothing (settled sep)))
        (is (= {:from (date "2026-08-20") :reason :customer-request :recorded (date "2026-08-20")} (named sep)))))
    (testing "September is issued in full"
      (is (= 3410 (:total (issue! ledger "2026-08-26" "c1" :sep)))))))

(deftest a-withdrawal-is-settled-by-an-adjustment-and-an-issue-keeps-the-cancellation-it-names
  ;; under the rules now no period after a cancellation can be issued, so an issued record names
  ;; one only in a return stored before a cancellation was final: here a plan change past the core
  (let [ledger (cancelled-on-20-august :customer-request)]
    (port/record! ledger (date "2026-08-21") [{:fact :plan-change :customer "c1" :plan :pro :from (date "2026-09-10")}])
    (testing "September issued with no plan until Pro from 10 September: Pro 21 days, 4340 + 434 = 4774"
      (is (= {:total 4774 :action :charge} (select-keys (issue! ledger "2026-08-22" "c1" :sep) [:total :action]))))
    (core/record! ledger (date "2026-08-23") [withdrawal])
    (testing "after the withdrawal: Basic 9 days (930) + Pro 21 days (4340) = 5270 + 527 = 5797, less 4774: 1023"
      (is (= {:subtotal 930 :tax 93 :total 1023 :action :charge :credit-applied 0 :due 1023}
             (settled (adjustment ledger "2026-08-23" "c1" :sep))))
      (is (= 1023 (:total (issue! ledger "2026-08-24" "c1" :sep)))))
    (testing "the first issue still reads back with its cancellation, the second with none"
      (let [[first-issue second-issue] (get-in (adjustment ledger "2026-08-24" "c1" :sep) [:because :issued])]
        (is (= [4774 1023] (map :total [first-issue second-issue])))
        (is (= {:from (date "2026-08-20") :reason :customer-request :recorded (date "2026-08-20")}
               (dissoc (get-in first-issue [:because :cancellation]) :id)))
        (is (nil? (get-in second-issue [:because :cancellation])))))))
