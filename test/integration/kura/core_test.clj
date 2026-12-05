(ns kura.core-test
  "The port refuses a wrong or stale write, with a message that says what was wrong and what
  is allowed, and issues only what it computes itself."
  (:require [clojure.test :refer [deftest is testing]]
            [kura.adapter.datomic :as datomic]
            [kura.core :as core]
            [kura.issued-test :refer [adjustment change-plan! issue! ledger-with-rules october sign-up!]]
            [kura.port :as port]
            [kura.slice-test :refer [date]])
  (:import (clojure.lang ExceptionInfo)
           (java.time LocalDate)))

(def ^:private jan (date "2026-01-01"))

(defmacro ^:private refused [re & body] `(is (~'thrown-with-msg? ExceptionInfo ~re ~@body)))

(defn- record! [ledger on & facts] (core/record! ledger (date on) facts))

(deftest wrong-facts-are-refused
  (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic))
        on "2026-10-02"]
    (testing "an unknown choice names the choices allowed"
      (refused #"Refused .*:mode \[\"should be either :half-up, :half-even, :down or :up\"\]"
               (record! ledger on {:fact :rounding :mode :sideways :tax-level :per-line :from jan}))
      (refused #"Refused .*:tax-level \[\"should be either :per-line or :per-invoice\"\]"
               (record! ledger on {:fact :rounding :mode :down :tax-level :per-month :from jan}))
      (refused #"Refused .*:tax-treatment \[\"should be either :exclusive or :inclusive\"\]"
               (record! ledger on {:fact :price :plan :pro :yen 6200 :from jan :tax-treatment :both}))
      (refused #"Refused .*:reason \[\"should be either :customer-request or :policy-violation\"\]"
               (record! ledger on {:fact :cancellation :customer "c1" :from (date on) :reason :moved-away}))
      (refused #"Refused .*:on-overpayment \[\"should be either :refund or :carry-credit\"\]"
               (record! ledger on {:fact :policy :plan :pro :on-overpayment :keep :from jan})))
    (testing "an unknown fact names the facts, and a missing or extra key names the keys"
      (refused #"Unknown fact :discount .*one of \(:sign-up :plan-change :plan-change-moved :price"
               (record! ledger on {:fact :discount :customer "c1" :percent 10 :from jan}))
      (refused #"Refused .*:tax-treatment \[\"missing required key\"\].*exactly the keys \[:fact :plan :yen :from :tax-treatment\]"
               (record! ledger on {:fact :price :plan :pro :yen 6200 :from jan}))
      (refused #"Refused .*:id \[\"disallowed key\"\].*exactly the keys \[:fact :percent :from\]"
               (record! ledger on {:fact :tax-rate :percent 10 :from jan :id 42})))
    (testing "a fact about a customer, or a plan change, that is not on record"
      (refused #"no customer \"nobody\" is on record; record a :sign-up first"
               (record! ledger on {:fact :plan-change :customer "nobody" :plan :pro :from (date on)}))
      (refused #"no customer \"nobody\" is on record; record a :sign-up first"
               (record! ledger on {:fact :cancellation :customer "nobody" :from (date on) :reason :customer-request}))
      (refused #"c1 has no plan change from 2026-10-05 to move; its plan changes start on \(2026-10-01\)"
               (record! ledger on {:fact :plan-change-moved :customer "c1" :from (date "2026-10-05")
                                   :to (date "2026-10-06")})))
    (testing "two plan changes on one day"
      (change-plan! ledger on "c1" :pro "2026-10-15")
      (refused #"c1 already has a plan change from 2026-10-01; move it to a day with none"
               (record! ledger on {:fact :plan-change-moved :customer "c1" :from (date "2026-10-15")
                                   :to (date "2026-10-01")}))
      (refused #"c1 already has a plan change from 2026-10-01; to correct its plan, record a :plan-change"
               (record! ledger on {:fact :sign-up :customer "c1" :plan :pro :from (date "2026-10-01")})))
    (testing "a list is recorded all or nothing"
      (refused #"no customer \"nobody\" is on record"
               (record! ledger on {:fact :tax-rate :percent 8 :from (date "2026-11-01")}
                        {:fact :plan-change :customer "nobody" :plan :pro :from (date on)}))
      (is (= [10] (map :percent (:tax-rates (port/knowledge ledger "c1" (:start october) (date on)))))))))

(deftest a-cancellation-that-would-empty-an-issued-period-is-refused
  (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic))]
    (issue! ledger "2026-10-02" "c1")
    (refused #"periods from \(2026-10-01\) are already issued to c1, and a cancellation dated on or before"
             (record! ledger "2026-10-03" {:fact :cancellation :customer "c1" :from (date "2026-10-01")
                                           :reason :customer-request}))
    (testing "one dated inside the issued period keeps it whole, so it is taken"
      (record! ledger "2026-10-03" {:fact :cancellation :customer "c1" :from (date "2026-10-02")
                                    :reason :customer-request})
      (is (= :none (:action (adjustment ledger "2026-10-03" "c1")))))))

(deftest recorded-dates-run-forward-and-not-past-today
  (let [ledger (ledger-with-rules)
        fact {:fact :tax-rate :percent 10 :from jan}]
    (refused #"Recorded date 2026-08-31 is earlier than 2026-09-01, the last date recorded"
             (core/record! ledger (date "2026-08-31") [fact]))
    (refused #"Recorded date .* is later than today"
             (core/record! ledger (.plusDays (LocalDate/now) 2) [fact]))
    (testing "the same date as the last one is taken"
      (is (nil? (core/record! ledger (date "2026-09-01") [fact]))))))

(deftest an-overpayment-without-a-policy-is-not-issued
  (let [ledger (datomic/fresh-ledger)]
    (record! ledger "2026-09-01"
             {:fact :price :plan :basic :yen 3100 :from jan :tax-treatment :exclusive}
             {:fact :price :plan :pro :yen 6200 :from jan :tax-treatment :exclusive}
             {:fact :tax-rate :percent 10 :from jan})
    (sign-up! ledger "c1" :pro)
    (issue! ledger "2026-10-02" "c1")
    (change-plan! ledger "2026-10-20" "c1" :basic "2026-10-16")
    (refused #"Nothing to issue: c1's period from 2026-10-01 is overpaid, but no overpayment policy"
             (issue! ledger "2026-10-21" "c1"))))

(deftest issuing-computes-what-it-issues
  (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic))
        ;; a first recording that day, which leaves October alone
        _ (record! ledger "2026-10-02" {:fact :price :plan :pro :yen 6510 :from (date "2027-01-01")
                                        :tax-treatment :exclusive})
        before (adjustment ledger "2026-10-02" "c1")]
    (change-plan! ledger "2026-10-02" "c1" :pro "2026-10-02")
    (testing "a plan change recorded after the adjustment was computed, the same day: Basic 1 day (100)
              + Pro 30 days (6000) = 6100 + 610 = 6710 is issued, not the 3410 computed before it"
      (is (= 3410 (:total before)))
      (is (= {:total 6710 :action :charge} (select-keys (issue! ledger "2026-10-02" "c1") [:total :action])))
      (is (= [6710] (map :total (get-in (adjustment ledger "2026-10-02" "c1") [:because :issued])))))))
