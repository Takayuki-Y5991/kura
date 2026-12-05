(ns kura.adjustment-test
  "Plans are paid in advance. A mid-period change is settled as a difference against
  what was already issued."
  (:require [clojure.test :refer [deftest is testing]]
            [kura.adapter.datomic :as datomic]
            [kura.core :as core]
            [kura.slice-test :refer [date]]))

(def october {:start "2026-10-01" :end "2026-11-01"})

(defn- adjustment
  "The October adjustment for a customer as known on the given date."
  [ledger known-on customer]
  (core/owed-as-known ledger customer (update-vals october date) (date known-on)))

(defn- settle
  "The October adjustment for a customer as known on the given date, amounts and action only."
  [ledger known-on customer]
  (-> (adjustment ledger known-on customer)
      (select-keys [:subtotal :tax :total :action :because])
      (update :because #(some-> (:policy %) (select-keys [:plan :on-overpayment])))))

(defn- issue!
  "Issues October's adjustment as computed on the given date, after checking it has the given amounts."
  [ledger on customer amounts]
  (is (= amounts (select-keys (adjustment ledger on customer) (keys amounts))))
  (core/issue! ledger (date on) customer (update-vals october date)))

(defn- ledger-with-rules []
  (doto (datomic/fresh-ledger)
    (core/record! (date "2026-09-01")
                  [{:fact :price :plan :basic :yen 3100 :from (date "2026-01-01") :tax-treatment :exclusive}
                   {:fact :price :plan :pro :yen 5890 :from (date "2026-01-01") :tax-treatment :exclusive}
                   {:fact :tax-rate :percent 10 :from (date "2026-01-01")}
                   {:fact :policy :plan :basic :on-overpayment :carry-credit :from (date "2026-01-01")}
                   {:fact :policy :plan :pro :on-overpayment :refund :from (date "2026-01-01")}])))

(defn- sign-up! [ledger customer plan]
  (core/record! ledger (date "2026-10-01")
                [{:fact :sign-up :customer customer :plan plan :from (date "2026-10-01")}]))

(defn- change-plan! [ledger on customer plan effective]
  (core/record! ledger (date on)
                [{:fact :plan-change :customer customer :plan plan :from (date effective)}]))

(deftest upgrade-is-charged-the-difference
  (let [ledger (ledger-with-rules)]
    (sign-up! ledger "up" :basic)
    (testing "the month is charged in advance"
      (is (= {:subtotal 3100 :tax 310 :total 3410 :action :charge :because nil}
             (settle ledger "2026-10-01" "up"))))
    (issue! ledger "2026-10-02" "up" {:subtotal 3100 :tax 310 :total 3410})
    (testing "once issued, nothing more is owed"
      (is (= :none (:action (settle ledger "2026-10-02" "up")))))

    (change-plan! ledger "2026-10-25" "up" :pro "2026-10-20")
    (testing "12 days of Pro (2280) less 12 unused days of Basic (1200), plus tax"
      (is (= {:subtotal 1080 :tax 108 :total 1188 :action :charge :because nil}
             (settle ledger "2026-10-25" "up"))))

    (issue! ledger "2026-10-26" "up" {:subtotal 1080 :tax 108 :total 1188})
    (testing "original plus adjustment equals the month as now known"
      (is (= {:subtotal 0 :tax 0 :total 0 :action :none :because nil}
             (settle ledger "2026-10-26" "up"))))))

(deftest downgrade-follows-the-policy-of-the-plan-paid-under
  (let [ledger (ledger-with-rules)]
    (sign-up! ledger "down" :pro)
    (issue! ledger "2026-10-02" "down" {:subtotal 5890 :tax 589 :total 6479})
    (change-plan! ledger "2026-10-25" "down" :basic "2026-10-20")

    (testing "Pro was paid for the month, and Pro's policy is to refund"
      (is (= {:subtotal -1080 :tax -108 :total -1188 :action :refund
              :because {:plan :pro :on-overpayment :refund}}
             (settle ledger "2026-10-25" "down"))))

    (core/record! ledger (date "2026-10-27")
                  [{:fact :policy :plan :pro :on-overpayment :carry-credit :from (date "2026-01-01")}])

    (testing "the policy is data: changing it changes the action, with no code change"
      (is (= :carry-credit (:action (settle ledger "2026-10-27" "down")))))
    (testing "and the earlier view still says refund"
      (is (= :refund (:action (settle ledger "2026-10-25" "down")))))))
