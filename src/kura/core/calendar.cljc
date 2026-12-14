(ns kura.core.calendar
  "Days, in the code the server and the browser share: a day is a java.time.LocalDate on the JVM
  and an ISO date string (\"2026-01-31\") in JavaScript, so that `compare`, `sort` and `=` order
  and match days on both; these functions are the only date arithmetic that code does. Also the
  customer's monthly period (`month-end`) and the anchor day it follows (`anchor-of`)."
  #?(:clj (:import (java.time LocalDate)
                   (java.time.temporal ChronoUnit))))

#?(:cljs
   (do
     (defn- ymd [s] [(js/parseInt (subs s 0 4) 10) (js/parseInt (subs s 5 7) 10) (js/parseInt (subs s 8 10) 10)])
     (defn- pad [n width] (let [s (str n)] (str (apply str (repeat (- width (count s)) "0")) s)))
     (defn- iso [y m d] (str (pad y 4) "-" (pad m 2) "-" (pad d 2)))
     (defn- epoch-day [s] (let [[y m d] (ymd s)] (/ (js/Date.UTC y (dec m) d) 86400000)))
     (defn- length [y m] (.getUTCDate (js/Date. (js/Date.UTC y m 0))))))

(defn date
  "The day an ISO date string names."
  [s]
  #?(:clj (LocalDate/parse s) :cljs (do (assert (re-matches #"\d{4}-\d{2}-\d{2}" s) (str "not an ISO date: " s)) s)))

(defn days-between
  "Whole days from a to b, negative when b is before a."
  [a b]
  #?(:clj (.between ChronoUnit/DAYS ^LocalDate a ^LocalDate b) :cljs (- (epoch-day b) (epoch-day a))))

(defn plus-days [day n]
  #?(:clj (.plusDays ^LocalDate day n)
     :cljs (let [t (js/Date. (* 86400000 (+ (epoch-day day) n)))]
             (iso (.getUTCFullYear t) (inc (.getUTCMonth t)) (.getUTCDate t)))))

(defn day-of-month [day]
  #?(:clj (.getDayOfMonth ^LocalDate day) :cljs (nth (ymd day) 2)))

(defn length-of-month [day]
  #?(:clj (.lengthOfMonth ^LocalDate day) :cljs (let [[y m] (ymd day)] (length y m))))

(defn- plus-month
  "The same day of the next month, or its last day when it is shorter, as `plusMonths` 1."
  [day]
  #?(:clj (.plusMonths ^LocalDate day 1)
     :cljs (let [[y m d] (ymd day) [y m] (if (= m 12) [(inc y) 1] [y (inc m)])]
             (iso y m (min d (length y m))))))

(defn- with-day [day n]
  #?(:clj (.withDayOfMonth ^LocalDate day n) :cljs (str (subs day 0 8) (pad n 2))))

(defn month-end
  "The day one month from start ends on, for a customer whose anchor day is anchor (1 to 31, or
  nil for none): from a day on the anchor's schedule (the anchor day, or a shorter month's last
  day), the next such day, so an anchor of 31 runs 31 January to 28 February to 31 March, as
  Stripe bills; from any other day, the same day of the next month (`plusMonths`). Anchors 1 to
  28 are always the latter."
  [anchor start]
  (let [day (day-of-month start)
        same-day (plus-month start)]
    (if (and anchor (or (= anchor day) (and (= day (length-of-month start)) (< day anchor))))
      (with-day same-day (min anchor (length-of-month same-day)))
      same-day)))

(defn anchor-of
  "The customer's anchor day in its knowledge: the one recorded at its first issue, or else the
  day of the month of its first day of service, its earliest plan change; nil when it has none."
  [{:keys [anchor-day changes]}]
  (or anchor-day (when-let [froms (seq (map :from changes))] (day-of-month (first (sort froms))))))
