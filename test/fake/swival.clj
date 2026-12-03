;; Fake `swival --serve` for tests: card, auth, SendMessage/ListTasks.
;; Answers "cwd=<dir> base-dir=<dir>" so tests can check where it was started.
(require '[org.httpkit.server :as hk] '[cheshire.core :as json])

(let [argv (vec *command-line-args*)
      arg (fn [flag] (some (fn [[a b]] (when (= a flag) b)) (partition 2 1 argv)))
      port (parse-long (arg "--serve-port"))
      token (arg "--serve-auth-token")
      answer (str "cwd=" (System/getProperty "user.dir") " base-dir=" (arg "--base-dir")
                  " network=" (arg "--network") " model=" (arg "--model")
                  " extra=" (some #{"--extra-flag"} argv))
      tasks (atom {})]
  (when (some #{"--fail-start"} argv)
    (println "fake swival: refusing to start")
    (System/exit 7))
  (hk/run-server
   (fn [{:keys [uri request-method headers body]}]
     (cond
       (and (= :get request-method) (= uri "/.well-known/agent-card.json"))
       {:status 200 :body (json/generate-string {:supportedInterfaces [{:protocolBinding "JSONRPC" :url (str "http://127.0.0.1:" port "/")}]})}
       (not= (str "Bearer " token) (get headers "authorization")) {:status 401}
       :else
       (let [{:keys [id method params]} (json/parse-string (slurp body) true)
             ok #(hash-map :status 200 :body (json/generate-string {:jsonrpc "2.0" :id id :result %}))]
         (case method
           "SendMessage" (let [ctx (or (get-in params [:message :contextId]) (str (random-uuid)))
                               t {:id (str (random-uuid)) :contextId ctx
                                  :status {:state "completed" :message {:parts [{:text answer}]}}}]
                           (swap! tasks update ctx (fnil conj []) t)
                           (ok t))
           "ListTasks" (ok (get @tasks (:contextId params) []))
           (ok nil)))))
   {:port port :ip "127.0.0.1"})
  (println "fake swival listening on" port)
  @(promise))
