(ns kura.boundary-test
  "Only the Datomic adapters, and the client adapter's own test, may require Datomic; only the
  HTTP adapter, and its own test, may require the HTTP libraries; the HTTP adapter reaches the
  ledger through `kura.core` alone."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- ns-form [file]
  (with-open [r (java.io.PushbackReader. (io/reader file))]
    (binding [*read-eval* false] (read r))))

(defn requiring
  "The namespaces under src, demo and test whose ns form requires one of the libraries, given
  as namespace prefixes such as \"datomic\", or a namespace under one."
  [libs]
  ;; shortcut: reads only the ns form, not a later (require ...) call; scan whole files if one appears
  (for [dir ["src" "demo" "test"]
        file (file-seq (io/file dir))
        :when (str/ends-with? (.getName file) ".clj")
        :let [[_ ns-name & clauses] (ns-form file)]
        :when (some #(and (seq? %) (= :require (first %))
                          (some (fn [spec] (let [lib (name (if (coll? spec) (first spec) spec))]
                                             (some (fn [prefix] (or (= prefix lib) (str/starts-with? lib (str prefix "."))))
                                                   libs)))
                                (rest %)))
                    clauses)]
    ns-name))

(defn- only [allowed libs]
  (is (seq (filter allowed (requiring libs))) "the scan finds the adapter, so it reads the files")
  (is (empty? (remove allowed (requiring libs)))))

(deftest only-the-adapter-requires-datomic
  (only '#{kura.adapter.datomic kura.adapter.datomic-pro kura.adapter.datomic-test} ["datomic"]))

(deftest only-the-http-adapter-requires-the-http-libraries
  (only '#{kura.adapter.http kura.adapter.http-test} ["ring" "reitit" "cheshire"])
  ;; data.json stays on the classpath through Datomic Local; the JSON library is Cheshire
  (is (empty? (requiring ["clojure.data.json"]))))

(deftest the-http-adapter-uses-kura-core-only
  (is (some #{'kura.adapter.http} (requiring ["kura.core"])) "the scan finds it requiring the core")
  (is (not-any? #{'kura.adapter.http} (requiring ["kura.port" "kura.adapter.datomic" "kura.adapter.datomic-pro"]))))
