(ns bb-a2a-cli.client
  "Stateless A2A v1.0 JSON-RPC client: agent card, RPC calls, SSE streaming.

  Errors are thrown as ex-info with {:type ::error, :code ..., :message ...}:
    :code is the JSON-RPC error code, or a keyword for transport problems
    (:http, :unauthorized, :rate-limited, :timeout, :connect)."
  (:require [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def card-path "/.well-known/agent-card.json")

(defn- fail [code message & [data]]
  (throw (ex-info (str message)
                  (merge {:type ::error :code code :message (str message)} data))))

(defn error? [e] (= ::error (:type (ex-data e))))

(defn- strip-slash [url] (str/replace url #"/+$" ""))

(defn- http-call
  "Run an http-client request, turning connect/timeout exceptions into ::error."
  [f]
  (try
    (f)
    (catch java.net.http.HttpTimeoutException _
      (fail :timeout "request timed out"))
    (catch java.net.ConnectException e
      (fail :connect (str "can't connect: " (or (ex-message e) "connection refused"))))
    (catch java.io.IOException e
      (fail :connect (str "connection error: " (ex-message e))))))

(defn- check-status
  "Map HTTP-level failures to ::error. Returns resp when status is 200."
  [{:keys [status body] :as resp}]
  (case (int status)
    200 resp
    401 (fail :unauthorized "unauthorized (401): check A2A_TOKEN")
    429 (fail :rate-limited "rate limited (429): Swival allows 60 RPC calls per minute")
    ;; Read the body only here: on 200 it may be a stream the caller still needs.
    (let [text (if (string? body) body (some-> body slurp))]
      (fail :http (str "HTTP " status (when (seq text) (str ": " (subs text 0 (min 300 (count text))))))))))

(defn fetch-card
  "GET the agent card (no auth needed on Swival)."
  [base-url & {:keys [timeout-ms] :or {timeout-ms 10000}}]
  (let [resp (http-call #(http/get (str (strip-slash base-url) card-path)
                                   {:throw false :timeout timeout-ms}))]
    (json/parse-string (:body (check-status resp)) true)))

(defn card-endpoint
  "RPC endpoint from the card: the first JSONRPC interface, else :url."
  [card]
  (or (some (fn [i] (when (or (nil? (:protocolBinding i))
                              (= "JSONRPC" (:protocolBinding i)))
                      (:url i)))
            (:supportedInterfaces card))
      (:url card)
      (fail :card "agent card has no RPC endpoint")))

(defn- uuid [] (str (random-uuid)))

(defn- rpc-request [method params]
  (json/generate-string {:jsonrpc "2.0" :id (uuid) :method method :params params}))

(defn- headers [token]
  (cond-> {"Content-Type" "application/json"
           "A2A-Version" "1.0"}
    token (assoc "Authorization" (str "Bearer " token))))

(defn- unwrap
  "Return :result of a JSON-RPC response, or throw its :error."
  [{:keys [error] :as body}]
  (if error
    (fail (:code error) (:message error) {:rpc-error error})
    (:result body)))

(defn rpc
  "Call METHOD with PARAMS (a map). Returns the JSON-RPC result."
  [{:keys [endpoint token timeout-ms]} method params]
  (let [resp (http-call #(http/post endpoint
                                    {:throw false
                                     :headers (headers token)
                                     :body (rpc-request method params)
                                     :timeout (or timeout-ms 30000)}))]
    (unwrap (json/parse-string (:body (check-status resp)) true))))

;; -----------------------------------------------------------------------------
;; Messages and tasks
;; -----------------------------------------------------------------------------

(defn message-params
  "SendMessage params for TEXT, continuing CONTEXT-ID when given."
  [text context-id]
  {:message (cond-> {:role "ROLE_USER"
                     :messageId (uuid)
                     :parts [{:text text}]}
              context-id (assoc :contextId context-id))})

(defn parts-text [parts]
  (->> parts (keep :text) (str/join "\n") not-empty))

(defn task-text
  "Answer text of a task: its status message, else its artifacts."
  [task]
  (or (parts-text (get-in task [:status :message :parts]))
      (some->> (:artifacts task) (mapcat :parts) parts-text)))

(defn task-summary [task]
  {:task-id (:id task)
   :context-id (:contextId task)
   :state (get-in task [:status :state])
   :text (task-text task)})

(defn send-message [conn text context-id]
  (rpc conn "SendMessage" (message-params text context-id)))

(defn get-task [conn id] (rpc conn "GetTask" {:id id}))

(defn list-tasks
  "Tasks for CONTEXT-ID. Swival returns a bare array; also accept {:tasks [...]}."
  [conn context-id]
  (let [r (rpc conn "ListTasks" {:contextId context-id})]
    (if (map? r) (:tasks r) r)))

(defn cancel-task [conn id] (rpc conn "CancelTask" {:id id}))

;; -----------------------------------------------------------------------------
;; SSE
;; -----------------------------------------------------------------------------

(defn sse-events
  "Lazy seq of {:event name :data parsed-json} from a reader of SSE text.
  Multi-line data fields are joined with newlines, per the SSE spec."
  [^java.io.BufferedReader rdr]
  (letfn [(step [ev data]
            (lazy-seq
             (let [line (.readLine rdr)]
               (cond
                 (nil? line)
                 (when (seq data) (list (emit ev data)))

                 (str/blank? line)
                 (if (seq data)
                   (cons (emit ev data) (step nil []))
                   (step nil []))

                 (str/starts-with? line ":") (step ev data)

                 :else
                 (let [[k v] (str/split line #":" 2)
                       v (some-> v (str/replace #"^ " ""))]
                   (case k
                     "event" (step v data)
                     "data" (step ev (conj data (or v "")))
                     (step ev data)))))))
          (emit [ev data]
            {:event ev
             :data (let [s (str/join "\n" data)]
                     (try (json/parse-string s true)
                          (catch Exception _ s)))})]
    (step nil [])))

(defn event-payload
  "The A2A event in an SSE data object. Swival sends bare events; the spec wraps
  them in a JSON-RPC response."
  [data]
  (if (and (map? data) (contains? data :jsonrpc))
    (unwrap data)
    data))

(defn terminal-state? [state]
  (contains? #{"completed" "failed" "canceled" "rejected" "input-required" "auth-required"}
             state))

(defn- append-text [a b]
  (cond (nil? a) b (nil? b) a :else (str a "\n" b)))

(defn accumulate
  "Fold one streaming event into {:task-id :context-id :state :status-text :artifact-text}."
  [acc ev]
  (let [state (get-in ev [:status :state])
        status-text (parts-text (get-in ev [:status :message :parts]))]
    (cond-> acc
      (:taskId ev) (assoc :task-id (:taskId ev))
      (and (:id ev) (:status ev)) (assoc :task-id (:id ev))
      (:contextId ev) (assoc :context-id (:contextId ev))
      state (assoc :state state)
      status-text (assoc :status-text status-text)
      (:artifact ev) (update :artifact-text append-text
                             (parts-text (get-in ev [:artifact :parts])))
      ;; :artifacts comes from a whole Task snapshot, which holds every artifact so
      ;; far: replace, don't append, or streamed artifacts would be counted twice.
      (:artifacts ev) (assoc :artifact-text
                             (some->> (:artifacts ev) (mapcat :parts) parts-text)))))

(defn stream-summary
  "Final {:task-id :context-id :state :text} from an accumulated stream."
  [acc]
  (-> acc
      (assoc :text (or (:status-text acc) (:artifact-text acc)))
      (select-keys [:task-id :context-id :state :text])))

(defn stream-message
  "SendStreamingMessage. Calls (on-event payload) for each event and returns the
  final summary {:task-id :context-id :state :text}."
  [{:keys [endpoint token timeout-ms]} text context-id on-event]
  (let [resp (http-call #(http/post endpoint
                                    {:throw false
                                     :as :stream
                                     :headers (assoc (headers token) "Accept" "text/event-stream")
                                     :body (rpc-request "SendStreamingMessage"
                                                        (message-params text context-id))
                                     :timeout timeout-ms}))
        _ (check-status resp)
        ctype (str (get-in resp [:headers "content-type"]))]
    (with-open [rdr (io/reader (:body resp))]
      (if-not (str/includes? ctype "text/event-stream")
        ;; Some servers answer a streaming call with a plain JSON-RPC response.
        (let [r (unwrap (json/parse-string (slurp rdr) true))]
          (on-event r)
          (task-summary r))
        (stream-summary
         (reduce (fn [acc {:keys [data]}]
                   (let [ev (event-payload data)]
                     (on-event ev)
                     (accumulate acc ev)))
                 {}
                 (sse-events rdr)))))))
