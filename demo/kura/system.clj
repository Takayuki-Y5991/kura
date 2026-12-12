(ns kura.system
  "The ledger for tests and the demo, and the service for `clojure -M:serve`, wired by Integrant
  from config/local.edn, or from the file the system property kura.config names (config/pro.edn
  under the :pro alias)."
  (:require [integrant.core :as ig]))

;; halted at JVM exit, which deletes each fresh Pro database, so a test run leaves none behind;
;; defonce, so reloading this namespace in a REPL neither forgets them nor adds a second hook
(defonce ^:private started
  (let [systems (atom [])]
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(run! ig/halt! @systems)))
    systems))

(defn- start
  "Starts the given keys of the configuration file (all when nil) and what they refer to, with
  overrides merged into every key's options. Exits the JVM if they cannot start."
  [ks overrides]
  (let [file (str "config/" (System/getProperty "kura.config" "local") ".edn")
        config (update-vals (ig/read-string (slurp file)) #(merge % overrides))
        ks (or ks (keys config))
        _ (ig/load-namespaces config ks)
        system (try (ig/init config ks)
                    (catch Exception e
                      ;; nothing runs without its storage: one plain line, not an error per test
                      (binding [*out* *err*] (println (ex-message (or (ex-cause e) e))))
                      (System/exit 1)))]
    (swap! started conj system)
    system))

(defn ledger
  "The ledger of the configuration file, with overrides merged into its options. Both files ask
  for a new, empty ledger on each call. Only the ledger starts, not the server. Its system is
  halted when the JVM exits. Exits the JVM if the ledger cannot start."
  ([] (ledger {}))
  ([overrides] (val (ig/find-derived-1 (start [:kura/ledger] overrides) :kura/ledger))))

(defn -main
  "Starts every key of the configuration file, the server included, until the JVM is stopped."
  [& _]
  (let [system (start nil {})]
    (println "Serving on port" (:kura.adapter.http/port (val (ig/find-derived-1 system :kura.adapter.http/server)))
             "- Ctrl-C to stop")
    @(promise)))
