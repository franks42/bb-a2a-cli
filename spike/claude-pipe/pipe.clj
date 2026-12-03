;; Spike: drive `claude -p` in stream-json mode over a pipe from bb, two turns in one process.
;; Usage: bb pipe.clj WORKDIR [nono-args...]   (nono args go before `--` of nono run)
(def t0 (System/currentTimeMillis))
(defn log [& xs] (binding [*out* *err*] (apply println (str "+" (quot (- (System/currentTimeMillis) t0) 1000) "s") xs) (flush)))
(require '[babashka.process :as p] '[cheshire.core :as json] '[clojure.java.io :as io]
         '[clojure.string :as str])

(let [[workdir & nono-args] *command-line-args*
      keep-env ["HOME" "PATH" "TERM" "USER" "LOGNAME" "TMPDIR" "SHELL" "CLAUDE_CODE_OAUTH_TOKEN"
                "CLAUDE_CONFIG_DIR" "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC"]
      env (into {} (keep (fn [k] (when-let [v (System/getenv k)] [k v]))) keep-env)
      claude ["claude" "-p" "--input-format" "stream-json" "--output-format" "stream-json"
              "--verbose" "--tools" "" "--model" "haiku"]
      cmd (if (seq nono-args) (concat ["nono" "run"] nono-args ["--"] claude) claude)
      proc (p/process cmd {:dir workdir :env env :err :inherit})
      w (io/writer (:in proc))
      lines (lazy-seq (line-seq (io/reader (:out proc)))) ; line-seq reads its first line eagerly
      send! (fn [text]
              (.write w (str (json/generate-string {:type "user"
                                                    :message {:role "user" :content text}})
                             "\n"))
              (.flush w))
      ;; read events until this turn's "result"; return [result remaining-lines]
      turn (fn [lines]
             (loop [ls lines]
               (if-let [l (first ls)]
                 (let [ev (json/parse-string l true)]
                   (when-not (#{"result"} (:type ev))
                     (log "  event:" (:type ev) (or (:subtype ev) "")))
                   (if (= "result" (:type ev)) [ev (rest ls)] (recur (rest ls))))
                 [nil nil])))]
  (log "sending turn 1")
  (send! "Remember the number 4217. Reply only OK.")
  (let [[r1 ls] (turn lines)]
    (log :turn1 (select-keys r1 [:result :session_id :is_error :total_cost_usd]))
    (send! "What number did I ask you to remember? Reply with only the number.")
    (let [[r2 _] (turn ls)]
      (log :turn2 (select-keys r2 [:result :session_id :is_error :total_cost_usd]))
      (log "closing stdin")
      (.close w)
      (let [done @proc]
        (log :exit (:exit done))
        (when false
          (println "stderr (tail):") (println (str/join "\n" (take-last 8 (str/split-lines (:err done))))))))))
