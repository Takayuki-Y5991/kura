(ns kura.boundary-test
  "Only the Datomic adapters, and the client adapter's own test, may require Datomic; only the
  HTTP adapter, and its own test, may require the HTTP libraries (the dev token hook and dev login, Cheshire too); the HTTP adapter reaches the
  ledger through `kura.core` alone; only the token adapter, and its own test, may use the JWT
  library; no billing rule and no query mentions a tenant. `kura.core.owed` requires only
  `kura.core.calendar`, the two read no clock, and owed knows one thing of the service: the
  refusal mark `:kura/refusal`. The
  operator's entry points are under src/, which requires nothing from demo/ or test/."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- ns-form [file]
  (with-open [r (java.io.PushbackReader. (io/reader file))]
    ;; a .cljc file's ns form as the JVM reads it
    (binding [*read-eval* false] (read {:read-cond :allow} r))))

(defn- source? [^java.io.File file] (re-find #"\.clj[cs]?$" (.getName file)))

(defn requiring
  "The namespaces under src, demo and test whose ns form requires or imports one of the
  libraries, given as namespace or package prefixes such as \"datomic\", or one under them."
  [libs]
  ;; shortcut: reads only the ns form, not a later (require ...) call; scan whole files if one appears
  (for [dir ["src" "demo" "test"]
        file (file-seq (io/file dir))
        :when (source? file)
        :let [[_ ns-name & clauses] (ns-form file)]
        :when (some #(and (seq? %) (#{:require :import} (first %))
                          (some (fn [spec] (let [lib (name (if (coll? spec) (first spec) spec))]
                                             (some (fn [prefix] (or (= prefix lib) (str/starts-with? lib (str prefix "."))))
                                                   libs)))
                                (rest %)))
                    clauses)]
    ns-name))

(defn- namespaces-in [dir]
  (for [file (file-seq (io/file dir)) :when (source? file)]
    (second (ns-form file))))

(defn- only [allowed libs]
  (is (seq (filter allowed (requiring libs))) "the scan finds the adapter, so it reads the files")
  (is (empty? (remove allowed (requiring libs)))))

(deftest only-the-adapter-requires-datomic
  (only '#{kura.adapter.datomic-local kura.adapter.datomic-pro kura.adapter.datomic-test} ["datomic"]))

(deftest only-the-http-adapter-requires-the-http-libraries
  (only '#{kura.adapter.http kura.adapter.http-test} ["ring" "reitit"])
  ;; and the dev token hook and dev login, which read and write Hydra's JSON (demo/, not src/)
  (only '#{kura.adapter.http kura.adapter.http-test kura.token-hook kura.dev-login} ["cheshire"])
  ;; data.json stays on the classpath through Datomic Local; the JSON library is Cheshire
  (is (empty? (requiring ["clojure.data.json"]))))

(deftest the-http-adapter-uses-kura-core-only
  (is (some #{'kura.adapter.http} (requiring ["kura.core"])) "the scan finds it requiring the core")
  (is (not-any? #{'kura.adapter.http} (requiring ["kura.port" "kura.adapter.datomic" "kura.adapter.datomic-local" "kura.adapter.datomic-pro"]))))

(deftest the-core-reads-no-clock-and-the-http-adapter-names-no-scope
  ;; the clock and the id generator reach the core as arguments; which scope a fact needs is the core's
  (doseq [file ["src/kura/core.clj" "src/kura/core/renewal.clj" "src/kura/core/collection.clj" "src/kura/core/workflow.clj"]]
    (is (not (re-find #"LocalDate/now|Instant/now|Clock/system|currentTimeMillis|SecureRandom" (slurp file))) file))
  (is (not (re-find #"ledger:" (slurp "src/kura/adapter/http.clj")))))

(deftest only-the-token-adapter-uses-the-jwt-library
  (only '#{kura.adapter.jwt kura.adapter.jwt-test} ["com.nimbusds"])
  (testing "the HTTP adapter takes the verifier as a function, from the configuration"
    (is (not-any? #{'kura.adapter.http} (requiring ["kura.adapter.jwt"])))))

(deftest src-knows-nothing-of-the-dev-issuer
  (doseq [file (file-seq (io/file "src")) :when (.isFile file)]
    (is (not (re-find #"(?i)hydra|token.hook" (slurp file))) (str file))))

(deftest the-service-starts-from-src-alone
  ;; a production run has src/ alone on its path; the dev data and the dev token hook
  ;; are reached only through a configuration that names them, with demo/ on the path
  (let [src (set (namespaces-in "src"))]
    (is (every? src '[kura.service kura.new-tenant]) "both entry points are under src/")
    (is (empty? (filter src (requiring (map str (concat (namespaces-in "demo") (namespaces-in "test")))))))
    (testing "the sample production configuration names no dev data, no dev hook and no secret written in it"
      (is (not (re-find #"kura\.demo|kura\.token-hook|#kura/secret \"" (slurp "config/production.sample.edn")))))
    (testing "the entry points know the wiring and the core, nothing more"
      (is (= '{kura.service [integrant.core] kura.new-tenant [kura.core kura.service]}
             (into {} (for [file ["src/kura/service.clj" "src/kura/new_tenant.clj"]
                            :let [[_ ns-name & clauses] (ns-form file)]]
                        [ns-name (vec (for [clause clauses :when (and (seq? clause) (#{:require :import} (first clause)))
                                            spec (rest clause)]
                                        (if (coll? spec) (first spec) spec)))])))))))

(deftest the-billing-rules-know-one-convention-of-the-service
  (let [file "src/kura/core/owed.cljc"
        source (slurp file)
        [_ _ & clauses] (ns-form file)]
    (is (= '[[kura.core.calendar :as calendar]] (mapcat rest (filter #(and (seq? %) (#{:require :import} (first %))) clauses)))
        "requires only the shared days")
    (doseq [file [file "src/kura/core/calendar.cljc"]]
      (is (not (re-find #"LocalDate/now|Instant/now|Clock/|currentTimeMillis|Date\.now|Date\.\)" (slurp file))) (str file " reads no clock")))
    (testing "the only keyword of the service it names is the refusal mark, and the only refusal :conflict"
      (is (= #{":kura/refusal"} (set (re-seq #":kura/[a-z-]+" source))))
      (is (= #{":kura/refusal :conflict"} (set (re-seq #":kura/refusal :[a-z-]+" source)))))))

(deftest no-billing-rule-and-no-query-mentions-a-tenant
  ;; the tenant is resolved at the edge into a ledger, so none can be forgotten in a query
  (doseq [file ["src/kura/core/owed.cljc" "src/kura/adapter/datomic.clj"]]
    (is (not (re-find #"(?i)tenant" (slurp file))) file))
  (testing "every query is in the common namespace: the two bindings hold none"
    (is (str/includes? (slurp "src/kura/adapter/datomic.clj") ":find"))
    (doseq [file ["src/kura/adapter/datomic_local.clj" "src/kura/adapter/datomic_pro.clj"]]
      (is (not (str/includes? (slurp file) ":find")) file))))
