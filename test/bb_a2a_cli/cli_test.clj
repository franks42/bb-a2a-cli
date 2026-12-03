(ns bb-a2a-cli.cli-test
  "Runs the CLI against a fake A2A server that mimics Swival 1.9.7 (docs/RESULTS.md)."
  (:require [bb-a2a-cli.client :as client]
            [bb-a2a-cli.main :as main]
            [bb-a2a-cli.servers :as servers]
            [bb-a2a-cli.sessions :as sessions]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [org.httpkit.server :as hk]))

(def token "test-token-123")

;; contextId -> [task ...], newest last
(def store (atom {}))

(defn- task [ctx state text]
  {:id (str (random-uuid))
   :contextId ctx
   :status {:state state
            :message {:role "agent" :parts [{:type "text" :text text}]}}
   :artifacts [{:parts [{:type "text" :text text}]}]})

(defn- reply-for [text]
  (cond
    (str/includes? text "fail") ["failed" "I'll do these one at a time."]
    :else ["completed" (str "echo: " text " (prior " ")")]))

(defn- run-task! [params]
  (let [msg (:message params)
        ctx (or (:contextId msg) (str (random-uuid)))
        text (-> msg :parts first :text)
        prior (count (get @store ctx))
        [state answer] (reply-for text)
        t (task ctx state (str/replace answer "(prior )" (str "(prior " prior ")")))]
    (swap! store update ctx (fnil conj []) t)
    t))

