(ns bb-a2a-cli.client-test
  "Unit tests against the Swival fixtures recorded in docs/fixtures."
  (:require [bb-a2a-cli.client :as client]
            [bb-a2a-cli.sessions :as sessions]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]))

(defn- fixture [f] (str "docs/fixtures/" f))

(defn- sse-file [f]
  (with-open [r (io/reader (fixture f))]
    (doall (client/sse-events r))))

(defn- fold [events]
  (client/stream-summary
   (reduce client/accumulate {} (map (comp client/event-payload :data) events))))

(deftest card-endpoint
  (let [card (json/parse-string (slurp (fixture "card.json")) true)]
    (is (= "http://127.0.0.1:9100/" (client/card-endpoint card))))
  (is (= "http://x/" (client/card-endpoint {:url "http://x/"}))))

(deftest blocking-task-summary
  (let [r (:result (json/parse-string (slurp (fixture "t1.json")) true))]
    (is (= {:task-id "88935f4a-e5bb-4d7a-a1e9-be1e012418c2"
            :context-id "c5853344-42f6-41ae-88c2-8754eda75118"
            :state "completed"
            :text "OK"}
           (client/task-summary r))))
  (testing "turn cap: failed, text still there"
    (let [r (:result (json/parse-string (slurp (fixture "t10a.json")) true))]
      (is (= "failed" (:state (client/task-summary r))))
      (is (= "I'll do these one at a time." (:text (client/task-summary r)))))))

(deftest list-tasks-shape
  (let [r (:result (json/parse-string (slurp (fixture "t5-listtasks.json")) true))]
    (is (vector? r))
    (is (every? :id r))))

(deftest sse-parsing
  (let [evs (sse-file "t4.sse")]
    (is (= 17 (count evs)))
    (is (= #{"TaskStatusUpdateEvent" "TaskArtifactUpdateEvent"} (set (map :event evs))))
    (is (every? map? (map :data evs))))
  (testing "summary of a completed stream: answer comes from the artifact"
    (let [s (fold (sse-file "t4.sse"))]
      (is (= "completed" (:state s)))
      (is (= "a24f8be2-5087-4382-9c20-2859d1a0cc34" (:task-id s)))
      (is (re-find #"docstring" (:text s)))))
  (testing "canceled streams"
    (doseq [f ["t6-tools.sse" "t6-gen.sse"]]
      (is (= "canceled" (:state (fold (sse-file f)))) f))))

(deftest sse-spec-edges
  (let [txt (str ": comment\n"
                 "event: a\ndata: {\"x\":\ndata: 1}\n\n"
                 "data: {\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"taskId\":\"t\"}}\n\n"
                 "data: tail-without-blank-line")
        evs (client/sse-events (java.io.BufferedReader. (java.io.StringReader. txt)))]
    (is (= [{:event "a" :data {:x 1}}
            {:event nil :data {:jsonrpc "2.0" :id "1" :result {:taskId "t"}}}
            {:event nil :data "tail-without-blank-line"}]
           (vec evs)))
    (is (= {:taskId "t"} (client/event-payload (:data (second evs)))))))

(deftest session-records
  (let [s1 (sessions/record {} "http://h" "a" "ctx1" "t1")
        s2 (sessions/record s1 "http://h" "a" "ctx1" nil)
        s3 (sessions/record s2 "http://h" "a" "ctx2" nil)]
    (is (= "t1" (:last-task-id (sessions/lookup s2 "http://h" "a"))))
    (is (nil? (:last-task-id (sessions/lookup s3 "http://h" "a"))) "new context drops old task")
    (is (= {} (sessions/forget s3 "http://h" "a")))))
