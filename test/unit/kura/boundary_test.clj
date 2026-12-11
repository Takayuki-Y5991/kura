(ns kura.boundary-test
  "Only the Datomic adapters, and the client adapter's own test, may require Datomic."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def ^:private allowed '#{kura.adapter.datomic kura.adapter.datomic-pro kura.adapter.datomic-test})

(defn- ns-form [file]
  (with-open [r (java.io.PushbackReader. (io/reader file))]
    (binding [*read-eval* false] (read r))))

(defn requiring-datomic
  "The namespaces under src, demo and test whose ns form requires a datomic.* namespace."
  []
  ;; shortcut: reads only the ns form, not a later (require ...) call; scan whole files if one appears
  (for [dir ["src" "demo" "test"]
        file (file-seq (io/file dir))
        :when (str/ends-with? (.getName file) ".clj")
        :let [[_ ns-name & clauses] (ns-form file)]
        :when (some #(and (seq? %) (= :require (first %))
                          (some (fn [spec] (let [lib (name (if (coll? spec) (first spec) spec))]
                                             (or (= "datomic" lib) (str/starts-with? lib "datomic."))))
                                (rest %)))
                    clauses)]
    ns-name))

(deftest only-the-adapter-requires-datomic
  (is (seq (filter allowed (requiring-datomic))) "the scan finds the adapter, so it reads the files")
  (is (empty? (remove allowed (requiring-datomic)))))
