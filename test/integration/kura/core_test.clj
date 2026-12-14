(ns kura.core-test
  "The port refuses a wrong or stale write, with a message that says what was wrong and what
  is allowed, and issues only what it computes itself; it says whether a customer is on record,
  and refuses the history of one that never was."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [kura.system :as system]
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
      (refused #"Refused .*:reason \[\"should be either :customer-request, :policy-violation or :payment-failed\"\]"
               (record! ledger on {:fact :cancellation :customer "c1" :from (date on) :reason :moved-away}))
      (refused #"Refused .*:on-overpayment \[\"should be either :refund or :carry-credit\"\]"
               (record! ledger on {:fact :policy :plan :pro :on-overpayment :keep :from jan})))
    (testing "an unknown fact names the facts, and a missing or extra key names the keys"
      (refused #"Unknown fact :coupon .*a fact is a map whose :fact is one of \(.*:plan-change-moved.*:discount.*\)"
               (record! ledger on {:fact :coupon :customer "c1" :percent 10 :from jan}))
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

(def good-ids ["c1" "0f8fad5b-d4cb-4cfa-a5b1-0e4a1c2d3e4f" "01ARZ3NDEKTSV4RRFFQ69G5FAV"
               "cus_01ARZ3NDEKTSV4RRFFQ69G5FAV" (apply str (repeat 64 "a"))])
(def bad-ids ["" (apply str (repeat 65 "a")) ".c1" ".." "c 1" "c/1" "c\"1" "cé1" "аcme" "c1\n"])

(deftest a-customer-id-follows-the-rule-in-every-fact
  (let [ledger (ledger-with-rules)
        on "2026-10-01"]
    (testing "a good id is taken"
      (doseq [id good-ids]
        (record! ledger on {:fact :sign-up :customer id :plan :basic :from (date on)})
        (is (core/on-record? ledger id (date on)) id)))
    (testing "a bad id is refused in every fact that names a customer, before storage"
      (doseq [id bad-ids
              fact [{:fact :sign-up :customer id :plan :basic :from (date on)}
                    {:fact :plan-change :customer id :plan :pro :from (date on)}
                    {:fact :plan-change-moved :customer id :from (date on) :to (date "2026-10-02")}
                    {:fact :cancellation :customer id :from (date on) :reason :customer-request}
                    {:fact :discount :customer id :percent 10 :from (date on) :until (date "2026-11-01")}]]
        (refused #"Refused .*:customer \[\"should be 1 to 64 ASCII letters, digits, hyphens, underscores or dots, starting with a letter or digit\"\]"
                 (record! ledger on fact))))))

(deftest a-tenant-name-follows-the-rule
  (let [tenants (system/tenants)]
    (testing "taken: 2 to 32 characters, inner hyphens, a final digit"
      (doseq [tenant ["ab" "a0" "a--b" (apply str "a" (repeat 31 "b"))]]
        (is (nil? (core/ledger-of tenants tenant)) tenant)))
    (testing "refused: too short or long, a first character not a letter, a final hyphen, anything else"
      (doseq [tenant ["" "a" (apply str "a" (repeat 32 "b")) "0ab" "-ab" "ab-" "Ab" "a_b" "a.b" "аb" "ab\n" nil]]
        (is (= :invalid (:kura/refusal (ex-data (is (thrown-with-msg? ExceptionInfo #"Refused tenant .*: a tenant's name should be"
                                                                      (core/ledger-of tenants tenant))))))
            (pr-str tenant))))))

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

(defn- discount [customer percent from until]
  {:fact :discount :customer customer :percent percent :from (date from) :until (date until)})

(deftest a-wrong-discount-is-refused
  (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic))]
    (testing "a percentage outside 1 to 100, and an end day not after the first day"
      (refused #"Refused .*:percent \[\"should be a whole percent from 1 to 100\"\].*exactly the keys \[:fact :customer :percent :from :until\]"
               (record! ledger "2026-10-02" (discount "c1" 0 "2026-11-01" "2026-12-01")))
      (refused #"Refused .*:percent \[\"should be a whole percent from 1 to 100\"\]"
               (record! ledger "2026-10-02" (discount "c1" 101 "2026-11-01" "2026-12-01")))
      (refused #":until 2026-11-01 is not after :from 2026-11-01; :until is the first day no longer covered"
               (record! ledger "2026-10-02" (discount "c1" 10 "2026-11-01" "2026-11-01"))))
    (testing "a discount for a customer not on record"
      (refused #"no customer \"nobody\" is on record; record a :sign-up first"
               (record! ledger "2026-10-02" (discount "nobody" 10 "2026-11-01" "2026-12-01"))))))

(deftest a-discount-cannot-change-an-issued-period
  (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic))
        november {:start (date "2026-11-01") :end (date "2026-12-01")}]
    (record! ledger "2026-10-02" (discount "c1" 10 "2026-10-15" "2026-11-15"))
    (issue! ledger "2026-10-02" "c1")
    (testing "November issued with 10% off: 3100 x 90% = 2790 + 279 tax"
      (is (= 3069 (:total (core/issue! ledger (date "2026-11-01") "c1" november)))))
    (testing "a new discount that would cover an issued period"
      (refused #"it would change the discount of periods from \(2026-10-01\), already issued to c1"
               (record! ledger "2026-11-02" (discount "c1" 50 "2026-10-01" "2026-10-15"))))
    (testing "a correction that would stop covering one, or change its percentage"
      (refused #"it would change the discount of periods from \(2026-11-01\), already issued to c1"
               (record! ledger "2026-11-02" (discount "c1" 10 "2026-10-15" "2026-10-20")))
      (refused #"it would change the discount of periods from \(2026-11-01\), already issued to c1"
               (record! ledger "2026-11-02" (discount "c1" 20 "2026-10-15" "2026-11-15"))))
    (testing "taken: a correction that keeps the issued periods as they were, and one for later periods"
      (record! ledger "2026-11-02" (discount "c1" 10 "2026-10-15" "2026-12-15"))
      (record! ledger "2026-11-02" (discount "c1" 100 "2026-12-01" "2027-01-01"))
      (is (= [[10 (date "2026-12-15")] [100 (date "2027-01-01")]]
             (map (juxt :percent :until) (sort-by :from (:discounts (port/knowledge ledger "c1" (:start november)
                                                                                    (date "2026-11-02"))))))))))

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
  (let [ledger (system/ledger)]
    (record! ledger "2026-09-01"
             {:fact :price :plan :basic :yen 3100 :from jan :tax-treatment :exclusive}
             {:fact :price :plan :pro :yen 6200 :from jan :tax-treatment :exclusive}
             {:fact :tax-rate :percent 10 :from jan})
    (sign-up! ledger "c1" :pro)
    (issue! ledger "2026-10-02" "c1")
    (change-plan! ledger "2026-10-20" "c1" :basic "2026-10-16")
    (refused #"Nothing to issue: c1's period from 2026-10-01 is overpaid, but no overpayment policy"
             (issue! ledger "2026-10-21" "c1"))))

