(ns kura.stories-test
  "Generated stories checked on their own, with no database."
  (:require [clojure.test :refer [deftest is]]
            [kura.stories :as stories]))

;; 250, not 50: :credit-left-over first appears at seed 230
(def seeds (range 250))

(deftest same-seed-same-story
  (is (= (stories/story 7) (stories/story 7)))
  (is (not= (stories/story 7) (stories/story 8))))

(deftest recorded-dates-only-increase
  (doseq [seed seeds
          :let [dates (map :on (:recordings (stories/story seed)))]]
    (is (apply < (map #(.toEpochDay %) dates)) (str "seed " seed))))

(deftest every-scenario-is-covered
  (is (= stories/all-tags (into #{} (mapcat (comp :tags stories/story)) seeds))))
