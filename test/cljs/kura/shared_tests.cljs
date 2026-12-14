(ns kura.shared-tests
  "The tests of the code the server and the browser share, run on Node, where the JVM runs the
  same namespaces with the rest; and of what the operator's page reads off a history
  (`kura.account-test`, Node only). The process's exit code is the run's."
  (:require [cljs.test :as t]
            [kura.account-test]
            [kura.calendar-test]
            [kura.owed-test]))

(defmethod t/report [::t/default :end-run-tests] [m]
  (set! (.-exitCode js/process) (if (t/successful? m) 0 1)))

(defn -main [] (t/run-tests 'kura.calendar-test 'kura.owed-test 'kura.account-test))

(set! *main-cli-fn* -main)
