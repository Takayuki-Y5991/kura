(ns kura.core.workflow
  "A workflow as data, and the engine that runs one. A workflow is a plain value:
  {:start step, :steps {step {:action name, :then {outcome next-step}}}}; a step with no entry
  under :steps (such as :done) ends the run. Actions are functions of a context returning
  [outcome context], looked up by name, so the same value can run against a ledger or a test's
  atom. The engine keeps no state of its own: a run stopped anywhere is resumed by running again
  from :start, the actions reading where things stand from what they wrote.")

(defn run
  "Runs workflow over ctx with actions until it reaches a step it has no entry for, and returns
  {:end step :ctx ctx :trail [[step outcome] ...]}. budget, an atom of the steps left or nil,
  stops the run before a step once it is spent, returning {:stopped step ...} instead: how a test
  stops it at a boundary between two steps. An outcome a step has no :then for is an error."
  [{:keys [start steps]} actions ctx budget]
  (loop [at start ctx ctx trail []]
    (let [{:keys [action then]} (get steps at)]
      (cond
        (nil? action) {:end at :ctx ctx :trail trail}
        (and budget (not (pos? @budget))) {:stopped at :ctx ctx :trail trail}
        :else (let [_ (some-> budget (swap! dec))
                    [outcome ctx] ((get actions action) ctx)]
                (if-let [next-step (get then outcome)]
                  (recur next-step ctx (conj trail [at outcome]))
                  (throw (ex-info (str "Step " at " ended with " outcome ", which it has no next step for")
                                  {:step at :outcome outcome}))))))))
