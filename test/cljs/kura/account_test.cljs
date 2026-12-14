(ns kura.account-test
  "kura.browser.account on histories as the API answers them (JSON, keywordized): acme's dev
  customer, whose story `kura.demo` records, and the corrections, moves, withdrawals and
  collections a history can hold."
  (:require [cljs.test :refer [deftest is testing]]
            [kura.browser.account :as account]))

(def ^:private acme
  "The dev customer's history, as the page read it on 2026-12-14."
  [{:fact "sign-up" :plan "basic" :from "2026-07-01" :recorded "2026-07-01"}
   {:fact "issued" :start "2026-07-01" :subtotal 3100 :tax 310 :total 3410 :credit-applied 0 :settled-as "charge" :recorded "2026-07-02"}
   {:fact "plan-change" :plan "pro" :from "2026-07-11" :recorded "2026-07-20"}
   {:fact "issued" :start "2026-07-01" :subtotal 2100 :tax 210 :total 2310 :credit-applied 0 :settled-as "charge" :recorded "2026-07-21"}
   {:fact "issued" :start "2026-08-01" :subtotal 6200 :tax 620 :total 6820 :credit-applied 0 :settled-as "charge" :recorded "2026-08-01"}
   {:fact "issued" :start "2026-09-01" :subtotal 6510 :tax 651 :total 7161 :credit-applied 0 :settled-as "charge" :recorded "2026-09-01"}
   {:fact "plan-change" :plan "basic" :from "2026-09-10" :recorded "2026-09-12"}
   {:fact "issued" :start "2026-09-01" :subtotal -2387 :tax -239 :total -2626 :credit-applied 0 :settled-as "carry-credit" :recorded "2026-09-13"}
   {:fact "issued" :start "2026-10-01" :subtotal 3100 :tax 310 :total 3410 :credit-applied 2626 :settled-as "charge" :recorded "2026-10-01"}
   {:fact "cancellation" :from "2026-10-14" :reason "customer-request" :recorded "2026-10-14"}])

(deftest acmes-customer-on-the-page
  (let [today "2026-12-14"]
    (testing "the months, from the first day of service to the one after today's"
      (is (= ["2026-07-01" "2026-08-01" "2026-09-01" "2026-10-01" "2026-11-01" "2026-12-01" "2027-01-01"]
             (map :start (account/months acme today)))))
    (testing "where the account stands: cancelled, on basic, its credit made in September used in October"
      (is (= {:status :cancelled :cancellation {:from "2026-10-14" :reason "customer-request"} :plan "basic"
              :since "2026-07-01" :credit 0 :last-payment nil}
             (account/summary acme today))))
    (testing "a row a month, newest first, each issue of a month summed, up to the cancellation"
      (let [rows (account/statement acme today)]
        (is (= ["2026-10-01" "2026-09-01" "2026-08-01" "2026-07-01"] (map :start rows)))
        (is (= {:start "2026-07-01" :end "2026-08-01" :issued 5720 :credit-applied 0 :settled-as "charge" :issues 2}
               (last rows)))
        (is (= [4535 "carry-credit"] ((juxt :issued :settled-as) (nth rows 1))))
        (is (= [3410 2626] ((juxt :issued :credit-applied) (first rows))))))
    (testing "the month a day falls in"
      (is (= "2026-09-01" (account/month-of (account/months acme today) "2026-09-12")))
      (is (nil? (account/month-of (account/months acme today) "2026-06-30"))))))

(deftest corrections-moves-and-withdrawals-are-read-as-they-stand
  (let [history [{:fact "sign-up" :plan "basic" :from "2026-01-31"}
                 {:fact "plan-change" :plan "pro" :from "2026-03-05"}
                 {:fact "plan-change" :plan "team" :from "2026-03-05" :before {:plan "pro" :from "2026-03-05"}}
                 {:fact "plan-change-moved" :from "2026-03-05" :to "2026-04-02"}
                 {:fact "cancellation" :from "2026-06-01" :reason "customer-request"}
                 {:fact "cancellation-withdrawn" :from "2026-06-01"}]]
    (is (= {"2026-01-31" "basic" "2026-04-02" "team"} (account/plan-changes history)))
    (is (= {} (account/cancellations history)))
    (is (= [:active "basic"] ((juxt :status :plan) (account/summary history "2026-04-01"))))
    (is (= "team" (:plan (account/summary history "2026-04-02"))))
    (testing "an anchor of 31 runs to February's end and back"
      (is (= ["2026-01-31" "2026-02-28" "2026-03-31" "2026-04-30"] (map :start (account/months history "2026-04-02")))))
    (testing "a month not issued is a row too"
      (is (= [nil nil nil nil] (map :issued (account/statement history "2026-04-02")))))
    (testing "a cancellation after today is to come"
      (is (= :cancelling (:status (account/summary (conj history {:fact "cancellation" :from "2026-06-01" :reason "customer-request"}) "2026-05-01")))))))

(deftest a-months-collection-in-a-word
  (let [history [{:fact "sign-up" :plan "basic" :from "2026-01-31"}
                 {:fact "issued" :start "2026-01-31" :total 3410 :credit-applied 0 :settled-as "charge"}
                 {:fact "collection" :start "2026-01-31" :amount 3410 :key "k1"}
                 {:fact "collected" :start "2026-01-31" :key "k1" :outcome "declined" :recorded "2026-01-31"}
                 {:fact "collection" :start "2026-01-31" :amount 3410 :key "k2"}
                 {:fact "collected" :start "2026-01-31" :key "k2" :outcome "paid" :recorded "2026-02-01"}
                 {:fact "issued" :start "2026-02-28" :total 3410 :credit-applied 0 :settled-as "charge"}
                 {:fact "collection" :start "2026-02-28" :amount 3410 :key "k3"}
                 {:fact "collected" :start "2026-02-28" :key "k3" :outcome "declined" :recorded "2026-02-28"}
                 {:fact "collection" :start "2026-02-28" :amount 3410 :key "k4"}]
        rows (account/statement history "2026-03-01")]
    (is (= {:state :paid :attempts 2} (:payment (last rows))) "paid on the retry")
    (is (= {:state :pending :attempts 2} (:payment (nth rows 1))) "a retry not answered yet")
    (is (nil? (:payment (first rows))) "March: nothing collected")
    (is (= {:outcome :declined :on "2026-02-28" :start "2026-02-28"} (:last-payment (account/summary history "2026-03-01"))))
    (is (= {:state :declined :attempts 1} (account/payment-of [{:outcome "declined"}])))))
