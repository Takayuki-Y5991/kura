(ns kura.answer-key-test
  "Generated stories, loaded into a fresh ledger and scored against their answer keys."
  (:require [clojure.test :refer [deftest is]]
            [datomic.client.api :as d]
            [kura.ledger :as ledger]
            [kura.owed :as owed]
            [kura.slice-test :refer [fresh-conn]]
            [kura.stories :as stories]
            [kura.stories-test :refer [seeds]]))

(def customer "c1")

(defn- tx-data
  "One story fact as Datomic transaction data."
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
      :amend (let [[id & more] (->> (ledger/plan-changes (d/db conn) customer)
                                    (filter #(= a (:from %)))
                                    (map :id))]
               (assert (and id (nil? more)) (str "exactly one plan change must start on " a))
               [[:db/add id :plan-change/effective-from (inst b)]])
      :issue [{:issued/customer [:customer/id customer] :issued/period-start (inst a)
               :issued/subtotal (:subtotal b) :issued/tax (:tax b) :issued/total (:total b)
               :issued/settled-as (:settled-as b) :issued/credit-applied (:credit-applied b)}])))

(defn- load! [story]
  (let [conn (fresh-conn)]
    (doseq [{:keys [on facts]} (:recordings story)]
      (ledger/record! conn on (mapcat #(tx-data conn %) facts)))
    conn))

(defn- actual
  "What today's code answers for one answer-key entry, in the answer key's shape."
  [conn {:keys [known-on start end]}]
  (let [db (ledger/as-known conn known-on)
        invoice (owed/invoice {:start start :end end
                               :changes (ledger/plan-changes db customer)
                               :prices (ledger/prices db)
                               :tax-rates (ledger/tax-rates db)
                               :roundings (ledger/roundings db)})
        adjustment (owed/adjustment {:start start :invoice invoice
                                     :issued (ledger/issued db customer start)
                                     :policies (ledger/policies db)
                                     :credits (ledger/credits db customer)})]
    {:invoice (-> (dissoc invoice :because)
                  (update :lines (partial mapv #(dissoc % :because))))
     :adjustment (select-keys adjustment [:subtotal :tax :total :action
                                           :credit-balance :credit-applied :due])}))

(defn mismatches
  "Answer-key entries today's code gets wrong for a seed. Empty means the story passes."
  [seed]
  (let [story (stories/story seed)
        conn (load! story)]
    (vec (for [answer (:answers story)
               :let [got (actual conn answer)]
               :when (not= (select-keys answer [:invoice :adjustment]) got)]
           {:expected answer :actual got}))))

(deftest code-matches-the-answer-key
  (doseq [seed seeds]
    (is (empty? (mismatches seed))
        (str "reproduce: clojure -Sdeps '{:paths [\"src\" \"test/unit\" \"test/integration\"]}' -M -e"
             " \"(require 'kura.answer-key-test) (kura.answer-key-test/mismatches " seed ")\""))))
