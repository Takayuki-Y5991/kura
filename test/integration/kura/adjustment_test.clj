(ns kura.adjustment-test
  "Plans are paid in advance. A mid-period change is settled as a difference against
  what was already issued."
  (:require [clojure.test :refer [deftest is testing]]
            [datomic.client.api :as d]
            [kura.ledger :as ledger]
            [kura.owed :as owed]
            [kura.slice-test :refer [date inst fresh-conn]]))

(def october {:start "2026-10-01" :end "2026-11-01"})

(defn- adjustment
  "The October adjustment for a customer as known on the given date."
  [conn known-on customer]
  (let [db (ledger/as-known conn (date known-on))
        start (date (:start october))]
    (owed/adjustment
     {:start start
      :invoice (owed/invoice {:start start :end (date (:end october))
                              :changes (ledger/plan-changes db customer)
                              :prices (ledger/prices db)
                              :tax-rates (ledger/tax-rates db)
                              :roundings (ledger/roundings db)})
      :issued (ledger/issued db customer start)
      :policies (ledger/policies db)
      :credits (ledger/credits db customer)})))

(defn- settle
  "The October adjustment for a customer as known on the given date, amounts and action only."
  [conn known-on customer]
  (-> (adjustment conn known-on customer)
      (select-keys [:subtotal :tax :total :action :because])
      (update :because #(some-> (:policy %) (select-keys [:plan :on-overpayment])))))

(defn- issue!
  "Issues October's adjustment as computed on the given date, after checking it has the given amounts."
  [conn on customer amounts]
  (let [adj (adjustment conn on customer)]
    (is (= amounts (select-keys adj (keys amounts))))
    (ledger/issue! conn (date on) customer (date (:start october)) adj)))

(defn- conn-with-rules []
  (doto (fresh-conn)
    (ledger/record! (date "2026-09-01")
                    [{:price/plan :basic :price/monthly-yen 3100 :price/effective-from (inst "2026-01-01")}
                     {:price/plan :pro :price/monthly-yen 5890 :price/effective-from (inst "2026-01-01")}
                     {:tax/percent 10 :tax/effective-from (inst "2026-01-01")}
                     {:policy/plan :basic :policy/on-overpayment :carry-credit
                      :policy/effective-from (inst "2026-01-01")}
                     {:policy/plan :pro :policy/on-overpayment :refund
                      :policy/effective-from (inst "2026-01-01")}])))

(defn- sign-up! [conn customer plan]
  (ledger/record! conn (date "2026-10-01")
                  [{:db/id "c" :customer/id customer}
                   {:plan-change/customer "c" :plan-change/plan plan
                    :plan-change/effective-from (inst "2026-10-01")}]))

(defn- change-plan! [conn on customer plan effective]
  (ledger/record! conn (date on)
                  [{:plan-change/customer [:customer/id customer] :plan-change/plan plan
                    :plan-change/effective-from (inst effective)}]))

(deftest upgrade-is-charged-the-difference
  (let [conn (conn-with-rules)]
    (sign-up! conn "up" :basic)
    (testing "the month is charged in advance"
      (is (= {:subtotal 3100 :tax 310 :total 3410 :action :charge :because nil}
             (settle conn "2026-10-01" "up"))))
    (issue! conn "2026-10-02" "up" {:subtotal 3100 :tax 310 :total 3410})
    (testing "once issued, nothing more is owed"
      (is (= :none (:action (settle conn "2026-10-02" "up")))))

    (change-plan! conn "2026-10-25" "up" :pro "2026-10-20")
    (testing "12 days of Pro (2280) less 12 unused days of Basic (1200), plus tax"
      (is (= {:subtotal 1080 :tax 108 :total 1188 :action :charge :because nil}
             (settle conn "2026-10-25" "up"))))

    (issue! conn "2026-10-26" "up" {:subtotal 1080 :tax 108 :total 1188})
    (testing "original plus adjustment equals the month as now known"
      (is (= {:subtotal 0 :tax 0 :total 0 :action :none :because nil}
             (settle conn "2026-10-26" "up"))))))

(deftest downgrade-follows-the-policy-of-the-plan-paid-under
  (let [conn (conn-with-rules)]
    (sign-up! conn "down" :pro)
    (issue! conn "2026-10-02" "down" {:subtotal 5890 :tax 589 :total 6479})
    (change-plan! conn "2026-10-25" "down" :basic "2026-10-20")

    (testing "Pro was paid for the month, and Pro's policy is to refund"
      (is (= {:subtotal -1080 :tax -108 :total -1188 :action :refund
              :because {:plan :pro :on-overpayment :refund}}
             (settle conn "2026-10-25" "down"))))

    (let [pro-policy (->> (ledger/policies (d/db conn)) (filter #(= :pro (:plan %))) first :id)]
      (ledger/record! conn (date "2026-10-27")
                      [[:db/add pro-policy :policy/on-overpayment :carry-credit]]))

    (testing "the policy is data: changing it changes the action, with no code change"
      (is (= :carry-credit (:action (settle conn "2026-10-27" "down")))))
    (testing "and the earlier view still says refund"
      (is (= :refund (:action (settle conn "2026-10-25" "down")))))))
