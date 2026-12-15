(ns dev.erdos.run-tests
  (:require [clojure.test :as t]))

(defn -main [& _]
  (require 'dev.erdos.pin-test)
  (let [{:keys [fail error]} (t/run-tests 'dev.erdos.pin-test)]
    (shutdown-agents)
    (System/exit (if (zero? (+ fail error)) 0 1))))