(deftest a-ledger-without-a-tax-rate-neither-answers-nor-issues
  ;; a price in force, so the refusal is the tax rate's: the invoice asks for a price first
  (let [ledger (system/ledger)]
    (record! ledger "2026-09-01" {:fact :price :plan :basic :yen 3100 :from jan :tax-treatment :exclusive})
    (sign-up! ledger "c1" :basic)
    (doseq [ask [#(adjustment ledger "2026-10-02" "c1") #(issue! ledger "2026-10-02" "c1")]]
      (is (= [:conflict :tax-rate "No tax rate is in force on 2026-10-01; record one taking effect on or before it first"]
             (try (ask) (catch ExceptionInfo e [(:kura/refusal (ex-data e)) (:missing (ex-data e)) (ex-message e)])))))
    (is (empty? (port/issued-periods ledger "c1" (date "2026-10-02"))) "nothing issued")))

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

(deftest a-customer-is-on-record-from-the-day-its-sign-up-is-recorded
  (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic))]
    (is (false? (core/on-record? ledger "c1" (date "2026-09-30"))) "before its sign-up was recorded")
    (is (true? (core/on-record? ledger "c1" (date "2026-10-01"))))
    (is (false? (core/on-record? ledger "nobody" (date "2026-10-01"))))
    (record! ledger "2026-10-05" {:fact :cancellation :customer "c1" :from (date "2026-10-05") :reason :customer-request})
    (is (true? (core/on-record? ledger "c1" (date "2026-10-05"))) "a cancelled customer stays on record")))

(deftest a-history-is-read-only-for-a-customer-on-record
  (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic))]
    (is (= [:sign-up] (map :fact (core/history ledger "c1"))))
    (refused #"^no customer \"nobody\" is on record$" (core/history ledger "nobody"))
    (is (= :not-found (:kura/refusal (ex-data (try (core/history ledger "nobody") (catch ExceptionInfo e e))))))))

;; writes

