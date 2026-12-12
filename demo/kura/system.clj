(ns kura.system
  "The tenants and a ledger for tests and the demo, and the service for `clojure -M:serve`, wired
  by Integrant from config/local.edn, or from the file the system property kura.config names
  (config/pro.edn under the :pro alias)."
  (:require [integrant.core :as ig]
            [kura.core :as core]))

;; halted at JVM exit, which deletes each fresh Pro database, so a test run leaves none behind;
;; defonce, so reloading this namespace in a REPL neither forgets them nor adds a second hook
(defonce ^:private started
  (let [systems (atom [])]
    ;; the peer works through Clojure futures, which a JVM that called shutdown-agents before exit
    ;; refuses, leaking the fresh databases; a new pool lets the halt run
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. #(do (set-agent-send-off-executor! (java.util.concurrent.Executors/newCachedThreadPool))
                                    (run! ig/halt! @systems))))
    systems))

(def ^:private readers
  ;; a secret as a char array, which prints as an opaque object, so no record or error shows it
  {'kura/secret char-array
   'kura/secret-from-env #(char-array (or (System/getenv %)
                                          (throw (ex-info (str "The environment variable " % " is not set;"
                                                               " the configuration reads a secret from it")
                                                          {}))))})

(defn config
  "The configuration file, read with the readers #kura/secret and #kura/secret-from-env."
  []
  (ig/read-string {:readers readers} (slurp (str "config/" (System/getProperty "kura.config" "local") ".edn"))))

(defn- start
  "Starts the given keys of the configuration file (all when nil) and what they refer to, with
  overrides merged into every key's options. Exits the JVM if they cannot start."
  [ks overrides]
  (let [system (try (let [config (update-vals (config) #(merge % overrides))
                          ks (or ks (keys config))]
                      (ig/load-namespaces config ks)
                      (ig/init config ks))
                    (catch Exception e
                      ;; nothing runs without its storage: one plain line, not an error per test
                      (binding [*out* *err*] (println (ex-message (or (ex-cause e) e))))
                      ;; what did start, such as a fresh store's databases, is halted
                      (some-> (:system (ex-data e)) ig/halt!)
                      (System/exit 1)))]
    (swap! started conj system)
    system))

(defn tenants
  "The tenants of the configuration file, with overrides merged into its options. Both files ask
  for a new store with no tenant on each call. Only the store starts, not the server. Its system
  is halted when the JVM exits. Exits the JVM if the store cannot start."
  ([] (tenants {}))
  ([overrides] (val (ig/find-derived-1 (start [:kura/tenants] overrides) :kura/tenants))))

(defn ledger
  "The ledger of the tenant \"default\" in a new store, as `tenants` starts it: new and empty
  unless the overrides name a store that has it."
  ([] (ledger {}))
  ([overrides] (core/create-tenant! (tenants overrides) "default")))

(defn -main
  "Starts every key of the configuration file, the server included, until the JVM is stopped."
  [& _]
  (let [system (start nil {})]
    (println "Serving on port" (:kura.adapter.http/port (val (ig/find-derived-1 system :kura.adapter.http/server)))
             "- Ctrl-C to stop")
    @(promise)))
