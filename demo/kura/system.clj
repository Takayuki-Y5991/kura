(ns kura.system
  "The tenants and a ledger for tests and the demo, started by `kura.service` from the
  configuration file: config/local.edn, or the file the system property kura.config names."
  (:require [kura.core :as core]
            [kura.service :as service]))

(defn tenants
  "The tenants of the configuration file, with overrides merged into its options. Both files ask
  for a new store with no tenant on each call. Only the store starts, not the server. Its system
  is halted when the JVM exits. Exits the JVM if the store cannot start."
  ([] (tenants {}))
  ([overrides] (service/tenants overrides)))

(defn ledger
  "The ledger of the tenant \"default\" in a new store, as `tenants` starts it: new and empty
  unless the overrides name a store that has it."
  ([] (ledger {}))
  ([overrides] (core/create-tenant! (tenants overrides) "default")))
