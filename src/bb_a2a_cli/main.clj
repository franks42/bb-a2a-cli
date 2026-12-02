(ns bb-a2a-cli.main
  "a2a — CLI for A2A agents (first target: swival --serve). See docs/DESIGN.md."
  (:require [babashka.cli :as cli]
            [bb-a2a-cli.client :as client]
            [bb-a2a-cli.sessions :as sessions]
            [cheshire.core :as json]
            [clojure.pprint :as pp]
            [clojure.string :as str]))

(def usage
  "Usage: a2a <command> [options]

Commands:
  send TEXT | -        Send a message in a session (- reads stdin); prints the answer
  tasks                List tasks of the session's context
  task ID              Show one task
  cancel ID            Request cancellation of a task
  card                 Show the agent card
  sessions             List local sessions for this server
  forget NAME          Remove a local session mapping
  help                 Show this help

Options:
  -s, --session NAME   Session name (default: default)
      --new            send: start a fresh context under this session name
      --stream         send: stream progress to stderr (Ctrl-C cancels the task)
      --edn            Print EDN instead of plain text
      --url URL        Server base URL (env A2A_URL, default http://127.0.0.1:9100)
      --token-file F   File with the bearer token; else env A2A_TOKEN, else env A2A_TOKEN_FILE
      --timeout SECS   HTTP timeout for send (default 900); the task keeps running after it
  -q, --quiet          send --stream: no progress output

Exit codes: 0 ok/completed, 1 error, 2 task not completed, 3 session lost (server restarted).")

(def spec
  {:session {:alias :s :default "default"}
   :new {:coerce :boolean}
   :stream {:coerce :boolean}
   :edn {:coerce :boolean}
   :quiet {:alias :q :coerce :boolean}
   :url {}
   :token-file {}
   :timeout {:coerce :long :default 900}
   :help {:alias :h :coerce :boolean}})

(defn parse-args
  "Options may appear anywhere (babashka.cli stops at the first positional);
  everything after `--` is positional. Returns {:opts :args}."
  [argv]
  (let [[before after] (split-with #(not= "--" %) argv)
        no-defaults (update-vals spec #(dissoc % :default))
        defaults (into {} (keep (fn [[k v]] (when (contains? v :default) [k (:default v)]))) spec)]
    (loop [argv before opts {} pos []]
      (let [{o :opts a :args} (cli/parse-args argv {:spec no-defaults})
            opts (merge opts o)]
        (if (empty? a)
          {:opts (merge defaults opts) :args (into pos (rest after))}
          (recur (rest a) opts (conj pos (first a))))))))

;; -----------------------------------------------------------------------------
;; Output and exit
;; -----------------------------------------------------------------------------

(defn- eprintln [& xs]
  (binding [*out* *err*] (apply println xs) (flush)))

(defn exit!
  "Throw so -main can exit with CODE after printing. Keeps commands testable."
  [code]
  (throw (ex-info "exit" {::exit code})))

(defn- emit-edn [x] (binding [*print-namespace-maps* false] (pp/pprint x)))

(defn- fail!
  "Report an error (EDN on stdout with --edn, text on stderr otherwise) and exit."
  [opts code message & [extra]]
  (if (:edn opts)
    (emit-edn (merge {:error {:code code :message message}} extra))
    (eprintln (str "a2a: " message)))
  (exit! (if (= code :session-lost) 3 1)))

;; -----------------------------------------------------------------------------
;; Config
;; -----------------------------------------------------------------------------

(defn read-token-file
  "Token from a file holding the bare token or an `export A2A_TOKEN=...` line."
  [path]
  (let [lines (->> (str/split-lines (slurp path)) (map str/trim) (remove str/blank?))]
    (or (some #(second (re-matches #"(?:export\s+)?A2A_TOKEN=['\"]?([^'\"]+)['\"]?" %)) lines)
        (first lines))))

(defn resolve-token
  "--token-file, then env A2A_TOKEN, then env A2A_TOKEN_FILE."
  [opts]
  (or (some-> (:token-file opts) read-token-file)
      (not-empty (System/getenv "A2A_TOKEN"))
      (some-> (not-empty (System/getenv "A2A_TOKEN_FILE")) read-token-file)))

(defn server-url [opts]
  (str/replace (or (:url opts) (not-empty (System/getenv "A2A_URL")) "http://127.0.0.1:9100")
               #"/+$" ""))

(defn connect
  "Resolve the RPC endpoint from the agent card. Returns a conn map."
  [opts]
  (let [url (server-url opts)
        card (client/fetch-card url)]
    {:server url
     :endpoint (client/card-endpoint card)
     :token (resolve-token opts)
     :timeout-ms (* 1000 (:timeout opts 900))}))

;; -----------------------------------------------------------------------------
;; Commands
;; -----------------------------------------------------------------------------

(defn- first-line [s n]
  (let [l (first (str/split-lines (or s "")))]
    (if (> (count l) n) (str (subs l 0 (dec n)) "…") l)))

(defn- progress-printer
  "Turns streaming events into short stderr lines."
  []
  (fn [ev]
    (let [{:keys [type tool turn max_turns elapsed idle]} (:metadata ev)
          state (get-in ev [:status :state])]
      (case type
        "progress" (eprintln (format "· turn %s/%s" turn max_turns))
        "tool_start" (eprintln (str "→ " tool))
        "tool_finish" (eprintln (format "✓ %s (%.2fs)" tool (double (or elapsed 0))))
        "heartbeat" (eprintln (format "… waiting on model (%ss idle)" idle))
        (when (and state (client/terminal-state? state))
          (eprintln (str "■ " state)))))))

(defn- read-text [opts args]
  (let [t (first args)]
    (cond
      (= "-" t) (slurp *in*)
      (seq args) (str/join " " args)
      :else (fail! opts :usage "send needs TEXT (or - to read stdin)"))))

(defn- check-session-alive!
  "Swival silently starts a new session for an unknown contextId (RESULTS T8).
  If we ran a task in this context before and the server lists none, it restarted."
  [opts conn name {:keys [context-id last-task-id]}]
  (when (and context-id last-task-id
             (empty? (client/list-tasks conn context-id)))
    (fail! opts :session-lost
           (str "session '" name "' is gone (server restarted?). "
                "Use --new to start a fresh context, or 'a2a forget " name "'.")
           {:session name :context-id context-id})))

(defn cmd-send [opts args]
  (let [text (read-text opts args)
        conn (connect opts)
        name (:session opts)
        server (:server conn)
        known (when-not (:new opts) (sessions/lookup (sessions/load-all) server name))
        ctx (:context-id known)
        _ (check-session-alive! opts conn name known)
        recorded? (atom false)
        remember! (fn [context-id task-id]
                    (when context-id
                      (sessions/update! sessions/record server name context-id task-id)
                      (reset! recorded? true)))
        result (try
                 (if (:stream opts)
                   (let [show (if (:quiet opts) (constantly nil) (progress-printer))]
                     (client/stream-message
                      conn text ctx
                      (fn [ev]
                        ;; Record the context early, so Ctrl-C still leaves a usable session.
                        (when-not @recorded?
                          (remember! (:contextId ev) (or (:taskId ev) (:id ev))))
                        (show ev))))
                   (client/task-summary (client/send-message conn text ctx)))
                 (catch clojure.lang.ExceptionInfo e
                   (if (= :timeout (:code (ex-data e)))
                     (fail! opts :timeout
                            (str "timed out after " (:timeout opts) "s; the task keeps running on the server."
                                 (if ctx
                                   (str " Check it with: a2a tasks -s " name)
                                   " (new session, so its contextId is unknown here)"))
                            {:session name :context-id ctx})
                     (throw e))))]
    (remember! (:context-id result) (:task-id result))
    (if (:edn opts)
      (emit-edn (assoc result :session name))
      (do (when (:text result) (println (:text result)))
          (when (not= "completed" (:state result))
            (eprintln (str "a2a: task " (:state result)
                           (when (= "failed" (:state result))
                             " (if it hit the turn cap, send \"continue\" to resume)"))))))
    (when (not= "completed" (:state result)) (exit! 2))))

(defn- session-context! [opts conn]
  (let [name (:session opts)]
    (or (:context-id (sessions/lookup (sessions/load-all) (:server conn) name))
        (fail! opts :usage (str "no session '" name "' for " (:server conn))))))

(defn cmd-tasks [opts _]
  (let [conn (connect opts)
        tasks (client/list-tasks conn (session-context! opts conn))
        rows (map client/task-summary tasks)]
    (if (:edn opts)
      (emit-edn (vec rows))
      (doseq [{:keys [task-id state text]} rows]
        (println (format "%s  %-14s %s" task-id state (first-line text 60)))))))

(defn- need-id [opts args cmd]
  (or (first args) (fail! opts :usage (str cmd " needs a task ID"))))

(defn cmd-task [opts args]
  (let [id (need-id opts args "task")
        t (client/get-task (connect opts) id)]
    (if (:edn opts)
      (emit-edn (client/task-summary t))
      (do (println (str "state: " (get-in t [:status :state])))
          (some-> (client/task-text t) println)))))

(defn cmd-cancel [opts args]
  (let [id (need-id opts args "cancel")
        t (client/cancel-task (connect opts) id)
        state (get-in t [:status :state])]
    (if (:edn opts)
      (emit-edn {:task-id id :state state :note "cancel requested; the current model call finishes first"})
      (println (str "cancel requested (state: " state "); the current model call finishes first")))))

(defn cmd-card [opts _]
  (let [card (client/fetch-card (server-url opts))]
    (if (:edn opts)
      (emit-edn card)
      (println (json/generate-string card {:pretty true})))))

(defn cmd-sessions [opts _]
  (let [server (server-url opts)
        m (get (sessions/load-all) server)]
    (if (:edn opts)
      (emit-edn (or m {}))
      (if (empty? m)
        (println (str "no sessions for " server))
        (doseq [[n {:keys [context-id last-task-id updated]}] (sort-by key m)]
          (println (format "%-16s %s  last task %s  (%s)" n context-id (or last-task-id "-") updated)))))))

(defn cmd-forget [opts args]
  (let [name (or (first args) (fail! opts :usage "forget needs a session NAME"))]
    (sessions/update! sessions/forget (server-url opts) name)
    (when-not (:edn opts) (println (str "forgot session '" name "' (the server keeps it until its TTL)")))))

(def commands
  {"send" cmd-send "tasks" cmd-tasks "task" cmd-task "cancel" cmd-cancel
   "card" cmd-card "sessions" cmd-sessions "forget" cmd-forget})

(defn run
  "Run the CLI on ARGS. Returns the exit code instead of exiting."
  [args]
  (try
    (let [{:keys [opts args]} (parse-args args)
          [cmd & more] args
          f (get commands cmd)]
      (cond
        (or (:help opts) (nil? cmd) (= "help" cmd)) (do (println usage) 0)
        (nil? f) (do (eprintln (str "a2a: unknown command '" cmd "'\n")) (eprintln usage) 1)
        :else (do (f opts more) 0)))
    (catch clojure.lang.ExceptionInfo e
      (let [d (ex-data e)]
        (cond
          (::exit d) (::exit d)
          (client/error? e)
          (do (if (some #{"--edn"} args)
                (emit-edn {:error (select-keys d [:code :message])})
                (eprintln (str "a2a: " (:message d))))
              1)
          :else (do (eprintln (str "a2a: " (ex-message e))) 1))))))

(defn -main [& args]
  (let [code (run args)]
    (flush)
    (System/exit code)))
