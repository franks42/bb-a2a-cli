(ns bb-a2a-cli.sessions
  "Local map of session names to A2A contextIds, keyed by server: the work dir for
  servers started with `a2a start`, else the server URL:
    {\"/abs/dir\" {\"default\" {:context-id \"...\" :last-task-id \"...\"
                              :created \"...\" :updated \"...\"}}}
  Holds no secrets: never put the token here."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.pprint :as pp]))

(def ^:dynamic *state-file* "Override for tests." nil)

(defn state-file []
  (or *state-file*
      (let [base (or (System/getenv "A2A_STATE_DIR")
                     (some-> (System/getenv "XDG_STATE_HOME") (str "/bb-a2a"))
                     (str (fs/home) "/.local/state/bb-a2a"))]
        (str base "/sessions.edn"))))

(defn read-edn-file
  "EDN from FILE, {} if it doesn't exist. A damaged file is a one-line error naming it."
  [file]
  (if (fs/exists? file)
    (try (or (edn/read-string (slurp file)) {})
         (catch Exception e
           (throw (ex-info (str "can't read " file ": " (ex-message e)) {:code :bad-file}))))
    {}))

(defonce ^:private jvm-lock (Object.))

(defn call-with-lock
  "Call F while holding an exclusive lock on LOCK-FILE, so concurrent a2a processes
  take turns (closing the channel releases the lock). File locks are per process, so
  threads of one process (tests) also take a JVM monitor first."
  [lock-file f]
  (locking jvm-lock
    (fs/create-dirs (fs/parent lock-file))
    (with-open [ch (java.nio.channels.FileChannel/open
                    (fs/path lock-file)
                    (into-array java.nio.file.OpenOption
                                [java.nio.file.StandardOpenOption/CREATE
                                 java.nio.file.StandardOpenOption/WRITE]))]
      (.lock ch)
      (f))))

(defn load-all
  ([] (load-all (state-file)))
  ([file] (read-edn-file file)))

(defn save-all!
  "Write atomically (temp file + move), so a crash can't leave half a file."
  ([m] (save-all! (state-file) m))
  ([file m]
   (fs/create-dirs (fs/parent file))
   (let [tmp (str file ".tmp")]
     (spit tmp (with-out-str (pp/pprint m)))
     (fs/move tmp file {:replace-existing true :atomic-move true}))
   m))

(defn lookup [all server name] (get-in all [server name]))

(defn now [] (str (java.time.Instant/now)))

(defn record
  "Record that session NAME on SERVER used CONTEXT-ID and last ran TASK-ID."
  [all server name context-id task-id]
  (update-in all [server name]
             (fn [s]
               ;; A new context starts a fresh record (drops the old last task).
               (let [s (if (= context-id (:context-id s)) s {:created (now)})]
                 (cond-> (assoc s :context-id context-id :updated (now))
                   task-id (assoc :last-task-id task-id))))))

(defn forget [all server name]
  (let [m (dissoc (get all server) name)]
    (if (empty? m) (dissoc all server) (assoc all server m))))

(defn update!
  "Read-modify-write the session file under a lock: two concurrent sends don't lose
  each other's records."
  [f & args]
  (let [file (state-file)]
    (call-with-lock (str file ".lock")
                    #(save-all! file (apply f (load-all file) args)))))
