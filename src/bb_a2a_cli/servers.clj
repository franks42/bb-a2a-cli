(ns bb-a2a-cli.servers
  "Start, find and stop `swival --serve` processes, one per work directory.

  State (in the state dir, never inside a work dir):
    servers.edn    {\"/abs/dir\" {:url :port :pid :token-file :log :started}}
    tokens/*.token one 0600 file per server
    logs/*.log     server output"
  (:require [babashka.fs :as fs]
            [bb-a2a-cli.client :as client]
            [bb-a2a-cli.sessions :as sessions]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str]))

;; -----------------------------------------------------------------------------
;; Files
;; -----------------------------------------------------------------------------

(defn state-dir [] (str (fs/parent (sessions/state-file))))
(defn- servers-file [] (str (state-dir) "/servers.edn"))

(defn load-all []
  (let [f (servers-file)]
    (if (fs/exists? f) (or (edn/read-string (slurp f)) {}) {})))

(defn- save-all! [m]
  (let [f (servers-file) tmp (str f ".tmp")]
    (fs/create-dirs (fs/parent f))
    (spit tmp (with-out-str (pp/pprint m)))
    (fs/move tmp f {:replace-existing true :atomic-move true})
    m))

(defn- update-all! [f & args] (save-all! (apply f (load-all) args)))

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
   :extra-args []})

(defn load-config []
  (let [f (config-file)]
    (merge default-config (when (fs/exists? f) (edn/read-string (slurp f))))))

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

(defn- pid-alive? [pid]
  (boolean (some-> (java.lang.ProcessHandle/of (long pid)) (.orElse nil) (.isAlive))))

(defn- card-ok? [url]
  (try (client/fetch-card url :timeout-ms 2000) true
       (catch Exception _ false)))

(defn status [{:keys [pid url]}]
  (cond
    (not (pid-alive? pid)) "dead"
    (card-ok? url) "running"
    :else "not responding"))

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
  "Directories we refuse to serve: /, $HOME, and anything containing the state dir."
  [dir]
  (let [home (canonical (fs/home))
        state (canonical (doto (state-dir) fs/create-dirs))]
    (or (= dir "/") (= dir home)
        (str/starts-with? (str state "/") (str dir "/")))))

(defn- log-tail [log n]
  (when (fs/exists? log)
    (->> (str/split-lines (slurp log)) (take-last n) (str/join "\n"))))

(defn start!
  "Start Swival for DIR. Returns {:dir :record :already? bool}, or throws ex-info
  with {:type ::error}."
  [dir cfg & {:keys [ready-timeout-ms] :or {ready-timeout-ms 60000}}]
  (let [dir (canonical dir)
        existing (get (load-all) dir)]
    (cond
      (not (fs/directory? dir))
      (throw (ex-info (str "not a directory: " dir) {:type ::error}))

      (unsafe-dir? dir)
      (throw (ex-info (str "refusing to serve " dir ": too broad, or it contains the a2a state dir")
                      {:type ::error}))

      (and existing (not= "dead" (status existing)))
      {:dir dir :record existing :already? true}

      (not (:model cfg))
      (throw (ex-info (str "no model: pass --model or set :model in " (config-file)) {:type ::error}))

      :else
      (let [port (free-port)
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
                    :model (:model cfg) :network (:network cfg) :started (sessions/now)}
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

(defn- swival-pid?
  "Guard against a recycled pid: the process must be our swival --serve on PORT."
  [pid port]
  (let [h (some-> (java.lang.ProcessHandle/of (long pid)) (.orElse nil))
        cmd (some-> h .info .commandLine (.orElse nil))]
    (and h (.isAlive h)
         ;; commandLine can be unavailable; then trust the port being ours.
         (or (nil? cmd) (and (str/includes? cmd "--serve")
                             (str/includes? cmd (str "--serve-port " port)))))))

(defn stop!
  "Stop the server recorded for DIR (exact key). Returns the record and how it ended."
  [dir]
  (let [rec (get (load-all) dir)
        {:keys [pid port token-file]} rec
        h (some-> (java.lang.ProcessHandle/of (long pid)) (.orElse nil))
        outcome (cond
                  (not (and h (.isAlive h))) "was not running"
                  (not (swival-pid? pid port)) "pid now belongs to another process; not killed"
                  :else (do (.destroy h)
                            (when-not (try (.get (.onExit h) 10 java.util.concurrent.TimeUnit/SECONDS) true
                                           (catch java.util.concurrent.TimeoutException _ false))
                              (.destroyForcibly h))
                            "stopped"))]
    (fs/delete-if-exists token-file)
    (update-all! dissoc dir)
    {:dir dir :record rec :outcome outcome}))
