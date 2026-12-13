(ns kura.answer-key-test
  "Generated stories, loaded into a fresh ledger and scored against their answer keys."
  (:require [clojure.test :refer [deftest is]]
            [kura.system :as system]
            [kura.core :as core]
            [kura.stories :as stories]
            [kura.stories-test :refer [seeds]])
  (:import (java.time LocalDate)))

(def customer stories/customer)

(defn adjustment
  "The adjustment today's code computes for [start end) as known on the date."
  [ledger known-on start end]
  (core/owed-as-known ledger customer {:start start :end end} known-on))

(defn- without-reasons [lines] (mapv #(dissoc % :because) lines))

(def load!
  "A fresh ledger with the story recorded. An issue, always recorded alone, issues what the
  code computes for its month; its expected figures are checked on read-back. Loaded once per
  story and shared with kura.ledger-properties-test, so a caller must only read it."
  (memoize
   (fn [story]
     (let [ledger (system/ledger)]
       (doseq [{:keys [on facts]} (:recordings story)
               :let [{:keys [fact ^LocalDate start]} (first facts)]]
         (if (= :issue fact)
           (core/issue! ledger on customer {:start start :end (.plusMonths start 1)})
           (core/record! ledger on facts)))
       ledger))))

(defn- actual
  "What today's code answers for one answer-key entry, in the answer key's shape."
  [ledger {:keys [known-on start end]}]
  (let [adj (adjustment ledger known-on start end)
        invoice (get-in adj [:because :invoice])]
    {:invoice (-> (dissoc invoice :because) (update :lines without-reasons))
     :adjustment (select-keys adj [:subtotal :tax :total :action :credit-balance :credit-applied :due])}))

(defn- read-back
  "What the ledger reads back for the issue recorded on the date, in the story's shape."
  [ledger on ^LocalDate start]
  (some-> (->> (get-in (adjustment ledger (LocalDate/now) start (.plusMonths start 1)) [:because :issued])
               (filter #(= on (:recorded %))) first)
          (select-keys [:subtotal :tax :total :settled-as :credit-applied :lines])
          (update :lines without-reasons)))

(defn mismatches
  "Answer-key entries and issues today's code gets wrong for a seed. Empty means the story passes."
  [seed]
  (let [story (stories/story seed)
        ledger (load! story)]
    (into (vec (for [answer (:answers story)
                     :let [got (actual ledger answer)]
                     :when (not= (select-keys answer [:invoice :adjustment]) got)]
                 {:expected answer :actual got}))
          (for [{:keys [on facts]} (:recordings story)
                :let [{:keys [fact start expected]} (first facts)]
                :when (= :issue fact)
                :let [got (read-back ledger on start)]
                :when (not= expected got)]
            {:expected {:issued-on on :issue expected} :actual got}))))

(deftest code-matches-the-answer-key
  (doseq [seed seeds]
    (is (empty? (mismatches seed))
        (str "reproduce: clojure -Sdeps '{:paths [\"src\" \"test/unit\" \"test/integration\"]}' -M -e"
             " \"(require 'kura.answer-key-test) (kura.answer-key-test/mismatches " seed ")\""))))
