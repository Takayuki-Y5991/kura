(ns kura.stories-test
  "Generated stories checked on their own, with no database."
  (:require [clojure.test :refer [deftest is]]
            [kura.stories :as stories]))

;; the random seeds, then the stories built on purpose
(def seeds (concat (range 250) (keys stories/scripted)))

(deftest same-seed-same-story
  (is (= (stories/story 7) (stories/story 7)))
  (is (not= (stories/story 7) (stories/story 8))))

(deftest recorded-dates-only-increase
  (doseq [seed seeds
          :let [dates (map :on (:recordings (stories/story seed)))]]
    (is (apply < (map #(.toEpochDay %) dates)) (str "seed " seed))))

(deftest every-scenario-is-covered
  (is (= stories/all-tags (into #{} (mapcat (comp :tags stories/story)) seeds))))

(deftest a-period-a-cancellation-emptied-settles-nothing
  (doseq [seed seeds
          answer (:answers (stories/story seed))
          :when (empty? (get-in answer [:invoice :lines]))]
    (is (= :none (get-in answer [:adjustment :action])) (str "seed " seed))))
