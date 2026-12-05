(ns kura.ledger-properties-test
  "Rules the ledger must obey on every generated story, replayed date by date: each story is
  loaded once and read as known on each of its recorded dates, which are distinct."
  (:require [clojure.test :refer [deftest is]]
            [kura.answer-key-test :refer [adjustment customer load!]]
            [kura.ledger :as ledger]
            [kura.stories :as stories]
            [kura.stories-test :refer [seeds]])
  (:import (java.time LocalDate)))

(defn violations
  "Where a seed's story breaks a ledger rule. Empty means it keeps them all:
  - straight after an issue, everything issued for its period sums to the period's invoice as
    known that day (subtotal, tax and total each);
  - on every recorded date the credit balance, made less used, is not negative."
  [seed]
  (let [story (stories/story seed)
        conn (load! story)
        sum (fn [k xs] (reduce + (map k xs)))]
    (into (vec (for [{:keys [on facts]} (:recordings story)
                     :let [[op ^LocalDate start] (first facts)]
                     :when (= :issue op)
                     :let [invoice (get-in (adjustment conn on start (.plusMonths start 1)) [:because :invoice])
                           issued (ledger/issued (ledger/as-known conn on) customer start)
                           figures #(into {} (for [k [:subtotal :tax :total]] [k (% k)]))]
                     :when (not= (figures invoice) (figures #(sum % issued)))]
                 {:rule :issued-sums-to-the-invoice :on on :start start
                  :invoice (figures invoice) :issued (figures #(sum % issued))}))
          (for [{:keys [on]} (:recordings story)
                :let [credits (ledger/credits (ledger/as-known conn on) customer)
                      balance (- (sum :amount (filter #(= :made (:kind %)) credits))
                                 (sum :amount (filter #(= :used (:kind %)) credits)))]
                :when (neg? balance)]
            {:rule :credit-balance-not-negative :on on :balance balance}))))

(deftest every-story-keeps-the-ledger-rules
  (doseq [seed seeds]
    (is (empty? (violations seed))
        (str "seed " seed ", reproduce: clojure -Sdeps '{:paths [\"src\" \"test/unit\" \"test/integration\"]}' -M -e"
             " \"(require 'kura.ledger-properties-test) (kura.ledger-properties-test/violations " seed ")\""))))
