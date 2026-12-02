#!/usr/bin/env bb
;; bb test: unit tests on docs/fixtures + CLI tests against a fake A2A server.
(require '[clojure.test :as t]
         'bb-a2a-cli.client-test
         'bb-a2a-cli.cli-test)

(let [{:keys [fail error]} (t/run-tests 'bb-a2a-cli.client-test 'bb-a2a-cli.cli-test)]
  (when (pos? (+ fail error))
    (System/exit 1)))
