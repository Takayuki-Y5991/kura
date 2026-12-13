(ns kura.new-tenant
  "The operator's command that creates a tenant in the store the configuration names (issue 25):
  `clojure -J-Dkura.config=pro-kept -M:pro:tenant <name>`. Beside `kura.system`, in demo/, as the
  service's own entry point is; moving both to src/ is part of stage 2 exit condition 3."
  (:require [kura.core :as core]
            [kura.system :as system]))

(defn create
  "Creates the tenant unless it exists, in a store whose databases outlast this process
  (:kura/kept, which the store's adapter sets). Returns the exit code and the one line to print:
  on stdout for 0, on stderr otherwise."
  [tenants tenant]
  (try
    (cond
      ;; in memory, or deleted at exit: the tenant would be gone as soon as the command says it is there
      (not (:kura/kept tenants))
      [1 (str "Refused: the configured store does not outlast this command (it is in memory, or deleted"
              " at exit), so the tenant would be gone; name a store that lasts with the system property"
              " kura.config, for development: clojure -J-Dkura.config=pro-kept -M:pro:tenant " tenant)]
      ;; shortcut: asked before creating, so two commands racing for one new name both say "created";
      ;; create! itself keeps one database either way. Have create! say whether it created when that matters
      (core/ledger-of tenants tenant)
      [0 (str "Tenant " tenant " already exists")]
      :else
      (do (core/create-tenant! tenants tenant)
          [0 (str "Created tenant " tenant)]))
    ;; a refused name, or a store lost after start: its message only, which the Pro adapter has
    ;; stripped of the password
    (catch Exception e [1 (or (ex-message e) (str (class e)))])))

(defn -main
  "Starts only the configuration's :kura/tenants (a store it cannot reach: one line and exit 1,
  in `system/tenants`), creates the tenant and exits."
  [& [tenant]]
  ;; no name: refused as the name nil, like any name that breaks the rule
  (let [[code line] (create (system/tenants) tenant)]
    (binding [*out* (if (zero? code) *out* *err*)] (println line))
    ;; the Pro peer's threads would keep the JVM alive; the exit halts the system (kura.system)
    (System/exit code)))
