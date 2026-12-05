(ns kura.answer-key-test
  "Generated stories, loaded into a fresh ledger and scored against their answer keys."
  (:require [clojure.test :refer [deftest is]]
            [datomic.client.api :as d]
            [kura.ledger :as ledger]
            [kura.owed :as owed]
            [kura.slice-test :refer [fresh-conn]]
            [kura.stories :as stories]
            [kura.stories-test :refer [seeds]])
  (:import (java.time LocalDate)))

(def customer "c1")

(defn- tx-data
  "One story fact, other than an issue, as Datomic transaction data."
  [conn [op a b c d]]
  (let [inst ledger/->inst]
    (case op
      :price [{:price/plan a :price/monthly-yen b :price/effective-from (inst c) :price/tax-treatment d}]
      :rounding [{:rounding/mode a :rounding/tax-level b :rounding/effective-from (inst c)}]
      :tax [{:tax/percent a :tax/effective-from (inst b)}]
      :policy [{:policy/plan a :policy/on-overpayment b :policy/effective-from (inst c)}]
      :sign-up [{:db/id "c" :customer/id customer}
                {:plan-change/customer "c" :plan-change/plan a
                 :plan-change/effective-from (inst b)}]
      :change [{:plan-change/customer [:customer/id customer] :plan-change/plan a
                :plan-change/effective-from (inst b)}]
      :cancel [{:cancellation/customer [:customer/id customer] :cancellation/reason a
                :cancellation/effective-from (inst b)}]
      :amend (let [[id & more] (->> (ledger/plan-changes (d/db conn) customer)
                                    (filter #(= a (:from %)))
                                    (map :id))]
               (assert (and id (nil? more)) (str "exactly one plan change must start on " a))
               [[:db/add id :plan-change/effective-from (inst b)]]))))

(defn- adjustment
  "The adjustment today's code computes for [start end) as known on the date."
  [conn known-on start end]
  (let [db (ledger/as-known conn known-on)]
    (owed/adjustment {:start start
                      :invoice (owed/invoice {:start start :end end
                                              :changes (ledger/plan-changes db customer)
                                              :prices (ledger/prices db)
                                              :tax-rates (ledger/tax-rates db)
                                              :roundings (ledger/roundings db)
                                              :cancellations (ledger/cancellations db customer)})
                      :issued (ledger/issued db customer start)
                      :policies (ledger/policies db)
                      :credits (ledger/credits db customer)})))

(defn- without-reasons [lines] (mapv #(dissoc % :because) lines))

(defn- load!
  "A fresh ledger with the story recorded. An issue fact, always recorded alone, issues what
  the code computes for its month; its expected figures are checked on read-back."
  [story]
  (let [conn (fresh-conn)]
    (doseq [{:keys [on facts]} (:recordings story)
            :let [[op start] (first facts)]]
      (if (= :issue op)
        (ledger/issue! conn on customer start (adjustment conn on start (.plusMonths ^LocalDate start 1)))
        (ledger/record! conn on (mapcat #(tx-data conn %) facts))))
    conn))

(defn- actual
  "What today's code answers for one answer-key entry, in the answer key's shape."
  [conn {:keys [known-on start end]}]
  (let [adj (adjustment conn known-on start end)
        invoice (get-in adj [:because :invoice])]
    {:invoice (-> (dissoc invoice :because) (update :lines without-reasons))
     :adjustment (select-keys adj [:subtotal :tax :total :action :credit-balance :credit-applied :due])}))

(defn- read-back
  "What the ledger reads back for the issue recorded on the date, in the story's shape."
  [conn on start]
  (some-> (->> (ledger/issued (d/db conn) customer start) (filter #(= on (:recorded %))) first)
          (select-keys [:subtotal :tax :total :settled-as :credit-applied :lines])
          (update :lines without-reasons)))

(defn mismatches
  "Answer-key entries and issues today's code gets wrong for a seed. Empty means the story passes."
  [seed]
  (let [story (stories/story seed)
        conn (load! story)]
    (into (vec (for [answer (:answers story)
                     :let [got (actual conn answer)]
                     :when (not= (select-keys answer [:invoice :adjustment]) got)]
                 {:expected answer :actual got}))
          (for [{:keys [on facts]} (:recordings story)
                :let [[op start expected] (first facts)]
                :when (= :issue op)
                :let [got (read-back conn on start)]
                :when (not= expected got)]
            {:expected {:issued-on on :issue expected} :actual got}))))

(deftest code-matches-the-answer-key
  (doseq [seed seeds]
    (is (empty? (mismatches seed))
        (str "reproduce: clojure -Sdeps '{:paths [\"src\" \"test/unit\" \"test/integration\"]}' -M -e"
             " \"(require 'kura.answer-key-test) (kura.answer-key-test/mismatches " seed ")\""))))