(deftest which-scopes-a-fact-needs-is-decided-without-the-ledger
  (let [today (date "2026-11-20")
        missing #(core/missing-scopes %1 %2 today)
        on #(hash-map :fact :plan-change :customer "c1" :plan :pro :from (date %))]
    (is (= #{"ledger:write"} (missing #{} (on "2026-11-20"))))
    (is (= #{} (missing #{"ledger:write"} (on "2026-11-20"))))
    (is (= #{} (missing #{"ledger:write"} (on "2027-01-01"))))
    (is (= #{"ledger:backdate"} (missing #{"ledger:write"} (on "2026-11-19"))))
    (is (= #{} (missing #{"ledger:write" "ledger:backdate"} (on "2020-01-01"))))
    (is (= ["ledger:backdate" "ledger:write"] (seq (missing ["ledger:read"] (on "2026-11-19")))))
    (testing "a move reaches its :to as well as its :from"
      (is (= #{"ledger:backdate"} (missing #{"ledger:write"} {:fact :plan-change-moved :customer "c1"
                                                              :from (date "2026-12-01") :to (date "2026-11-01")}))))
    (testing "a withdrawal of a cancellation already in effect reaches back"
      (is (= #{"ledger:backdate"} (missing #{"ledger:write"} {:fact :cancellation-withdrawn :customer "c1" :from (date "2026-11-19")})))
      (is (= #{} (missing #{"ledger:write"} {:fact :cancellation-withdrawn :customer "c1" :from today}))))
    (testing "a date that is not one is left to the shape check, which refuses the fact"
      (is (= #{} (missing #{"ledger:write"} {:fact :sign-up :plan :basic :from "yesterday"}))))
    (testing "reading a customer's history needs ledger:audit and only it, on no day"
      (is (= #{"ledger:audit"} (core/missing-scopes #{"ledger:write" "ledger:backdate" "ledger:issue" "ledger:rules"} :audit nil)))
      (is (= #{} (core/missing-scopes #{"ledger:audit"} :audit nil)))
      (is (= [#{"ledger:audit"} #{}] (map #(core/missing-scopes % :audit-rules nil) [#{"ledger:rules"} #{"ledger:audit"}]))
          "and so does reading the rules'")
      (is (= #{"ledger:write"} (missing #{"ledger:audit"} (on "2026-11-20"))) "and it records nothing"))))

(deftest a-new-customer-id-is-cus-and-a-ulid
  (let [at (fn [ms] (java.time.Clock/fixed (java.time.Instant/ofEpochMilli ms) java.time.ZoneOffset/UTC))
        id (core/new-customer-id (at 1469918176385) (java.security.SecureRandom.))]
    (testing "its first ten characters are the millisecond, as in the ULID spec's example 01ARYZ6S41"
      (is (= "cus_01ARYZ6S41" (subs id 0 14))))
    (is (re-matches (last core/CustomerId) id))
    (is (every? #(re-matches #"cus_[0-7][0-9A-HJKMNP-TV-Z]{25}" %)
                (repeatedly 1000 #(core/new-customer-id (at (System/currentTimeMillis)) (java.security.SecureRandom.)))))
    (testing "the largest millisecond a ULID holds still starts with 7"
      (is (= "cus_7ZZZZZZZZZ" (subs (core/new-customer-id (at (dec (bit-shift-left 1 48))) (java.util.Random. 1)) 0 14))))))

(defn- slow
  "The ledger, answering `knowledge` after a pause, so that two writers both ask before either writes."
  [ledger]
  (reify port/Ledger
    (knowledge [_ c s k] (Thread/sleep 200) (port/knowledge ledger c s k))
    (record! [_ on facts] (port/record! ledger on facts))
    (record-issued! [_ on c s a d] (port/record-issued! ledger on c s a d))
    (issued-periods [_ c k] (port/issued-periods ledger c k))
    (alone [_ f] (port/alone ledger f))
    (sign-up-under [_ k] (Thread/sleep 200) (port/sign-up-under ledger k))
    (record-sign-up! [_ on fact k details] (port/record-sign-up! ledger on fact k details))))

(deftest two-writers-at-once-cannot-both-pass-a-check-only-one-should-pass
  ;; two moves onto one free day: each alone is taken; together, the second must find the day taken
  ;; each writer opens the tenant apart, as two requests do, so they share the lock only if the
  ;; binding gives both the same ledger
  (let [tenants (system/tenants)
        ;; prices first: a plan needs one in force to sign up or change to
        base (doto (core/create-tenant! tenants "ab")
               (core/record! (date "2026-09-01") [{:fact :price :plan :basic :yen 3100 :from (date "2026-01-01") :tax-treatment :exclusive}
                                                  {:fact :price :plan :pro :yen 6200 :from (date "2026-01-01") :tax-treatment :exclusive}])
               (sign-up! "c1" :basic)
               (change-plan! "2026-10-01" "c1" :pro "2026-10-15"))
        move #(future (try (record! (slow (core/ledger-of tenants "ab")) "2026-10-02"
                                    {:fact :plan-change-moved :customer "c1" :from (date %) :to (date "2026-10-20")})
                           :recorded
                           (catch ExceptionInfo e (:kura/refusal (ex-data e)))))
        results [(move "2026-10-01") (move "2026-10-15")]]
    (is (= #{:recorded :conflict} (set (map deref results))))
    (is (= 2 (count (set (map :from (:changes (port/knowledge base "c1" (date "2026-10-01") (date "2026-10-02"))))))) "no day holds two plan changes")
    (testing "two opens of one tenant are one ledger"
      (is (= (core/ledger-of tenants "ab") (core/ledger-of tenants "ab"))))))

(deftest a-sign-up-sent-twice-at-once-under-one-key-is-one-customer
  ;; each request opens the tenant apart; the question for the key is slow, so both ask before either writes
  (let [tenants (doto (system/tenants) (core/create-tenant! "ab"))
        ;; a price first: a plan needs one in force to sign up
        _ (core/record! (core/ledger-of tenants "ab") (date "2026-09-01")
                        [{:fact :price :plan :basic :yen 3100 :from (date "2026-01-01") :tax-treatment :exclusive}])
        today (date "2026-10-01")
        n (atom 0)
        new-id #(format "cus_01JF3R%020d" (swap! n inc))
        send #(future (core/sign-up! (slow (core/ledger-of tenants "ab")) today new-id {:plan :basic :from today} "k1" #{"ledger:write" "ledger:backdate"}))
        answers (mapv deref [(send) (send)])
        ledger (core/ledger-of tenants "ab")]
    (is (apply = answers) "the same answer to both")
    (is (= 1 (count (filter #(core/on-record? ledger % today) ["cus_01JF3R00000000000000000001" "cus_01JF3R00000000000000000002"])))
        "one customer of the two ids made")))

(deftest month-end-follows-the-anchor-day-as-stripe-bills
  (let [ends (fn [anchor start n] (take n (iterate #(core/month-end anchor %) (date start))))]
    (is (= (map date ["2026-01-31" "2026-02-28" "2026-03-31" "2026-04-30" "2026-05-31"]) (ends 31 "2026-01-31" 5)))
    (is (= (map date ["2026-01-30" "2026-02-28" "2026-03-30" "2026-04-30" "2026-05-30"]) (ends 30 "2026-01-30" 5)))
    (is (= (map date ["2026-01-29" "2026-02-28" "2026-03-29"]) (ends 29 "2026-01-29" 3)))
    (is (= (map date ["2028-01-31" "2028-02-29" "2028-03-31"]) (ends 31 "2028-01-31" 3)) "a leap year's February")
    (is (= (map date ["2028-01-29" "2028-02-29" "2028-03-29"]) (ends 29 "2028-01-29" 3)))
    (testing "anchors 1 to 28, a day off the anchor's schedule and no anchor at all are one month by plusMonths"
      (is (empty? (for [anchor (cons nil (range 1 32))
                        ;; 800 days from November 2027: every month length, a leap February among them
                        ^java.time.LocalDate start (take 800 (iterate #(.plusDays ^java.time.LocalDate % 1) (date "2027-11-01")))
                        :let [day (.getDayOfMonth start)]
                        :when (or (nil? anchor) (<= anchor 28)
                                  (not (or (= anchor day) (and (= day (.lengthOfMonth start)) (< day anchor)))))
                        :when (not= (.plusMonths start 1) (core/month-end anchor start))]
                    [anchor start]))))))

(deftest a-month-from-the-31st-returns-to-the-months-end-after-a-short-month
  (let [ledger (ledger-with-rules)
        on (date "2026-09-01")
        issue! #(core/issue! ledger on "m" {:start (date %1) :end (date %2)})]
    (core/record! ledger on [{:fact :sign-up :customer "m" :plan :basic :from (date "2026-01-31")}])
    (is (= 3410 (:total (issue! "2026-01-31" "2026-02-28"))))
    (testing "the 28th to the 28th is not one month for an anchor of 31: refused, naming the end"
      (let [e (is (thrown? clojure.lang.ExceptionInfo (issue! "2026-02-28" "2026-03-28")))]
        (is (= [:invalid 31 (date "2026-03-31")] ((juxt :kura/refusal :anchor-day :end) (ex-data e))))
        (is (re-find #"one month from 2026-02-28 ends on 2026-03-31 for this customer, whose anchor day is 31" (ex-message e)))))
    (is (= 3410 (:total (issue! "2026-02-28" "2026-03-31"))) "a month of 31 days costs a month")
    (testing "15 March to 15 April overlaps the period from 28 February, which ends on 31 March"
      (let [e (is (thrown? clojure.lang.ExceptionInfo (issue! "2026-03-15" "2026-04-15")))]
        (is (= [:conflict [(date "2026-02-28")]] ((juxt :kura/refusal :overlapping) (ex-data e)))))
      (is (= :conflict (:kura/refusal (ex-data (is (thrown? clojure.lang.ExceptionInfo (issue! "2026-03-29" "2026-04-29"))))))
          "and so does 29 March to 29 April, inside it only by the anchor"))
    (is (= 3410 (:total (issue! "2026-03-31" "2026-04-30"))))
    (is (= #{(date "2026-01-31") (date "2026-02-28") (date "2026-03-31")} (port/issued-periods ledger "m" on)))
    (testing "what is owed for a period asks the same rule"
      (is (= :invalid (:kura/refusal (ex-data (is (thrown? clojure.lang.ExceptionInfo
                                                           (core/owed-for-month ledger "m" {:start (date "2026-04-30") :end (date "2026-05-30")} on)))))))
      (is (= 3410 (:total (core/owed-for-month ledger "m" {:start (date "2026-04-30") :end (date "2026-05-31")} on)))))))

(deftest the-anchor-moves-with-the-sign-up-until-the-first-issue
  (let [ledger (ledger-with-rules)
        on (date "2026-09-01")
        issue! #(core/issue! ledger on "m" {:start (date %1) :end (date %2)})
        move! #(core/record! ledger on [{:fact :plan-change-moved :customer "m" :from (date %1) :to (date %2)}])]
    (core/record! ledger on [{:fact :sign-up :customer "m" :plan :basic :from (date "2026-01-31")}])
    (move! "2026-01-31" "2026-01-30")
    (is (nil? (:anchor-day (port/knowledge ledger "m" (date "2026-01-30") on))) "nothing recorded before an issue")
    (is (thrown? clojure.lang.ExceptionInfo (issue! "2026-02-28" "2026-03-31")) "no longer an anchor of 31")
    (is (= 3410 (:total (issue! "2026-01-30" "2026-02-28"))))
    (is (= 30 (:anchor-day (port/knowledge ledger "m" (date "2026-02-28") on))) "the first issue records it")
    (move! "2026-01-30" "2026-01-20")
    (testing "a move after it leaves the anchor where it was"
      (is (= 3410 (:total (issue! "2026-02-28" "2026-03-30"))))
      (is (= 30 (:anchor-day (port/knowledge ledger "m" (date "2026-03-30") on)))))))

(deftest the-largest-price-stays-exact-and-inside-a-long
  ;; a price is at most 1,000,000,000 yen a month. The worst case of one period: two
  ;; plans at the bound split by a change, tax at 100%, every line rounded; the exact amounts
  ;; are ratios until one rounding step, and a period's total is at most about 2,000,000,000
  (let [ledger (system/ledger)
        on (date "2026-09-01")
        oct {:start (date "2026-10-01") :end (date "2026-11-01")}]
    (core/record! ledger on [{:fact :price :plan :basic :yen 999999999 :from (date "2026-01-01") :tax-treatment :exclusive}
                             {:fact :price :plan :pro :yen 1000000000 :from (date "2026-01-01") :tax-treatment :exclusive}
                             {:fact :tax-rate :percent 100 :from (date "2026-01-01")}
                             {:fact :policy :plan :basic :on-overpayment :carry-credit :from (date "2026-01-01")}])
    (core/record! ledger (date "2026-10-01") [{:fact :sign-up :customer "c1" :plan :basic :from (date "2026-10-01")}])
    (core/record! ledger (date "2026-10-01") [{:fact :plan-change :customer "c1" :plan :pro :from (date "2026-10-15")}])
    (let [{:keys [invoice]} (:because (core/owed-as-known ledger "c1" oct (date "2026-10-01")))]
      (is (= [451612903 548387097] (map :amount (:lines invoice))) "999,999,999 x 14/31 and 1,000,000,000 x 17/31, rounded half up")
      (is (= [1000000000 1000000000 2000000000] ((juxt :subtotal :tax :total) invoice))))
    (testing "with a 1% discount, issued, then the price of Pro corrected to 0: an overpayment carried as credit, exact"
      (core/record! ledger (date "2026-10-01") [{:fact :discount :customer "c1" :percent 1 :from (date "2026-10-01") :until (date "2026-11-01")}])
      (let [issued (core/issue! ledger (date "2026-10-01") "c1" oct)]
        (is (= [447096774 542903226] (map :amount (get-in issued [:because :invoice :lines]))))
        (is (= [990000000 990000000 1980000000 :charge] ((juxt :subtotal :tax :total :action) issued))))
      (core/record! ledger (date "2026-10-02") [{:fact :price :plan :pro :yen 0 :from (date "2026-01-01") :tax-treatment :exclusive}])
      (let [credit (core/issue! ledger (date "2026-10-02") "c1" oct)]
        (is (= [-542903226 -542903226 -1085806452 :carry-credit] ((juxt :subtotal :tax :total :action) credit)))))
    (testing "a price above the bound is refused for every caller"
      (is (= :invalid (:kura/refusal (ex-data (is (thrown? clojure.lang.ExceptionInfo
                                                           (core/record! ledger (date "2026-10-02")
                                                                         [{:fact :price :plan :max :yen 1000000001 :from (date "2026-12-01") :tax-treatment :exclusive}]))))))))
    (testing "a price below zero is refused for every caller"
      (is (= :invalid (:kura/refusal (ex-data (is (thrown? clojure.lang.ExceptionInfo
                                                           (core/record! ledger (date "2026-10-02")
                                                                         [{:fact :price :plan :max :yen -1 :from (date "2026-12-01") :tax-treatment :exclusive}]))))))))))

;; no customer on a plan without a price

(defn- refusal
  "The refusal's kind and message when recording the facts on the date, or :recorded."
  [ledger on facts]
  (try (core/record! ledger (date on) facts) :recorded
       (catch ExceptionInfo e [(:kura/refusal (ex-data e)) (ex-message e)])))

(defn- price [plan from] {:fact :price :plan plan :yen 3100 :from (date from) :tax-treatment :exclusive})
(defn- customer-facts [ledger c] (:changes (port/knowledge ledger c (date "2026-10-01") (date "2026-12-31"))))

(deftest a-plan-without-a-price-on-the-first-day-takes-no-customer
  (let [ledger (system/ledger)]
    (core/record! ledger (date "2026-09-01") [(price :basic "2026-01-01") (price :pro "2026-10-15")])
    (testing "a sign-up to a plan with no price at all, or none yet on its first day: a conflict naming both, nothing recorded"
      (is (= [:conflict "Refused {:fact :sign-up, :customer \"c1\", :plan :team, :from 2026-10-01}: No price for plan :team is in force on 2026-10-01; record one taking effect on or before it first"]
             (refusal ledger "2026-10-01" [{:fact :sign-up :customer "c1" :plan :team :from (date "2026-10-01")}])))
      (is (= :conflict (first (refusal ledger "2026-10-01" [{:fact :sign-up :customer "c1" :plan :pro :from (date "2026-10-14")}]))))
      (is (empty? (customer-facts ledger "c1"))))
    (testing "a price from the very day counts"
      (is (= :recorded (refusal ledger "2026-10-01" [{:fact :sign-up :customer "c1" :plan :pro :from (date "2026-10-15")}]))))
    (testing "a plan change too"
      (is (= :recorded (refusal ledger "2026-10-01" [{:fact :sign-up :customer "c2" :plan :basic :from (date "2026-10-01")}])))
      (is (= [:conflict "Refused {:fact :plan-change, :customer \"c2\", :plan :pro, :from 2026-10-10}: No price for plan :pro is in force on 2026-10-10; record one taking effect on or before it first"]
             (refusal ledger "2026-10-02" [{:fact :plan-change :customer "c2" :plan :pro :from (date "2026-10-10")}])))
      (is (= :recorded (refusal ledger "2026-10-02" [{:fact :plan-change :customer "c2" :plan :pro :from (date "2026-10-20")}]))))
    (testing "a move: the moved change's plan needs a price on the day it moves to"
      (is (= [:conflict "Refused {:fact :plan-change-moved, :customer \"c2\", :from 2026-10-20, :to 2026-10-12}: No price for plan :pro is in force on 2026-10-12; record one taking effect on or before it first"]
             (refusal ledger "2026-10-03" [{:fact :plan-change-moved :customer "c2" :from (date "2026-10-20") :to (date "2026-10-12")}])))
      (is (= #{(date "2026-10-01") (date "2026-10-20")} (set (map :from (customer-facts ledger "c2")))) "nothing moved")
      (is (= :recorded (refusal ledger "2026-10-03" [{:fact :plan-change-moved :customer "c2" :from (date "2026-10-20") :to (date "2026-10-15")}]))))
    (testing "the price is checked after the customer is: a plan change for a customer not on record is still not-found"
      (is (= :not-found (first (refusal ledger "2026-10-03" [{:fact :plan-change :customer "nobody" :plan :team :from (date "2026-10-10")}])))))))

(deftest a-price-in-the-same-list-counts-wherever-it-stands
  (let [ledger (system/ledger)]
    (is (= :recorded (refusal ledger "2026-10-01" [{:fact :sign-up :customer "c1" :plan :team :from (date "2026-10-01")}
                                                   (price :team "2026-10-01")]))
        "the sign-up before its price in the list")
    (is (= :recorded (refusal ledger "2026-10-01" [(price :lite "2026-09-01")
                                                   {:fact :sign-up :customer "c2" :plan :lite :from (date "2026-10-01")}])))
    (testing "a listed price from a later day does not count"
      (is (= :conflict (first (refusal ledger "2026-10-02" [{:fact :sign-up :customer "c3" :plan :max :from (date "2026-10-02")}
                                                            (price :max "2026-10-03")])))))
    (testing "a plan change meets the sign-up ahead of it in the list"
      (is (= :recorded (refusal ledger "2026-10-02" [{:fact :sign-up :customer "c4" :plan :team :from (date "2026-10-02")}
                                                     {:fact :plan-change :customer "c4" :plan :lite :from (date "2026-10-10")}]))))))

(defn- priceless
  "The ledger, knowing no price: as if the plan had lost its price after a sign-up."
  [ledger]
  (reify port/Ledger
    (knowledge [_ c s k] (dissoc (port/knowledge ledger c s k) :prices))
    (record! [_ on facts] (port/record! ledger on facts))
    (record-issued! [_ on c s a d] (port/record-issued! ledger on c s a d))
    (issued-periods [_ c k] (port/issued-periods ledger c k))
    (alone [_ f] (port/alone ledger f))
    (sign-up-under [_ k] (port/sign-up-under ledger k))
    (record-sign-up! [_ on fact k details] (port/record-sign-up! ledger on fact k details))))

(deftest a-retry-under-its-key-is-answered-before-the-price-is-asked
  (let [ledger (doto (system/ledger) (core/record! (date "2026-09-01") [(price :basic "2026-01-01")]))
        on (date "2026-10-01")
        scopes #{"ledger:write" "ledger:backdate"}
        new-id (let [n (atom 0)] #(format "cus_01JF3R%020d" (swap! n inc)))
        first-time (core/sign-up! ledger on new-id {:plan :basic :from on} "k1" scopes)]
    (is (= first-time (core/sign-up! (priceless ledger) on new-id {:plan :basic :from on} "k1" scopes))
        "the retry is answered as the first time, though no price is known now")
    (is (= :conflict (:kura/refusal (ex-data (is (thrown? ExceptionInfo (core/sign-up! (priceless ledger) on new-id {:plan :basic :from on} "k2" scopes))))))
        "a new sign-up under another key is checked")))

(deftest a-move-sent-again-is-refused-unless-a-plan-change-is-back-on-its-day
  (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic) (change-plan! "2026-10-02" "c1" :pro "2026-10-15"))
        move {:fact :plan-change-moved :customer "c1" :from (date "2026-10-15") :to (date "2026-10-20")}
        days #(set (map :from (customer-facts ledger "c1")))]
    (is (= :recorded (refusal ledger "2026-10-02" [move])))
    (testing "sent again: no plan change is on its :from any more, so nothing moves"
      (let [[kind message] (refusal ledger "2026-10-02" [move])]
        (is (= :conflict kind))
        (is (re-find #"c1 has no plan change from 2026-10-15 to move" message)))
      (is (= #{(date "2026-10-01") (date "2026-10-20")} (days))))
    (testing "sent again after the plan change was moved back: it is moved again"
      (is (= :recorded (refusal ledger "2026-10-03" [{:fact :plan-change-moved :customer "c1" :from (date "2026-10-20") :to (date "2026-10-15")}])))
      (is (= :recorded (refusal ledger "2026-10-03" [move])))
      (is (= #{(date "2026-10-01") (date "2026-10-20")} (days))))))

(def ^:private november {:start (date "2026-11-01") :end (date "2026-12-01")})
(defn- owed [ledger on period]
  (let [{:keys [total action] {:keys [invoice]} :because} (core/owed-as-known ledger "c1" period (date on))]
    [(mapv (juxt :plan :days) (:lines invoice)) total action]))
(def ^:private cancelled-on-20-october {:fact :cancellation :customer "c1" :from (date "2026-10-20") :reason :customer-request})
(def ^:private final
  ", and a cancellation is final: a plan change, or either day of a move, is dated before it; withdraw the cancellation if the customer goes on without a gap, or sign them up again as a new customer")

(deftest a-plan-change-on-or-after-a-cancellation-is-refused
  (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic))]
    (record! ledger "2026-10-03" cancelled-on-20-october)
    (is (= [:conflict (str "Refused {:fact :plan-change, :customer \"c1\", :plan :pro, :from 2026-10-25}: c1 is cancelled from 2026-10-20" final)]
           (refusal ledger "2026-10-04" [{:fact :plan-change :customer "c1" :plan :pro :from (date "2026-10-25")}])))
    (is (= :conflict (first (refusal ledger "2026-10-04" [{:fact :plan-change :customer "c1" :plan :pro :from (date "2026-10-20")}])))
        "the cancellation's own day too")
    (is (= [[] 0 :none] (owed ledger "2026-10-04" november)))
    (testing "one dated before the cancellation is taken: it leaves the customer cancelled"
      (is (= :recorded (refusal ledger "2026-10-04" [{:fact :plan-change :customer "c1" :plan :pro :from (date "2026-10-15")}])))
      (is (= [[[:basic 14] [:pro 17]] 5280 :charge] (owed ledger "2026-10-04" october)) "October: 1400 + 3400 + 480")
      (is (= [[] 0 :none] (owed ledger "2026-10-04" november))))))

(deftest a-plan-change-moved-across-a-cancellation-is-refused
  ;; a date correction never starts or stops billing: either direction across the cancellation's day is refused
  (let [move (fn [from to] {:fact :plan-change-moved :customer "c1" :from (date from) :to (date to)})]
    (testing "from before the cancellation's day to it or after it: November stays nothing"
      (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic) (change-plan! "2026-10-02" "c1" :pro "2026-10-15"))]
        (record! ledger "2026-10-03" cancelled-on-20-october)
        (is (= [:conflict (str "Refused {:fact :plan-change-moved, :customer \"c1\", :from 2026-10-15, :to 2026-10-25}: c1 is cancelled from 2026-10-20" final)]
               (refusal ledger "2026-10-04" [(move "2026-10-15" "2026-10-25")])))
        (is (= :conflict (first (refusal ledger "2026-10-04" [(move "2026-10-15" "2026-10-20")]))))
        (is (= [[[:basic 14] [:pro 17]] 5280 :charge] (owed ledger "2026-10-04" october)) "October: 1400 + 3400 + 480")
        (is (= [[] 0 :none] (owed ledger "2026-10-04" november)))))
    (testing "from after the cancellation's day to before it, in a record stored before a cancellation was final: November stays Pro"
      (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic))]
        (port/record! ledger (date "2026-10-03") [cancelled-on-20-october {:fact :plan-change :customer "c1" :plan :pro :from (date "2026-10-25")}])
        (is (= [[[:pro 30]] 6820 :charge] (owed ledger "2026-10-03" november)) "read as a return, as before")
        (is (= [:conflict (str "Refused {:fact :plan-change-moved, :customer \"c1\", :from 2026-10-25, :to 2026-10-15}: c1 is cancelled from 2026-10-20" final)]
               (refusal ledger "2026-10-04" [(move "2026-10-25" "2026-10-15")])))
        (is (= [[[:pro 30]] 6820 :charge] (owed ledger "2026-10-04" november)))))))

(deftest a-cancellation-on-or-before-a-plan-change-is-refused
  ;; same day too: a plan change on the cancellation's day would stay in force
  (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic) (change-plan! "2026-10-02" "c1" :pro "2026-10-15"))
        cancellation (fn [from] {:fact :cancellation :customer "c1" :from (date from) :reason :customer-request})]
    (is (= [:conflict "Refused {:fact :cancellation, :customer \"c1\", :from 2026-10-15, :reason :customer-request}: c1 has plan changes from (2026-10-15), and a cancellation dated on or before a plan change would leave it in force; a cancellation is dated after the customer's last plan change"]
           (refusal ledger "2026-10-03" [(cancellation "2026-10-15")])))
    (is (= [:conflict "Refused {:fact :cancellation, :customer \"c1\", :from 2026-09-30, :reason :customer-request}: c1 has plan changes from (2026-10-01 2026-10-15), and a cancellation dated on or before a plan change would leave it in force; a cancellation is dated after the customer's last plan change"]
           (refusal ledger "2026-10-03" [(cancellation "2026-09-30")]))
        "before the sign-up")
    (is (empty? (:cancellations (port/knowledge ledger "c1" (:start october) (date "2026-10-03")))))
    (is (= :recorded (refusal ledger "2026-10-03" [(cancellation "2026-10-16")])))))

(deftest a-sign-up-for-a-customer-on-record-is-refused
  (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic))
        sign-up {:fact :sign-up :customer "c1" :plan :pro :from (date "2026-10-25")}]
    (is (= [:conflict "Refused {:fact :sign-up, :customer \"c1\", :plan :pro, :from 2026-10-25}: c1 is already on record, from 2026-10-01; a sign-up makes a new customer, under a new id"]
           (refusal ledger "2026-10-02" [sign-up])))
    (testing "after a cancellation too"
      (record! ledger "2026-10-03" cancelled-on-20-october)
      (is (= :conflict (first (refusal ledger "2026-10-03" [sign-up])))))
    (is (= [(date "2026-10-01")] (map :from (customer-facts ledger "c1"))))))

(def ^:private december {:start (date "2026-12-01") :end (date "2027-01-01")})
(defn- withdrawal [from] {:fact :cancellation-withdrawn :customer "c1" :from (date from)})
(defn- cancellations [ledger on] (map #(dissoc % :id) (:cancellations (port/knowledge ledger "c1" (:start november) (date on)))))

(deftest a-withdrawal-names-a-cancellation-on-record
  (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic))]
    (is (= [:conflict "Refused {:fact :cancellation-withdrawn, :customer \"c1\", :from 2026-10-20}: c1 has no cancellation from 2026-10-20 to withdraw"]
           (refusal ledger "2026-10-02" [(withdrawal "2026-10-20")])))
    (is (= [:not-found "Refused {:fact :cancellation-withdrawn, :customer \"c9\", :from 2026-10-20}: no customer \"c9\" is on record; record a :sign-up first"]
           (refusal ledger "2026-10-02" [(assoc (withdrawal "2026-10-20") :customer "c9")])))
    (record! ledger "2026-10-03" cancelled-on-20-october)
    (is (= [:conflict "Refused {:fact :cancellation-withdrawn, :customer \"c1\", :from 2026-10-21}: c1 has no cancellation from 2026-10-21 to withdraw; its cancellations are from (2026-10-20)"]
           (refusal ledger "2026-10-04" [(withdrawal "2026-10-21")]))
        "another day: the message names the days on record")
    (is (= :recorded (refusal ledger "2026-10-04" [(withdrawal "2026-10-20")])))
    (testing "sent again: no cancellation is on its day any more, so nothing is withdrawn"
      (is (= :conflict (first (refusal ledger "2026-10-04" [(withdrawal "2026-10-20")])))))
    (testing "sent again after a cancellation is recorded on that day again: it is withdrawn again"
      (record! ledger "2026-10-05" cancelled-on-20-october)
      (is (= [[] 0 :none] (owed ledger "2026-10-05" november)))
      (is (= :recorded (refusal ledger "2026-10-06" [(withdrawal "2026-10-20")])))
      (is (= [[[:basic 30]] 3410 :charge] (owed ledger "2026-10-06" november))))))

(deftest a-withdrawal-listed-with-a-cancellation-of-its-day-is-refused
  ;; one list is one write: the cancellation's datoms would be retracted and asserted at once
  (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic))
        corrected (assoc cancelled-on-20-october :reason :policy-violation)]
    (record! ledger "2026-10-03" cancelled-on-20-october)
    (is (= [:conflict "Refused {:fact :cancellation, :customer \"c1\", :from 2026-10-20, :reason :policy-violation}: {:fact :cancellation-withdrawn, :customer \"c1\", :from 2026-10-20} ahead of it in the same list names [:cancellation \"c1\" 2026-10-20] too, and one write cannot hold both; send them as separate writes"]
           (refusal ledger "2026-10-04" [(withdrawal "2026-10-20") corrected])))
    (is (= :conflict (first (refusal ledger "2026-10-04" [corrected (withdrawal "2026-10-20")]))) "in either order")
    (is (= [{:from (date "2026-10-20") :reason :customer-request :recorded (date "2026-10-03")}] (cancellations ledger "2026-10-04"))
        "nothing recorded")
    (testing "as two writes, on one day: withdrawn, then cancelled again"
      (is (= :recorded (refusal ledger "2026-10-04" [(withdrawal "2026-10-20")])))
      (is (= :recorded (refusal ledger "2026-10-04" [corrected])))
      (is (= [{:from (date "2026-10-20") :reason :policy-violation :recorded (date "2026-10-04")}] (cancellations ledger "2026-10-04"))))
    (testing "with a cancellation of another day, one list is taken"
      (is (= :recorded (refusal ledger "2026-10-05" [(withdrawal "2026-10-20") (assoc cancelled-on-20-october :from (date "2026-10-31"))])))
      (is (= [(date "2026-10-31")] (map :from (cancellations ledger "2026-10-05")))))))

(deftest after-a-withdrawal-the-id-goes-on
  (testing "plan changes and moves on or after the withdrawn cancellation's day, then a new cancellation"
    (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic))]
      (record! ledger "2026-10-03" cancelled-on-20-october)
      (record! ledger "2026-10-04" (withdrawal "2026-10-20"))
      (is (= :recorded (refusal ledger "2026-10-05" [{:fact :plan-change :customer "c1" :plan :pro :from (date "2026-10-25")}])))
      (is (= :recorded (refusal ledger "2026-10-05" [{:fact :plan-change-moved :customer "c1" :from (date "2026-10-25") :to (date "2026-10-20")}])))
      (is (= [[[:basic 19] [:pro 12]] 4730 :charge] (owed ledger "2026-10-05" october)) "October: 1900 + 2400 + 430")
      (is (= [[[:pro 30]] 6820 :charge] (owed ledger "2026-10-05" november)))
      (is (= :recorded (refusal ledger "2026-10-06" [(assoc cancelled-on-20-october :from (date "2026-11-15"))])))
      (is (= [[[:pro 30]] 6820 :charge] (owed ledger "2026-10-06" november)) "kept whole: the cancellation is inside it")
      (is (= [[] 0 :none] (owed ledger "2026-10-06" december)))))
  (testing "a cancellation on the wrong day is put right by withdrawing it, then cancelling on the right day"
    (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic))]
      (record! ledger "2026-10-03" cancelled-on-20-october)
      (is (= [[] 0 :none] (owed ledger "2026-10-03" november)))
      (record! ledger "2026-10-04" (withdrawal "2026-10-20"))
      (record! ledger "2026-10-04" (assoc cancelled-on-20-october :from (date "2026-11-15")))
      (is (= [[[:basic 30]] 3410 :charge] (owed ledger "2026-10-04" november)))
      (is (= [[] 0 :none] (owed ledger "2026-10-04" december)))
      (is (= [[] 0 :none] (owed ledger "2026-10-03" november)) "as known before, the wrong day stands"))))

;; one list against its facts sent one by one

(def ^:private day "2026-10-05")
(defn- pc [c plan from] {:fact :plan-change :customer c :plan plan :from (date from)})
(defn- mv [c from to] {:fact :plan-change-moved :customer c :from (date from) :to (date to)})
(defn- cancel [c from reason] {:fact :cancellation :customer c :from (date from) :reason reason})
(defn- withdraw [c from] {:fact :cancellation-withdrawn :customer c :from (date from)})

(defn- base!
  "c1 signed up on Basic from 1 October, on Pro from the 15th, cancelled from the 20th when asked;
  all recorded on `day`, so many customers can share one ledger."
  [ledger c1 cancelled?]
  (doto ledger
    (core/record! (date day) (cond-> [{:fact :sign-up :customer c1 :plan :basic :from (date "2026-10-01")} (pc c1 :pro "2026-10-15")]
                               cancelled? (conj (cancel c1 "2026-10-20" :customer-request))))))

(defn- record-of
  "What is on record for the customers as known on `day`, and the rules, without ids and stamps."
  [ledger & customers]
  (for [c customers]
    (-> (port/knowledge ledger c (date "2026-10-01") (date day))
        (select-keys [:changes :cancellations :discounts :prices :tax-rates :policies :roundings])
        (update-vals #(set (map (fn [x] (dissoc x :id :recorded :recorded-by)) %))))))

(deftest a-list-is-checked-as-its-facts-sent-one-by-one
  (testing "a plan change after a cancellation ahead of it in the list is refused, as the second of two writes is"
    (let [ledger (doto (ledger-with-rules) (sign-up! "c1" :basic))
          facts [cancelled-on-20-october (pc "c1" :pro "2026-10-25")]
          refused [:conflict (str "Refused {:fact :plan-change, :customer \"c1\", :plan :pro, :from 2026-10-25}: c1 is cancelled from 2026-10-20" final)]]
      (is (= refused (refusal ledger day facts)))
      (is (= [] (cancellations ledger day)) "nothing recorded")
      (is (= [:recorded refused] (map #(refusal ledger day [%]) facts)) "as two writes")))
  (testing "a plan change on the day a move ahead of it takes a plan change to: one natural key, refused as separate writes"
    (let [ledger (base! (ledger-with-rules) "c1" false)
          before (record-of ledger "c1")
          facts [(mv "c1" "2026-10-15" "2026-10-18") (pc "c1" :basic "2026-10-18")]]
      (is (= [:conflict "Refused {:fact :plan-change, :customer \"c1\", :plan :basic, :from 2026-10-18}: {:fact :plan-change-moved, :customer \"c1\", :from 2026-10-15, :to 2026-10-18} ahead of it in the same list names [:plan-change \"c1\" 2026-10-18] too, and one write cannot hold both; send them as separate writes"]
             (refusal ledger day facts)))
      (is (= before (record-of ledger "c1")) "nothing recorded")
      (is (= [:recorded :recorded] (map #(refusal ledger day [%]) facts)) "as two writes: the moved plan change corrected")
      (is (= [[:basic (date "2026-10-01")] [:basic (date "2026-10-18")]] (sort (map (juxt :plan :from) (customer-facts ledger "c1")))))))
  (testing "what the facts ahead leave counts: a sign-up and a plan change; a withdrawal and a plan change after its day"
    (let [ledger (base! (ledger-with-rules) "c1" true)]
      (is (= :recorded (refusal ledger day [{:fact :sign-up :customer "c2" :plan :basic :from (date "2026-10-01")} (pc "c2" :pro "2026-10-10")
                                            (withdraw "c1" "2026-10-20") (pc "c1" :basic "2026-10-25")])))
      (is (= [#{(date "2026-10-01") (date "2026-10-10")} #{(date "2026-10-01") (date "2026-10-15") (date "2026-10-25")}]
             (map #(set (map :from (customer-facts ledger %))) ["c2" "c1"])))
      (is (= [] (cancellations ledger day))))))

(def ^:private separate-writes
  "Lists whose facts, sent one by one, are each recorded, but which one write cannot hold."
  [["a plan change corrected, then moved" [(pc "c1" :basic "2026-10-15") (mv "c1" "2026-10-15" "2026-10-18")]]
   ["a plan change moved, then one recorded on its old day" [(mv "c1" "2026-10-15" "2026-10-18") (pc "c1" :basic "2026-10-15")]]
   ["a plan change moved, then moved again" [(mv "c1" "2026-10-15" "2026-10-18") (mv "c1" "2026-10-18" "2026-10-19")]]
   ["a plan change corrected twice" [(pc "c1" :basic "2026-10-18") (pc "c1" :pro "2026-10-18")]]
   ["a sign-up, then its plan corrected" [{:fact :sign-up :customer "c2" :plan :basic :from (date "2026-10-01")} (pc "c2" :pro "2026-10-01")]]
   ["a sign-up, then moved" [{:fact :sign-up :customer "c2" :plan :basic :from (date "2026-10-01")} (mv "c2" "2026-10-01" "2026-10-03")]]
   ["a cancellation, then withdrawn" [(withdraw "c1" "2026-10-20") (cancel "c1" "2026-10-25" :customer-request) (withdraw "c1" "2026-10-25")]]
   ["a cancellation corrected, then withdrawn" [(cancel "c1" "2026-10-20" :policy-violation) (withdraw "c1" "2026-10-20")]]
   ["a cancellation withdrawn, then recorded again" [(withdraw "c1" "2026-10-20") (cancel "c1" "2026-10-20" :customer-request)]]
   ["a cancellation corrected twice" [(cancel "c1" "2026-10-20" :policy-violation) (cancel "c1" "2026-10-20" :customer-request)]]
   ["a discount corrected twice" [(discount "c1" 10 "2026-10-01" "2026-11-01") (discount "c1" 20 "2026-10-01" "2026-11-01")]]
   ["a price corrected twice" [(price :team "2026-11-01") (assoc (price :team "2026-11-01") :yen 3200)]]
   ["a policy corrected twice" [{:fact :policy :plan :team :on-overpayment :refund :from (date "2026-11-01")}
                                {:fact :policy :plan :team :on-overpayment :carry-credit :from (date "2026-11-01")}]]
   ["a tax rate corrected twice" [{:fact :tax-rate :percent 8 :from (date "2026-11-01")} {:fact :tax-rate :percent 9 :from (date "2026-11-01")}]]
   ["a rounding rule corrected twice" [{:fact :rounding :mode :up :tax-level :per-line :from (date "2026-11-01")}
                                       {:fact :rounding :mode :down :tax-level :per-line :from (date "2026-11-01")}]]])

(deftest a-list-one-write-cannot-hold-is-refused-as-separate-writes
  (doseq [[label facts] separate-writes]
    (testing label
      (let [[one-by-one listed straight] (repeatedly 3 #(base! (ledger-with-rules) "c1" true))
            before (record-of listed "c1" "c2")
            [kind message] (refusal listed day facts)]
        (is (every? #{:recorded} (map #(refusal one-by-one day [%]) facts)) "sent one by one, each is recorded")
        (is (= :conflict kind))
        (is (str/ends-with? message "send them as separate writes"))
        (is (= before (record-of listed "c1" "c2")) "nothing recorded")
        ;; why: the store alone, given the list as one write, fails unmarked or records otherwise
        (let [thrown (try (port/record! straight (date day) facts) nil (catch Exception e e))]
          (is (if thrown
                (nil? (:kura/refusal (ex-data thrown)))
                (not= (record-of one-by-one "c1" "c2") (record-of straight "c1" "c2")))))))))

(deftest equal-facts-twice-in-one-list-are-one-write
  (let [[one-by-one listed] (repeatedly 2 #(base! (ledger-with-rules) "c1" false))
        facts [(pc "c1" :basic "2026-10-18") (pc "c1" :basic "2026-10-18") (price :team "2026-11-01") (price :team "2026-11-01")]]
    (is (= :recorded (refusal listed day facts)))
    (run! #(refusal one-by-one day [%]) facts)
    (is (= (record-of one-by-one "c1") (record-of listed "c1")))))

(def ^:private days (mapv #(date (str "2026-10-" %)) ["01" "10" "15" "18" "20" "25"]))

(def ^:private customer-fact
  (gen/let [kind (gen/elements [:sign-up :plan-change :plan-change-moved :cancellation :cancellation-withdrawn :discount])
            customer (gen/frequency [[3 (gen/return "c1")] [1 (gen/return "c2")]])
            plan (gen/elements [:basic :pro])
            [^LocalDate from to] (gen/vector (gen/elements days) 2)
            reason (gen/elements [:customer-request :policy-violation])
            percent (gen/elements [10 20])]
    (case kind
      (:sign-up :plan-change) {:fact kind :customer customer :plan plan :from from}
      :plan-change-moved {:fact kind :customer customer :from from :to to}
      :cancellation {:fact kind :customer customer :from from :reason reason}
      :cancellation-withdrawn {:fact kind :customer customer :from from}
      :discount {:fact kind :customer customer :percent percent :from from :until (.plusMonths from 1)})))

(def ^:private shared (delay (ledger-with-rules)))
(def ^:private trial (atom 0))

(defspec ^{:doc "A list of customer facts is recorded as its facts sent one by one, in order, on the same
  day, would be, or nothing is recorded: refused as the first refused fact is, or as separate writes.
  c1 is on record (cancelled or not), c2 is not; each trial has customers of its own in one ledger."}
  a-list-records-what-its-facts-sent-one-by-one-would 500
  (prop/for-all [cancelled? gen/boolean
                 facts (gen/vector customer-fact 1 4)]
    (let [n (swap! trial inc)
          as (fn [side] (fn [c] (str side n "-" c)))
          sent (fn [side] (mapv #(update % :customer (as side)) facts))
          plain (fn [side message] (some-> message (str/replace (str side n "-") "")))
          ledger @shared
          customers (fn [side] (map (as side) ["c1" "c2"]))
          _ (run! #(base! ledger ((as %) "c1") cancelled?) ["l" "s"])
          before (apply record-of ledger (customers "l"))
          listed (refusal ledger day (sent "l"))
          one-by-one (some #(let [r (refusal ledger day [%])] (when (vector? r) r)) (sent "s"))]
      (if (vector? listed)
        (and (= before (apply record-of ledger (customers "l")))
             (or (str/ends-with? (second listed) "send them as separate writes")
                 (= (update one-by-one 1 (partial plain "s")) (update listed 1 (partial plain "l")))))
        (and (nil? one-by-one)
             (= (apply record-of ledger (customers "s")) (apply record-of ledger (customers "l"))))))))
