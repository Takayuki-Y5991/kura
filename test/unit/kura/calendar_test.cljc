(ns kura.calendar-test
  "kura.core.calendar, shared (.cljc): run on the JVM, where a day is a java.time.LocalDate, and on
  Node, where it is an ISO date string; the same assertions, so the browser's days are the server's."
  (:require [clojure.test :refer [deftest is testing]]
            [kura.core.calendar :as calendar :refer [date]]))

(deftest month-end-follows-the-anchor-day-as-stripe-bills
  (let [ends (fn [anchor start n] (take n (iterate #(calendar/month-end anchor %) (date start))))]
    (is (= (map date ["2026-01-31" "2026-02-28" "2026-03-31" "2026-04-30" "2026-05-31"]) (ends 31 "2026-01-31" 5)))
    (is (= (map date ["2026-01-30" "2026-02-28" "2026-03-30" "2026-04-30" "2026-05-30"]) (ends 30 "2026-01-30" 5)))
    (is (= (map date ["2026-01-29" "2026-02-28" "2026-03-29"]) (ends 29 "2026-01-29" 3)))
    (is (= (map date ["2028-01-31" "2028-02-29" "2028-03-31"]) (ends 31 "2028-01-31" 3)) "a leap year's February")
    (is (= (map date ["2028-01-29" "2028-02-29" "2028-03-29"]) (ends 29 "2028-01-29" 3)))
    (is (= (map date ["2026-12-15" "2027-01-15"]) (ends 15 "2026-12-15" 2)) "across a year")
    (is (= (date "2026-04-30") (calendar/month-end nil (date "2026-03-31"))) "no anchor: plusMonths, to a shorter month's end")))

(deftest days-agree-with-java-time
  (testing "whole days across years, leap days and 2000, a leap century"
    (is (= 11383 (calendar/days-between (date "1999-12-31") (date "2031-03-01"))))
    (is (= -1 (calendar/days-between (date "2028-03-01") (date "2028-02-29"))))
    (is (= (date "2031-02-12") (calendar/plus-days (date "2027-11-01") 1199))))
  (testing "every month end from 1200 days for no anchor and anchors 1 to 31: a sum of each one's
           length and day of month, the figure the JVM's java.time gives"
    (let [starts (take 1200 (iterate #(calendar/plus-days % 1) (date "2027-11-01")))]
      (is (= 1768376 (reduce + (for [anchor (cons nil (range 1 32)) start starts
                                     :let [end (calendar/month-end anchor start)]]
                                 (+ (calendar/days-between start end) (calendar/day-of-month end)))))))))

(deftest the-anchor-is-the-recorded-one-or-the-first-day-of-service
  (is (= 31 (calendar/anchor-of {:anchor-day 31 :changes [{:from (date "2026-02-03")}]})))
  (is (= 3 (calendar/anchor-of {:changes [{:from (date "2026-05-09")} {:from (date "2026-02-03")}]})))
  (is (nil? (calendar/anchor-of {:changes []}))))
