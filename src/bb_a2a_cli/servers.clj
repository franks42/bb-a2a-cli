(ns bb-a2a-cli.servers
  "Start, find and stop `swival --serve` processes, one per work directory.

  State (in the state dir, never inside a work dir):
    servers.edn    {\"/abs/dir\" {:url :port :pid :token-file :log :started :commands}}
    tokens/*.token one 0600 file per server
    logs/*.log     server output"
  (:require [babashka.fs :as fs]
            [bb-a2a-cli.client :as client]
            [bb-a2a-cli.sessions :as sessions]
            [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str]))

;; -----------------------------------------------------------------------------
;; Files
;; -----------------------------------------------------------------------------

(defn state-dir [] (str (fs/parent (sessions/state-file))))
(defn- servers-file [] (str (state-dir) "/servers.edn"))

(defn load-all [] (sessions/read-edn-file (servers-file)))

(defn- save-all! [m]
  (let [f (servers-file) tmp (str f ".tmp")]
    (fs/create-dirs (fs/parent f))
    (spit tmp (with-out-str (pp/pprint m)))
    (fs/move tmp f {:replace-existing true :atomic-move true})
    m))

(defn- update-all! [f & args]
  (sessions/call-with-lock (str (servers-file) ".lock")
                           #(save-all! (apply f (load-all) args))))

(defn read-token [token-file] (str/trim (slurp token-file)))

(defn config-file []
  (str (or (not-empty (System/getenv "XDG_CONFIG_HOME")) (str (fs/home) "/.config"))
       "/bb-a2a/config.edn"))

(def default-config
  {:swival "swival"
   :provider "generic"
   :base-url "http://127.0.0.1:8123/v1"
   :model nil
   :max-context-tokens nil
   :network "provider-only"
   :extra-args []
   :allow-all-commands false})

(defn load-config []
  (let [f (config-file)
        m (sessions/read-edn-file f)]
    (when-not (map? m)
      (throw (ex-info (str f " must hold one EDN map, e.g. {:model \"...\"}") {:type ::error})))
    (merge default-config m)))

(defn check-config!
  "Settings swival can't start without must be non-blank strings (a nil would end up
  in the argv and crash ProcessBuilder)."
  [cfg]
  (doseq [k [:model :swival :provider :base-url]]
    (let [v (get cfg k)]
      (when-not (and (string? v) (not (str/blank? v)))
        (throw (ex-info (str "no " (name k) ": pass --" (name k) " or set " k " in " (config-file))
                        {:type ::error}))))))

;; -----------------------------------------------------------------------------
;; Lookup
;; -----------------------------------------------------------------------------

(defn canonical [dir] (str (fs/canonicalize (fs/absolutize dir))))

(defn find-for-dir
  "Record whose dir is DIR or its nearest ancestor. Returns [dir record] or nil."
  [all dir]
  (let [d (canonical dir)]
    (->> all
         (filter (fn [[k _]] (or (= d k) (str/starts-with? d (str k "/")))))
         (sort-by (comp - count key))
         first)))

(defn- handle [pid]
  (some-> (java.lang.ProcessHandle/of (long pid)) (.orElse nil)))

(defn process-check
  "What PID is now: :gone, :ours (a swival --serve on PORT), :other (the pid was
  recycled), or :unknown (alive, but its command line can't be read)."
  [pid port]
  (let [h (handle pid)]
    (if-not (and h (.isAlive h))
      :gone
      (let [cmd (some-> h .info .commandLine (.orElse nil))]
        (cond (nil? cmd) :unknown
              (and (str/includes? cmd "--serve")
                   (str/includes? cmd (str "--serve-port " port))) :ours
              :else :other)))))

(defn- card-ok? [url]
  (try (client/fetch-card url :timeout-ms 2000) true
       (catch Exception _ false)))

(defn status [{:keys [pid port url]}]
  (case (process-check pid port)
    (:gone :other) "dead"
    (if (card-ok? url) "running" "not responding")))

;; -----------------------------------------------------------------------------
;; Start / stop
;; -----------------------------------------------------------------------------

(defn- free-port []
  (with-open [s (java.net.ServerSocket. 0 0 (java.net.InetAddress/getByName "127.0.0.1"))]
    (.getLocalPort s)))

(defn- new-token []
  (let [b (byte-array 24)]
    (.nextBytes (java.security.SecureRandom.) b)
    (apply str (map #(format "%02x" (bit-and % 0xff)) b))))

(defn- write-secret! [path content]
  (fs/create-dirs (fs/parent path))
  (fs/delete-if-exists path)
  (fs/create-file path {:posix-file-permissions "rw-------"})
  (spit path content))

(defn- slug [dir]
  (str (str/replace (fs/file-name dir) #"[^A-Za-z0-9._-]" "_")
       "-" (subs (format "%08x" (hash dir)) 0 8)))

(defn allowlist
  "What DIR/swival.toml says about commands: :list, :all, or :none (no file, or no
  `commands` key: Swival 1.9.7 then allows every command). Line-based, not a TOML parser."
  [dir]
  (let [f (fs/file dir "swival.toml")
        v (when (fs/exists? f)
            (some #(second (re-matches #"\s*commands\s*=\s*(.*)" %)) (str/split-lines (slurp f))))]
    (cond (nil? v) :none
          (str/starts-with? v "[") :list
          :else :all)))

(defn swival-command
  "argv for `swival --serve` in DIR. The token is passed on the command line,
  the only way Swival 1.9.7 accepts it."
  [cfg dir port token]
  (let [{:keys [swival provider base-url model max-context-tokens network extra-args]} cfg]
    (cond-> [swival "--serve" "--serve-host" "127.0.0.1" "--serve-port" (str port)
             "--serve-auth-token" token
             "--provider" provider "--base-url" base-url "--model" model
             "--base-dir" dir "--no-history" "--no-memory" "--no-continue"]
      max-context-tokens (into ["--max-context-tokens" (str max-context-tokens)])
      network (into ["--network" network])
      (seq extra-args) (into extra-args))))

(defn unsafe-dir?
  "Directories we refuse to serve: /, $HOME or any parent of it, and anything
  containing the state dir. DIR is canonical."
  [dir]
  (let [holds? (fn [d] (str/starts-with? (str (canonical d) "/") (str dir "/")))]
    (or (= dir "/") (holds? (fs/home)) (holds? (state-dir)))))

(defn- log-tail [log n]
  (when (fs/exists? log)
    (->> (str/split-lines (slurp log)) (take-last n) (str/join "\n"))))

(declare start-locked!)

(defn start!
  "Start Swival for DIR. Returns {:dir :record :already? bool}, or throws ex-info
  with {:type ::error}. Holds a per-dir lock, so two starts for one dir can't race."
  [dir cfg & opts]
  (let [dir (canonical dir)]
    (sessions/call-with-lock (str (state-dir) "/locks/" (slug dir) ".lock")
                             #(apply start-locked! dir cfg opts))))

(defn- start-locked!
  [dir cfg & {:keys [ready-timeout-ms] :or {ready-timeout-ms 60000}}]
  (let [existing (get (load-all) dir)
        commands (allowlist dir)]
    (cond
      (not (fs/directory? dir))
      (throw (ex-info (str "not a directory: " dir) {:type ::error}))

      (unsafe-dir? dir)
      (throw (ex-info (str "refusing to serve " dir ": too broad (/, $HOME or a parent of it), "
                           "or it contains the a2a state dir")
                      {:type ::error}))

      (and existing (not= "dead" (status existing)))
      {:dir dir :record existing :already? true}

      (and (= :none commands) (not (:allow-all-commands cfg)))
      (throw (ex-info (str "no command allowlist in " dir "/swival.toml, so swival would allow every "
                           "command. Add one, e.g.\n  commands = [\"ls\", \"cat\", \"grep\"]\n"
                           "or pass --allow-all-commands.")
                      {:type ::error}))

      :else
      (let [_ (check-config! cfg)
            port (free-port)
            token (new-token)
            id (slug dir)
            token-file (str (state-dir) "/tokens/" id ".token")
            log (str (state-dir) "/logs/" id ".log")
            _ (write-secret! token-file (str token "\n"))
            _ (fs/create-dirs (fs/parent log))
            pb (doto (ProcessBuilder. ^java.util.List (swival-command cfg dir port token))
                 (.directory (io/file dir))
                 (.redirectErrorStream true)
                 (.redirectOutput (java.lang.ProcessBuilder$Redirect/appendTo (io/file log)))
                 (.redirectInput (java.lang.ProcessBuilder$Redirect/from (io/file "/dev/null"))))
            proc (try (.start pb)
                      (catch java.io.IOException e
                        (fs/delete-if-exists token-file)
                        (throw (ex-info (str "can't run " (:swival cfg) ": " (ex-message e)) {:type ::error}))))
            url (str "http://127.0.0.1:" port)
            record {:url url :port port :pid (.pid proc) :token-file token-file :log log
                    :model (:model cfg) :network (:network cfg) :commands commands
                    :started (sessions/now)}
            deadline (+ (System/currentTimeMillis) ready-timeout-ms)]
        (loop []
          (cond
            (card-ok? url)
            (do (update-all! assoc dir record)
                {:dir dir :record record :already? false})

            (not (.isAlive proc))
            (do (fs/delete-if-exists token-file)
                (throw (ex-info (str "swival exited (code " (.exitValue proc) "). Log " log ":\n"
                                     (log-tail log 15))
                                {:type ::error})))

            (> (System/currentTimeMillis) deadline)
            (do (.destroy proc)
                (fs/delete-if-exists token-file)
                (throw (ex-info (str "swival didn't answer within " (quot ready-timeout-ms 1000)
                                     "s; stopped it. Log: " log)
                                {:type ::error})))

            :else (do (Thread/sleep 250) (recur))))))))

(defn- wait-exit [h secs]
  (try (.get (.onExit h) secs java.util.concurrent.TimeUnit/SECONDS) true
       (catch java.util.concurrent.TimeoutException _ false)))

(defn- kill-tree!
  "SIGTERM swival, then its leftover descendants (agent commands under nono); force
  whatever is still alive after a grace period. True if swival is gone."
  [h]
  (let [kids (vec (.toArray (.descendants h)))]
    (.destroy h)
    (when-not (wait-exit h 10) (.destroyForcibly h) (wait-exit h 5))
    (doseq [k kids :when (.isAlive k)] (.destroy k))
    (doseq [k kids :when (and (.isAlive k) (not (wait-exit k 2)))] (.destroyForcibly k))
    (not (.isAlive h))))

(defn stop!
  "Stop the server recorded for DIR (exact key). Returns {:dir :record :outcome :kept?}.
  The record and token are removed only when the server is known to be gone; else
  they stay, so `a2a ls` still shows it."
  [dir]
  (let [rec (get (load-all) dir)
        {:keys [pid port token-file]} rec
        [outcome gone?]
        (case (process-check pid port)
          :gone ["was not running" true]
          :other ["was not running (its pid now belongs to another process)" true]
          :unknown [(str "can't identify pid " pid " (command line unreadable), so not killed; "
                         "kill it yourself, then run a2a stop again") false]
          :ours (if (kill-tree! (handle pid))
                  ["stopped" true]
                  [(str "pid " pid " is still running after SIGKILL") false]))]
    (when gone?
      (fs/delete-if-exists token-file)
      (update-all! dissoc dir))
    {:dir dir :record rec :outcome outcome :kept? (not gone?)}))
