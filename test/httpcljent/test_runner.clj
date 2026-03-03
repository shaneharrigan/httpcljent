(ns httpcljent.test-runner
  (:require [clojure.test :as t]))

(defn -main [& _]
  (require 'httpcljent.core-test)
  (require 'httpcljent.http-test)
  (let [r (t/run-tests 'httpcljent.core-test 'httpcljent.http-test)
        failures (+ (:fail r) (:error r))]
    (when (pos? failures)
      (System/exit 1))))
