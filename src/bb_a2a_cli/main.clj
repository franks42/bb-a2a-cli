(ns bb-a2a-cli.main
  "a2a — CLI for A2A agents (first target: swival --serve). See docs/DESIGN.md."
  (:require [babashka.cli :as cli]
            [babashka.fs :as fs]
            [bb-a2a-cli.client :as client]
            [bb-a2a-cli.servers :as servers]
            [bb-a2a-cli.sessions :as sessions]
            [cheshire.core :as json]
            [clojure.pprint :as pp]
            [clojure.string :as str]))

(def usage
  "Usage: a2a <command> [options]

Server commands (one swival --serve per work directory):
  start [DIR] [-- SWIVAL-ARGS]  Start swival in DIR (default: cwd) with safe defaults
  stop [DIR]           Stop the server for DIR (default: the one cwd belongs to)
  ls                   List started servers and whether they're alive

Session commands:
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
      --dir DIR        Use the server started for DIR
      --url URL        Use the server at URL
      --token-file F   With --url: file with the bearer token (else env A2A_TOKEN / A2A_TOKEN_FILE)
      --model M, --base-url U, --provider P, --network N, --max-context-tokens N
                       start: model settings (defaults from ~/.config/bb-a2a/config.edn)
      --allow-all-commands
                       start: run even if DIR/swival.toml has no `commands` allowlist
      --timeout SECS   HTTP timeout for send (default 900); the task keeps running after it
  -q, --quiet          send --stream: no progress output

Which server: --url, else --dir, else env A2A_URL, else the server started for cwd
(or its nearest parent dir), else http://127.0.0.1:9100.

Exit codes: 0 ok/completed, 1 error, 2 task not completed, 3 session lost (server restarted).")

(def spec
  {:session {:alias :s :default "default"}
   :new {:coerce :boolean}
   :stream {:coerce :boolean}
   :edn {:coerce :boolean}
   :quiet {:alias :q :coerce :boolean}
   :url {}
   :dir {}
   :model {}
   :base-url {}
   :provider {}
   :network {}
   :max-context-tokens {:coerce :long}
   :allow-all-commands {:coerce :boolean}
   :token-file {}
   :timeout {:coerce :long :default 900}
   :help {:alias :h :coerce :boolean}})

(defn parse-args
  "Options may appear anywhere (babashka.cli stops at the first positional);
  everything after `--` is positional, and also kept apart as (:after-dashdash opts)
  for `start`, which passes it to swival. Unknown options are an error (a typo like
  --sesion would otherwise silently use the default session). Returns {:opts :args}."
  [argv]
  (let [[before after] (split-with #(not= "--" %) argv)
        no-defaults (update-vals spec #(dissoc % :default))
        defaults (into {} (keep (fn [[k v]] (when (contains? v :default) [k (:default v)]))) spec)]
    (loop [argv before opts {} pos []]
      (let [{o :opts a :args} (cli/parse-args argv {:spec no-defaults :restrict true})
            opts (merge opts o)]
        (if (empty? a)
          {:opts (assoc (merge defaults opts) :after-dashdash (vec (rest after)))
           :args (into pos (rest after))}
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

(def default-url "http://127.0.0.1:9100")

(defn- strip-slash [u] (str/replace u #"/+$" ""))

(defn resolve-server
  "Which server to talk to. Returns {:key :url :token}; :key names the server in the
  session store (the work dir for servers we started, so sessions survive a restart
  on a new port and the session-lost check still fires)."
  [opts]
  (let [managed (fn [[dir rec]]
                  {:key dir :url (:url rec) :dir dir
                   :token (some-> (:token-file rec) servers/read-token)})
        by-url (fn [u] {:key (strip-slash u) :url (strip-slash u) :token (resolve-token opts)})
        all (delay (servers/load-all))]
    (cond
      (:url opts) (by-url (:url opts))
      (:dir opts) (or (some-> (servers/find-for-dir @all (:dir opts)) managed)
                      (throw (ex-info (str "no server started for " (:dir opts) "; run: a2a start " (:dir opts))
                                      {::usage true})))
      (not-empty (System/getenv "A2A_URL")) (by-url (System/getenv "A2A_URL"))
      :else (or (some-> (servers/find-for-dir @all (str (fs/cwd))) managed)
                (assoc (by-url default-url) :fallback? true)))))

(defn connect
  "Resolve the RPC endpoint from the agent card. Returns a conn map."
  [opts]
  (let [{:keys [key url token fallback?]} (resolve-server opts)
        card (try (client/fetch-card url)
                  (catch clojure.lang.ExceptionInfo e
                    (if (and fallback? (= :connect (:code (ex-data e))))
                      (throw (ex-info (str "no server started for " (fs/cwd) " (a2a start), and nothing at "
                                           url " (" (ex-message e) ")")
                                      (assoc (ex-data e) :message nil)))
                      (throw e))))]
    {:server key
     :endpoint (client/card-endpoint card)
     :token token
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
        "progress" (eprintln (str "· turn " turn (when max_turns (str "/" max_turns))))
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

(defn- session-lost! [opts name context-id]
  (fail! opts :session-lost
         (str "session '" name "' is gone (server restarted?). "
              "Use --new to start a fresh context, or 'a2a forget " name "'.")
         {:session name :context-id context-id}))

(defn- check-session-alive!
  "Swival silently starts a new session for an unknown contextId (RESULTS T8).
  If we ran a task in this context before and the server lists none, it restarted."
  [opts conn name {:keys [context-id last-task-id]}]
  (when (and context-id last-task-id
             (empty? (client/list-tasks conn context-id)))
    (session-lost! opts name context-id)))

(defn cmd-send [opts args]
  (let [text (read-text opts args)
        conn (connect opts)
        name (:session opts)
        server (:server conn)
        known (when-not (:new opts) (sessions/lookup (sessions/load-all) server name))
        _ (check-session-alive! opts conn name known)
        ;; A new session gets a client-generated contextId, recorded *before* sending, so
        ;; `a2a tasks -s NAME` can see a long task while it runs, and a timeout or Ctrl-C
        ;; still leaves a usable session. Swival accepts an unknown contextId as a new
        ;; session (RESULTS T8).
        ctx (or (:context-id known) (str (random-uuid)))
        remember! (fn [context-id task-id]
                    (when context-id
                      (sessions/update! sessions/record server name context-id task-id)))
        _ (remember! ctx nil)
        task-seen? (atom false)
        result (try
                 (if (:stream opts)
                   (let [show (if (:quiet opts) (constantly nil) (progress-printer))]
                     (client/stream-message
                      conn text ctx
                      (fn [ev]
                        ;; Record the task id as soon as it shows up.
                        (when-let [tid (and (not @task-seen?) (or (:taskId ev) (:id ev)))]
                          (reset! task-seen? true)
                          (remember! (or (:contextId ev) ctx) tid))
                        (show ev))))
                   (client/task-summary (client/send-message conn text ctx)))
                 (catch clojure.lang.ExceptionInfo e
                   (if (= :timeout (:code (ex-data e)))
                     (fail! opts :timeout
                            (str "timed out after " (:timeout opts) "s; the task keeps running on the server."
                                 " Check it with: a2a tasks -s " name)
                            {:session name :context-id ctx})
                     (throw e))))]
    (when (and (:context-id result) (not= ctx (:context-id result)))
      (eprintln (str "a2a: note: server used contextId " (:context-id result) " instead of ours; recorded it")))
    (remember! (:context-id result) (:task-id result))
    (if (:edn opts)
      (emit-edn (assoc result :session name))
      (do (when (:text result) (println (:text result)))
          (when (not= "completed" (:state result))
            (eprintln (str "a2a: task " (:state result)
                           (when (= "failed" (:state result))
                             " (if it hit the turn cap, send \"continue\" to resume)"))))))
    (when (not= "completed" (:state result)) (exit! 2))))

(defn cmd-tasks [opts _]
  (let [conn (connect opts)
        name (:session opts)
        {:keys [context-id last-task-id]} (sessions/lookup (sessions/load-all) (:server conn) name)
        _ (when-not context-id (fail! opts :usage (str "no session '" name "' for " (:server conn))))
        tasks (client/list-tasks conn context-id)
        ;; Same check as send: an empty list for a context that ran a task means the
        ;; server forgot it; don't print an empty list as if all were well.
        _ (when (and last-task-id (empty? tasks)) (session-lost! opts name context-id))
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
  (let [card (client/fetch-card (:url (resolve-server opts)))]
    (if (:edn opts)
      (emit-edn card)
      (println (json/generate-string card {:pretty true})))))

(defn cmd-sessions [opts _]
  (let [server (:key (resolve-server opts))
        m (get (sessions/load-all) server)]
    (if (:edn opts)
      (emit-edn (or m {}))
      (if (empty? m)
        (println (str "no sessions for " server))
        (doseq [[n {:keys [context-id last-task-id updated]}] (sort-by key m)]
          (println (format "%-16s %s  last task %s  (%s)" n context-id (or last-task-id "-") updated)))))))

(defn cmd-forget [opts args]
  (let [name (or (first args) (fail! opts :usage "forget needs a session NAME"))]
    (sessions/update! sessions/forget (:key (resolve-server opts)) name)
    (when-not (:edn opts) (println (str "forgot session '" name "' (the server keeps it until its TTL)")))))

;; -----------------------------------------------------------------------------
;; Server commands
;; -----------------------------------------------------------------------------

(defn- public-record
  "Server record for output: no token file path, it's nobody's business."
  [dir rec]
  (-> rec (dissoc :token-file) (assoc :dir dir)))

(defn cmd-start [opts args]
  (let [extra (:after-dashdash opts)
        dirs (drop-last (count extra) args)
        _ (when (next dirs) (fail! opts :usage "start takes one DIR; swival args go after --"))
        _ (when (and (empty? dirs) (seq extra) (not (str/starts-with? (first extra) "-")))
            (fail! opts :usage (str "DIR goes before --: a2a start DIR -- SWIVAL-ARGS (got '"
                                    (first extra) "' after --)")))
        dir (or (first dirs) (str (fs/cwd)))
        cfg (merge (servers/load-config)
                   (select-keys opts [:model :base-url :provider :network :max-context-tokens
                                      :allow-all-commands]))
        cfg (update cfg :extra-args into extra)
        {:keys [dir record already?]} (servers/start! dir cfg)]
    (if (:edn opts)
      (emit-edn (assoc (public-record dir record) :already-running already?))
      (println (str (if already? "already running: " "started: ") dir "\n"
                    "  url " (:url record) "  pid " (:pid record) "  model " (:model record) "\n"
                    "  commands " (case (:commands record)
                                    :list "allowlist from swival.toml"
                                    :all "ALL (swival.toml says so)"
                                    :none "ALL (no allowlist; --allow-all-commands)"
                                    "?")
                    "\n  log " (:log record))))))

(defn- managed-dir!
  "Recorded server dir for --dir / DIR / cwd."
  [opts args]
  (let [d (or (first args) (:dir opts) (str (fs/cwd)))]
    (or (first (servers/find-for-dir (servers/load-all) d))
        (fail! opts :usage (str "no server started for " (servers/canonical d))))))

(defn cmd-stop [opts args]
  (let [{:keys [dir outcome kept?]} (servers/stop! (managed-dir! opts args))]
    (if (:edn opts)
      (emit-edn {:dir dir :outcome outcome :kept-record kept?})
      (println (str outcome ": " dir)))
    (when kept? (exit! 1))))

(defn cmd-ls [opts _]
  (let [rows (for [[dir rec] (sort-by key (servers/load-all))]
               (assoc (public-record dir rec) :status (servers/status rec)))]
    (if (:edn opts)
      (emit-edn (vec rows))
      (if (empty? rows)
        (println "no servers started (a2a start [DIR])")
        (doseq [{:keys [dir url pid status model]} rows]
          (println (format "%-14s %s  pid %-6s %s  %s" status url pid model dir)))))))

(def commands
  {"send" cmd-send "tasks" cmd-tasks "task" cmd-task "cancel" cmd-cancel
   "card" cmd-card "sessions" cmd-sessions "forget" cmd-forget
   "start" cmd-start "stop" cmd-stop "ls" cmd-ls})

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
    (catch Exception e
      (let [d (ex-data e)]
        (or (::exit d)
            ;; Anything else is a one-line error, never a stack trace.
            (let [msg (or (ex-message e) (str (.getName (class e))))]
              (if (some #{"--edn"} args)
                (emit-edn {:error {:code (or (:code d) :error) :message msg}})
                (eprintln (str "a2a: " msg)))
              1))))))

(defn -main [& args]
  (let [code (run args)]
    (flush)
    (System/exit code)))
