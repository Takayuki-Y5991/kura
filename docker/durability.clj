;; Restart and backup/restore check for the Datomic Pro ledger; run by docker/durability.sh.
;;   record PREFIX FILE   records the demo's story in the tenant "default" of the databases named
;;                        PREFIX<tenant>, that is in database PREFIXdefault, and writes its answers to FILE
;;   check PREFIX FILE    asks the same questions of the tenant "default" there and compares with FILE
(require '[clojure.edn :as edn]
         '[clojure.walk :as walk]
         '[kura.core :as core]
         '[kura.demo :as demo]
         '[kura.port :as port]
         '[kura.system :as system])
(import '(java.time LocalDate))

(defn- date [s] (LocalDate/parse s))

(defn answers
  "What the ledger answers for customer c1 about four months, as known on dates across the story,
  including dates before later corrections. Dates as strings, unordered seqs as sets."
  [ledger]
  (walk/postwalk
   #(cond (instance? LocalDate %) (str %) (seq? %) (set %) :else %)
   (vec (for [known-on ["2026-07-19" "2026-07-20" "2026-08-19" "2026-08-20" "2026-09-13" "2026-10-13"
                        "2026-10-14"]
              start ["2026-07-01" "2026-09-01" "2026-10-01" "2026-11-01"]]
          [known-on start
           (core/owed-as-known ledger "c1" {:start (date start) :end (.plusMonths (date start) 1)} (date known-on))
           (port/knowledge ledger "c1" (date start) (date known-on))]))))

(let [[phase prefix file] *command-line-args*]
  (case phase
    "record" (let [ledger (system/ledger {:prefix prefix})]
               (with-redefs [system/ledger (constantly ledger)] (demo/story))
               (spit file (pr-str (answers ledger)))
               (println "recorded" (str prefix "default")))
    "check" (let [expected (walk/postwalk #(if (seq? %) (set %) %) (edn/read-string (slurp file)))
                  actual (answers (system/ledger {:prefix prefix}))]
              (println (str prefix "default") (if (= expected actual) "SAME answers" "DIFFERENT answers")
                       (count actual) "questions")
              (shutdown-agents)
              (System/exit (if (= expected actual) 0 1))))
  (shutdown-agents)
  (System/exit 0))