(defn- find-task [id] (some #(when (= id (:id %)) %) (apply concat (vals @store))))

(defn- rpc-response [id result] (json/generate-string {:jsonrpc "2.0" :id id :result result}))
(defn- rpc-error [id code msg] (json/generate-string {:jsonrpc "2.0" :id id :error {:code code :message msg}}))

(defn- sse [t]
  (let [base {:taskId (:id t) :contextId (:contextId t)}
        ev (fn [name m] (str "event: " name "\ndata: " (json/generate-string (merge base m)) "\n\n"))]
    (str (ev "TaskStatusUpdateEvent" {:status {:state "working"}})
         (ev "TaskStatusUpdateEvent" {:status {:state "working"}
                                      :metadata {:type "progress" :turn 1 :max_turns 250}})
         (ev "TaskStatusUpdateEvent" {:status {:state "working"} :metadata {:type "tool_start" :tool "read_file"}})
         (ev "TaskStatusUpdateEvent" {:status {:state "working"}
                                      :metadata {:type "tool_finish" :tool "read_file" :elapsed 0.01}})
         (ev "TaskArtifactUpdateEvent" {:artifact (first (:artifacts t))})
         (ev "TaskStatusUpdateEvent" {:status {:state (get-in t [:status :state])}}))))

(def port (atom nil))

(defn- handler [{:keys [uri request-method headers body]}]
  (cond
    (and (= :get request-method) (= "/.well-known/agent-card.json" uri))
    {:status 200 :headers {"Content-Type" "application/json"}
     :body (json/generate-string {:name "fake"
                                  :supportedInterfaces [{:protocolBinding "JSONRPC"
                                                         :protocolVersion "1.0"
                                                         :url (str "http://127.0.0.1:" @port "/")}]})}

    (not= (str "Bearer " token) (get headers "authorization"))
    {:status 401 :body "unauthorized"}

    :else
    (let [{:keys [id method params]} (json/parse-string (slurp body) true)
          ok (fn [r] {:status 200 :headers {"Content-Type" "application/json"} :body (rpc-response id r)})]
      (case method
        "SendMessage" (ok (run-task! params))
        "SendStreamingMessage" {:status 200 :headers {"Content-Type" "text/event-stream"}
                                :body (sse (run-task! params))}
        "GetTask" (if-let [t (find-task (:id params))]
                    (ok t)
                    {:status 200 :body (rpc-error id -32001 (str "Task not found: " (:id params)))})
        "ListTasks" (ok (get @store (:contextId params) []))
        "CancelTask" (ok (assoc-in (find-task (:id params)) [:status :state] "canceled"))
        {:status 200 :body (rpc-error id -32601 "Unknown method")}))))

(def tmp (atom nil))

(defn- with-server [f]
  (let [stop (hk/run-server #'handler {:port 0 :ip "127.0.0.1" :legacy-return-value? false})
        dir (fs/create-temp-dir)]
    (reset! port (hk/server-port stop))
    (reset! tmp dir)
    (spit (str dir "/token") (str "export A2A_TOKEN=" token "\n"))
    (try
      (binding [sessions/*state-file* (str dir "/state/sessions.edn")]
        (f))
      (finally
        (hk/server-stop! stop)
        (fs/delete-tree dir)))))

(use-fixtures :once with-server)

(defn- a2a
  "Run the CLI in-process. Returns {:exit :out :err}."
  [& args]
  (let [err (java.io.StringWriter.)
        exit (atom nil)
        out (with-out-str
              (binding [*err* err]
                (reset! exit (main/run (concat args ["--url" (str "http://127.0.0.1:" @port)
                                                     "--token-file" (str @tmp "/token")])))))]
    {:exit @exit :out out :err (str err)}))

(defn- edn-out [r] (edn/read-string (:out r)))

(deftest send-and-continue-session
  (reset! store {})
  (let [r1 (a2a "send" "-s" "s1" "--new" "hello")
        r2 (a2a "send" "-s" "s1" "--edn" "again")]
    (is (= 0 (:exit r1)))
    (is (= "echo: hello (prior 0)\n" (:out r1)))
    (is (= 0 (:exit r2)))
    (is (= "echo: again (prior 1)" (:text (edn-out r2))) "second send reuses the context")
    (testing "token never lands in the state file"
      (is (not (str/includes? (slurp sessions/*state-file*) token))))
    (testing "tasks lists both"
      (let [r (a2a "tasks" "-s" "s1" "--edn")]
        (is (= 2 (count (edn-out r))))))
    (testing "task and cancel"
      (let [id (:task-id (edn-out r2))]
        (is (= "completed" (:state (edn-out (a2a "task" id "--edn")))))
        (is (re-find #"cancel requested" (:out (a2a "cancel" id))))))))

(deftest stream-send
  (reset! store {})
  (let [r (a2a "send" "--stream" "-s" "st" "--new" "streamed")]
    (is (= 0 (:exit r)))
    (is (= "echo: streamed (prior 0)\n" (:out r)))
    (is (re-find #"→ read_file" (:err r)))
    (is (re-find #"■ completed" (:err r))))
  (is (= "echo: more (prior 1)" (:text (edn-out (a2a "send" "--stream" "-q" "-s" "st" "--edn" "more"))))))

(deftest client-generated-context-recorded-before-send
  (reset! store {})
  (let [orig-send client/send-message
        orig-stream client/stream-message
        seen (atom [])
        peek-state (fn [ctx]
                     (swap! seen conj {:sent ctx
                                       :recorded (:context-id (sessions/lookup (sessions/load-all)
                                                                               (str "http://127.0.0.1:" @port)
                                                                               "pre"))}))]
    (with-redefs [client/send-message (fn [conn text ctx] (peek-state ctx) (orig-send conn text ctx))
                  client/stream-message (fn [conn text ctx f] (peek-state ctx) (orig-stream conn text ctx f))]
      (let [r1 (a2a "send" "-s" "pre" "--new" "--edn" "one")
            r2 (a2a "send" "-s" "pre" "--edn" "two")
            r3 (a2a "send" "-s" "pre" "--new" "--stream" "-q" "--edn" "three")]
        (is (every? #(= 0 (:exit %)) [r1 r2 r3]))
        (testing "a context id is sent even for --new, and is already in the state file"
          (is (every? #(and (:sent %) (= (:sent %) (:recorded %))) @seen) (pr-str @seen)))
        (testing "the server kept our id; the second send reused it; --new made another"
          (let [[a b c] (map :sent @seen)]
            (is (= a (:context-id (edn-out r1))))
            (is (= a b))
            (is (not= a c))))
        (testing "after the reply the task id is recorded too"
          (is (= (:task-id (edn-out r3))
                 (:last-task-id (sessions/lookup (sessions/load-all) (str "http://127.0.0.1:" @port) "pre")))))))))

(deftest failed-task-exits-2
  (reset! store {})
  (let [r (a2a "send" "-s" "f" "--new" "please fail")]
    (is (= 2 (:exit r)))
    (is (re-find #"one at a time" (:out r)))
    (is (re-find #"continue" (:err r)))))

(deftest session-lost-after-restart
  (reset! store {})
  (is (= 0 (:exit (a2a "send" "-s" "gone" "--new" "hi"))))
  (reset! store {}) ;; server "restart": in-memory sessions gone
  (let [r (a2a "send" "-s" "gone" "--edn" "still there?")]
    (is (= 3 (:exit r)))
    (is (= :session-lost (get-in (edn-out r) [:error :code]))))
  (testing "tasks reports the lost session too, instead of an empty list"
    (let [r (a2a "tasks" "-s" "gone" "--edn")]
      (is (= 3 (:exit r)))
      (is (= :session-lost (get-in (edn-out r) [:error :code])))))
  (is (= 0 (:exit (a2a "send" "-s" "gone" "--new" "fresh start")))))

(deftest errors
  (testing "bad token → exit 1, message mentions A2A_TOKEN"
    (let [bad (str @tmp "/bad")]
      (spit bad "nope")
      (let [err (java.io.StringWriter.)
            code (binding [*err* err]
                   (main/run ["task" "some-id" "--url" (str "http://127.0.0.1:" @port) "--token-file" bad]))]
        (is (= 1 code))
        (is (re-find #"A2A_TOKEN" (str err))))))
  (testing "unknown task id → RPC error, exit 1"
    (let [r (a2a "task" "no-such-id" "--edn")]
      (is (= 1 (:exit r)))
      (is (= -32001 (get-in (edn-out r) [:error :code])))))
  (testing "unknown command and missing session"
    (is (= 1 (:exit (a2a "frobnicate"))))
    (is (= 1 (:exit (a2a "tasks" "-s" "never-used")))))
  (testing "unknown option is an error, not silently ignored"
    (let [r (a2a "send" "--sesion" "x" "hi")]
      (is (= 1 (:exit r)))
      (is (re-find #"(?i)unknown option" (:err r)))))
  (testing "damaged state file → one-line error naming it, no stack trace"
    (let [f (sessions/state-file)
          saved (slurp f)]
      (spit f "{:oops")
      (try
        (let [r (a2a "sessions")]
          (is (= 1 (:exit r)))
          (is (re-find #"can't read .*sessions.edn" (:err r))))
        (finally (spit f saved)))))
  (testing "nothing listening → connect error"
    (let [err (java.io.StringWriter.)
          code (binding [*err* err] (main/run ["card" "--url" "http://127.0.0.1:1"]))]
      (is (= 1 code))
      (is (re-find #"connect" (str err))))))

;; -----------------------------------------------------------------------------
;; start / stop / ls with a fake swival executable
;; -----------------------------------------------------------------------------

(defn- fake-swival! []
  (let [script (str @tmp "/swival")]
    (spit script (str "#!/bin/sh\nexec bb " (fs/absolutize "test/fake/swival.clj") " \"$@\"\n"))
    (fs/set-posix-file-permissions script "rwx------")
    script))

(defn- in-dir
  "Run the CLI as if cwd were DIR (fs/cwd reads user.dir)."
  [dir & args]
  (let [old (System/getProperty "user.dir")]
    (System/setProperty "user.dir" (str dir))
    (try
      (let [err (java.io.StringWriter.)
            exit (atom nil)
            out (with-out-str (binding [*err* err] (reset! exit (main/run args))))]
        {:exit @exit :out out :err (str err)})
      (finally (System/setProperty "user.dir" old)))))

(deftest server-lifecycle
  (let [cfg-dir (str @tmp "/config")
        work (str (fs/create-dirs (str @tmp "/work/proj")))
        sub (str (fs/create-dirs (str work "/src/deep")))
        other (str (fs/create-dirs (str @tmp "/work/other")))
        swival (fake-swival!)
        start (fn [dir & more] (apply in-dir dir "start" "--edn" "--model" "m1" "--network" "provider-only"
                                      (concat more)))]
    (fs/create-dirs (str cfg-dir "/bb-a2a"))
    (spit (str cfg-dir "/bb-a2a/config.edn") (pr-str {:swival swival}))
    (spit (str work "/swival.toml") "commands = [\"ls\", \"cat\"]\n")
    (with-redefs [bb-a2a-cli.servers/config-file (constantly (str cfg-dir "/bb-a2a/config.edn"))]
      (testing "start in cwd; extra args after --"
        (let [r (start work "--" "--extra-flag")
              rec (edn-out r)]
          (is (= 0 (:exit r)) (:err r))
          (is (= (servers/canonical work) (:dir rec)))
          (is (false? (:already-running rec)))
          (is (= :list (:commands rec)))
          (is (nil? (:token-file rec)) "token file path not printed")))
      (testing "second start is a no-op"
        (is (true? (:already-running (edn-out (start work))))))
      (testing "send from a subdirectory finds the server; it runs in the work dir"
        (let [r (in-dir sub "send" "-s" "w" "--new" "where are you?")
              canon (servers/canonical work)]
          (is (= 0 (:exit r)) (:err r))
          (is (= (str "cwd=" canon " base-dir=" canon " network=provider-only model=m1 extra=--extra-flag\n")
                 (:out r)))))
      (testing "sessions are keyed by the work dir"
        (is (contains? (sessions/load-all) (servers/canonical work))))
      (testing "no server for another dir: falls back to the default URL"
        (is (= 1 (:exit (in-dir other "send" "--url" "http://127.0.0.1:1" "hi")))))
      (testing "ls shows it running"
        (let [[row] (edn-out (in-dir other "ls" "--edn"))]
          (is (= "running" (:status row)))))
      (testing "stop via --dir; then ls is empty and the token file is gone"
        (let [token-file (:token-file (get (servers/load-all) (servers/canonical work)))
              r (in-dir other "stop" "--dir" work "--edn")]
          (is (= "stopped" (:outcome (edn-out r))))
          (is (not (fs/exists? token-file)))
          (is (= [] (edn-out (in-dir other "ls" "--edn"))))))
      (testing "refuses $HOME, its parents, and dirs containing the state dir"
        (doseq [d [(str (fs/home)) (str (fs/parent (fs/home))) "/" @tmp]]
          (let [r (in-dir other "start" "--model" "m" "--allow-all-commands" d)]
            (is (= 1 (:exit r)) d)
            (is (re-find #"refusing to serve" (:err r)) d)))
        (is (empty? (servers/load-all))))
      (testing "refuses a dir without a swival.toml allowlist"
        (let [r (in-dir other "start" "--model" "m" other)]
          (is (= 1 (:exit r)))
          (is (re-find #"no command allowlist" (:err r)))))
      (testing "DIR after -- is a usage error, not a swival arg"
        (let [r (in-dir other "start" "--model" "m" "--" other)]
          (is (= 1 (:exit r)))
          (is (re-find #"DIR goes before --" (:err r)))))
      (testing "a nil setting is a clean error, not an NPE"
        (spit (str cfg-dir "/bb-a2a/config.edn") (pr-str {:swival swival :provider nil}))
        (let [r (in-dir other "start" "--model" "m" "--allow-all-commands" other)]
          (is (= 1 (:exit r)))
          (is (re-find #"no provider" (:err r))))
        (spit (str cfg-dir "/bb-a2a/config.edn") (pr-str {:swival swival})))
      (testing "a server that exits at startup reports its log"
        (let [r (in-dir other "start" "--model" "m" "--allow-all-commands" other "--" "--fail-start")]
          (is (= 1 (:exit r)))
          (is (re-find #"refusing to start" (:err r))))))))

;; -----------------------------------------------------------------------------
;; stop only forgets a server it knows is gone
;; -----------------------------------------------------------------------------

(deftest process-check-and-stop
  (testing "process-check: a live non-swival pid is :other, a dead one :gone"
    (is (= :other (servers/process-check (.pid (java.lang.ProcessHandle/current)) 1)))
    (let [p (.start (ProcessBuilder. ^java.util.List ["true"]))]
      (.waitFor p)
      (is (= :gone (servers/process-check (.pid p) 1)))))
  (let [dir "/no/such/dir"
        token-file (str @tmp "/stop-test.token")
        rec {:pid (.pid (java.lang.ProcessHandle/current)) :port 1 :token-file token-file}
        setup! (fn []
                 (spit token-file "t")
                 (#'servers/save-all! (assoc (servers/load-all) dir rec)))]
    (testing "a pid that can't be identified is not killed, and the record stays"
      (setup!)
      (with-redefs [servers/process-check (constantly :unknown)]
        (let [{:keys [kept? outcome]} (servers/stop! dir)]
          (is kept?)
          (is (re-find #"not killed" outcome))
          (is (fs/exists? token-file))
          (is (contains? (servers/load-all) dir)))))
    (testing "a recycled pid (another process) means ours is gone: clean up, kill nothing"
      (let [{:keys [kept?]} (servers/stop! dir)]
        (is (not kept?))
        (is (not (fs/exists? token-file)))
        (is (not (contains? (servers/load-all) dir)))))))

;; -----------------------------------------------------------------------------
;; concurrent processes don't lose session records
;; -----------------------------------------------------------------------------

(deftest concurrent-session-updates
  (let [state (str @tmp "/concurrent")
        n 8
        script (str "(require 'bb-a2a-cli.sessions)"
                    "(bb-a2a-cli.sessions/update! bb-a2a-cli.sessions/record \"srv\" (first *command-line-args*) \"ctx\" nil) nil")
        procs (doall (for [i (range n)]
                       (-> (ProcessBuilder. ^java.util.List ["bb" "-cp" "src" "-e" script (str "s" i)])
                           (doto (-> .environment (.put "A2A_STATE_DIR" state)))
                           (.inheritIO)
                           (.start))))]
    (is (every? zero? (map #(.waitFor %) procs)))
    (is (= (set (map #(str "s" %) (range n)))
           (set (keys (get (sessions/load-all (str state "/sessions.edn")) "srv")))))))
