(ns kura.workflow-test
  "The workflow engine runs any workflow value, not only the renewal: here one of four steps with
  a loop and a branch, over a store of its own, whose actions read what they wrote before, as
  the renewal's read the ledger."
  (:require [clojure.test :refer [deftest is testing]]
            [kura.core.workflow :as workflow]))

(def order
  "An order of three items: reserve each, then ship once all are reserved, unless one is out of stock."
  {:start :pick
   :steps {:pick {:action :next-item :then {:item :reserve :none-left :ship}}
           :reserve {:action :reserve :then {:reserved :pick :out-of-stock :cancel}}
           :ship {:action :ship :then {:shipped :done}}
           :cancel {:action :cancel :then {:cancelled :done}}}})

(defn- actions
  "Actions over {:store atom :items [...]}: each writes to the store only what is not there yet."
  [stock]
  {:next-item (fn [{:keys [store items] :as ctx}]
                (if-let [item (first (remove (:reserved @store #{}) items))]
                  [:item (assoc ctx :item item)]
                  [:none-left ctx]))
   :reserve (fn [{:keys [store item] :as ctx}]
              (if (stock item)
                (do (swap! store update :reserved (fnil conj #{}) item) [:reserved ctx])
                [:out-of-stock ctx]))
   :ship (fn [{:keys [store] :as ctx}] (swap! store assoc :shipped true) [:shipped ctx])
   :cancel (fn [{:keys [store] :as ctx}] (swap! store assoc :cancelled true) [:cancelled ctx])})

(defn- run [stock budget store]
  (workflow/run order (actions stock) {:store store :items [:a :b :c]} budget))

(deftest a-workflow-runs-to-a-step-it-has-no-entry-for
  (let [store (atom {})
        {:keys [end trail]} (run #{:a :b :c} nil store)]
    (is (= :done end))
    (is (= [[:pick :item] [:reserve :reserved] [:pick :item] [:reserve :reserved] [:pick :item] [:reserve :reserved]
            [:pick :none-left] [:ship :shipped]]
           trail))
    (is (= {:reserved #{:a :b :c} :shipped true} @store)))
  (testing "a branch"
    (let [store (atom {})]
      (is (= [[:pick :item] [:reserve :reserved] [:pick :item] [:reserve :out-of-stock] [:cancel :cancelled]]
             (:trail (run #{:a :c} nil store))))
      (is (= {:reserved #{:a} :cancelled true} @store)))))

(deftest stopped-before-any-step-and-run-again-it-ends-as-a-run-never-stopped
  (doseq [stock [#{:a :b :c} #{:a :c}]
          :let [whole (let [store (atom {})] (run stock nil store) @store)
                steps (count (:trail (run stock nil (atom {}))))]]
    (is (pos? steps))
    (doseq [k (range (inc steps))
            :let [store (atom {})
                  stopped (run stock (atom k) store)]]
      (is (= (< k steps) (contains? stopped :stopped)) (str "stopped before step " k))
      (run stock nil store)
      (is (= whole @store) (str "resumed after " k " steps")))))

(deftest an-outcome-with-no-next-step-is-an-error
  (let [e (try (workflow/run {:start :a :steps {:a {:action :f :then {:ok :done}}}} {:f (fn [ctx] [:surprise ctx])} {} nil)
               (catch clojure.lang.ExceptionInfo e e))]
    (is (= {:step :a :outcome :surprise} (ex-data e)))
    (is (= "Step :a ended with :surprise, which it has no next step for" (ex-message e)))))
