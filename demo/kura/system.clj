(ns kura.system
  "The ledger for tests and the demo, wired by Integrant from config/local.edn, or from the file
  the system property kura.config names (config/pro.edn under the :pro alias)."
  (:require [integrant.core :as ig]))

;; halted at JVM exit, which deletes each fresh Pro database, so a test run leaves none behind;
;; defonce, so reloading this namespace in a REPL neither forgets them nor adds a second hook
(defonce ^:private started
  (let [systems (atom [])]
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(run! ig/halt! @systems)))
    systems))

(defn ledger
  "The ledger of the configuration file, with overrides merged into its options. Both files ask
  for a new, empty ledger on each call. Its system is halted when the JVM exits. Exits the JVM
  if the ledger cannot start."
  ([] (ledger {}))
  ([overrides]
   (let [file (str "config/" (System/getProperty "kura.config" "local") ".edn")
         config (update-vals (ig/read-string (slurp file)) #(merge % overrides))
         _ (ig/load-namespaces config)
         system (try (ig/init config)
                     (catch Exception e
                       ;; nothing runs without its storage: one plain line, not an error per test
                       (binding [*out* *err*] (println (ex-message (or (ex-cause e) e))))
                       (System/exit 1)))]
     (swap! started conj system)
     ;; each file has one key, the ledger
     (val (first system)))))
