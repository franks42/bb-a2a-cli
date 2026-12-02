(ns bb-a2a-cli.sessions
  "Local map of session names to A2A contextIds, keyed by server URL:
    {\"http://127.0.0.1:9100\" {\"default\" {:context-id \"...\" :last-task-id \"...\"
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

(defn load-all
  ([] (load-all (state-file)))
  ([file]
   (if (fs/exists? file)
     (or (edn/read-string (slurp file)) {})
     {})))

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

(defn update! [f & args]
  (let [file (state-file)]
    (save-all! file (apply f (load-all file) args))))
