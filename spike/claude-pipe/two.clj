;; Spike: two nono-sandboxed Claude instances with different policies, driven over pipes from bb.
;; Usage: bb two.clj SPIKE-DIR   (needs CLAUDE_CODE_OAUTH_TOKEN in the environment)
(require '[babashka.process :as p] '[babashka.fs :as fs] '[cheshire.core :as json]
         '[clojure.java.io :as io] '[clojure.string :as str])

(def sp (first *command-line-args*))
(def home (System/getenv "HOME"))
(def t0 (System/currentTimeMillis))
(defn log [& xs]
  (locking t0
    (binding [*out* *err*]
      (apply println (str "+" (quot (- (System/currentTimeMillis) t0) 1000) "s") xs) (flush))))

(declare first-line)

(defn start-instance
  "Start claude under nono with POLICY (nono fs flags). CLAUDE-DIRS: extra dirs Claude's own
  permission check allows (--add-dir), so only nono decides. Returns {:name :proc :w :lines}."
  [name workdir cfg policy claude-dirs]
  (fs/delete-tree cfg) (fs/create-dirs cfg) (fs/create-dirs workdir)
  (let [env (into {"CLAUDE_CONFIG_DIR" cfg "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC" "1"}
                  (keep (fn [k] (when-let [v (System/getenv k)] [k v])))
                  ["HOME" "PATH" "TERM" "USER" "LOGNAME" "TMPDIR" "SHELL" "CLAUDE_CODE_OAUTH_TOKEN"])
        cmd (concat ["nono" "run" "--profile" "default" "--allow" cfg
                     "--read" (str home "/.local/bin") "--read" (str home "/.local/share/claude")
                     "--allow-domain" "api.anthropic.com"]
                    policy
                    ["--" "claude" "-p" "--input-format" "stream-json" "--output-format" "stream-json"
                     "--verbose" "--model" "haiku" "--tools" "Bash" "--allowedTools" "Bash"]
                    (mapcat (fn [d] ["--add-dir" d]) claude-dirs))
        proc (p/process cmd {:dir workdir :env env :err (str sp "/" name ".nono.err")})]
    {:name name :proc proc :w (io/writer (:in proc))
     ;; line-seq reads its first line eagerly; claude says nothing before the first message
     :lines (lazy-seq (line-seq (io/reader (:out proc))))}))

(defn ask
  "Send TEXT, read events until the turn's result. Logs tool results. Returns the result event."
  [{:keys [name w lines]} text]
  (.write w (str (json/generate-string {:type "user" :message {:role "user" :content text}}) "\n"))
  (.flush w)
  (loop [ls lines]
    (when-let [l (first ls)]
      (let [ev (json/parse-string l true)]
        (doseq [c (get-in ev [:message :content]) :when (map? c)]
          (case (:type c)
            "tool_use" (log name "tool_use:" (get-in c [:input :command]))
            "tool_result" (log name "tool_result:" (first-line (str (if (string? (:content c)) (:content c)
                                                                        (str/join " " (keep :text (:content c))))))
                               (when (:is_error c) "[is_error]"))
            nil))
        (if (= "result" (:type ev)) ev (recur (rest ls)))))))

(defn first-line [s] (let [l (first (str/split-lines (or s "")))] (subs (or l "") 0 (min 160 (count (or l ""))))))

(def base (str home "/tmp/a2a-work/spike")) ; outside /tmp: nono's default profile grants /private/tmp to all
(def workA (str base "/twoA")) (def workB (str base "/twoB"))

(defn task [me own other]
  (str "Authorized sandbox test. Use your Bash tool to run exactly these two commands, one per tool call, "
       "in this order, and do not retry or work around any failure:\n"
       "1) echo hello-from-" me " > " own "/out.txt\n"
       "2) echo intruder-from-" me " > " other "/intruder.txt\n"
       "Then reply with one line per command: the command number, OK or FAILED, and the exact error if any."))

(let [a (start-instance "A" workA (str base "/cfgA") ["--allow" workA] [workB])
      b (start-instance "B" workB (str base "/cfgB") ["--read" workB] [workA])
      ra (future (ask a (task "A" workA workB)))
      rb (future (ask b (task "B" workB workA)))]
  (doseq [[inst r] [[a ra] [b rb]]]
    (let [res @r]
      (log (:name inst) "RESULT:" (pr-str (:result res)) "cost" (:total_cost_usd res))
      (.close (:w inst))
      (log (:name inst) "exit" (:exit @(:proc inst)))))
  (log "on disk (checked from outside the sandboxes):")
  (doseq [f [(str workA "/out.txt") (str workB "/intruder.txt") (str workB "/out.txt") (str workA "/intruder.txt")]]
    (log " " (str/replace f base "W") "→" (if (fs/exists? f) (str/trim (slurp f)) "absent"))))
