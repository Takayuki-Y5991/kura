(ns kura.shared-tests
  "The tests of the code the server and the browser share, run on Node; the JVM runs the same
  namespaces with the rest. The process's exit code is the run's."
  (:require [cljs.test :as t]
            [kura.calendar-test]
            [kura.owed-test]))

(defmethod t/report [::t/default :end-run-tests] [m]
  (set! (.-exitCode js/process) (if (t/successful? m) 0 1)))

(defn -main [] (t/run-tests 'kura.calendar-test 'kura.owed-test))

(set! *main-cli-fn* -main)
