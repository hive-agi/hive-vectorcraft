(ns hive-vectorcraft.headless-lifecycle-test
  "The life of the vectorcraft-cli child: hang, crash, late install, choice of version, reload,
   second initialize!. Every program here is hive-vectorcraft.fake-cli; no real one is started."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [hive-addon.protocol :as protocol]
            [hive-vectorcraft.addon :as addon]
            [hive-vectorcraft.fake-cli :as fake]
            [hive-vectorcraft.port :as port]
            [hive-vectorcraft.service :as service]
            [hive-vectorcraft.transport.headless :as headless]
            [malli.core :as m]))

(def entries
  {:engine (mapv #(hash-map :id % :label %) ["hang" "die" "echo" "picture"])
   :mcp [] :control ["engine.execute" "document.inspect" "app.quit"] :reference-revision "test"})

(def no-env (constantly nil))

(defn- transport [config] (headless/headless-transport (merge {:getenv no-env} config)))

(defn- mounted
  "An initialized addon with `config` and nothing from this machine's environment."
  [config]
  (doto (addon/addon-ctor (merge {:getenv no-env} config)) (protocol/initialize! {})))

(defn- close! [t] (protocol/shutdown! (mounted {:transport t})))

(defn- call [t command] (service/call entries t command {} 1))

(defn- hint [r] (str (get-in r [:error :hint])))

(def works {:ok {:program "0.27.0"}})

(deftest a-child-that-hangs-is-ended-and-replaced
  (let [dir (fake/tmp-dir) t (transport {:cli (fake/install! dir "0.27.0") :timeout-ms 700})]
    (try
      (let [r (fake/within 8000 #(call t "hang"))]
        (is (not= :blocked r) "the call has a time limit")
        (is (str/includes? (hint r) "700 ms")))
      (is (fake/gone? (first (fake/pids dir))) "the hung child was ended")
      (is (= works (fake/within 8000 #(call t "echo"))) "the next call works")
      (finally (fake/within 3000 #(close! t)) (fake/kill-all! dir)))))

(deftest a-running-call-blocks-neither-health-nor-shutdown
  (let [dir (fake/tmp-dir)
        a (mounted {:transport (transport {:cli (fake/install! dir "0.27.0") :timeout-ms 60000})})
        t (:transport @(:state a))
        running (future (call t "hang"))
        _ (Thread/sleep 1500)
        queued (future (call t "echo"))]
    (Thread/sleep 300)
    (try
      (is (= :ok (:status (fake/within 1500 #(protocol/health a)))))
      (is (nil? (fake/within 4000 #(protocol/shutdown! a))))
      (is (:error (deref running 4000 nil)) "the running call answers with an error")
      (is (:error (deref queued 4000 nil)) "a waiting call starts no child after shutdown!")
      (is (= 1 (count (fake/pids dir))))
      (is (every? fake/gone? (fake/pids dir)))
      (finally (fake/kill-all! dir)))))

(deftest a-child-that-never-greets-is-ended
  (let [dir (fake/tmp-dir) t (transport {:cli (fake/install! dir "0.27.0-mute") :start-timeout-ms 1500})]
    (try
      (is (:error (fake/within 8000 #(call t "echo"))))
      (is (every? fake/gone? (fake/pids dir)))
      (finally (fake/kill-all! dir)))))

(deftest a-child-that-dies-is-started-again
  (let [dir (fake/tmp-dir) t (transport {:cli (fake/install! dir "0.27.0")})]
    (try
      (is (str/includes? (hint (call t "die")) "exit 3"))
      (is (= works (call t "echo")))
      (testing "also when it dies between two calls, and the loss of its documents is told"
        (fake/kill-all! dir)
        (is (every? fake/gone? (fake/pids dir)))
        (is (= works (call t "echo")))
        (is (str/includes? (get-in (service/doctor entries t) [:ok :hint]) "documents")))
      (finally (close! t) (fake/kill-all! dir)))))

(deftest a-program-installed-after-a-failed-start-is-used
  (let [dir (fake/tmp-dir) t (transport {:cli (str dir "/" fake/program-name)})]
    (try
      (is (str/includes? (hint (call t "echo")) "Cannot start"))
      (is (false? (:available? (port/describe t))))
      (fake/install! dir "0.27.0")
      (is (true? (:available? (port/describe t))))
      (is (= works (call t "echo")))
      (finally (close! t) (fake/kill-all! dir)))))

(deftest an-old-program-first-on-the-path-is-passed-over
  (let [old (fake/tmp-dir) new (fake/tmp-dir)
        _ (fake/install! old "0.24.1")
        new-cli (fake/install! new "0.27.0")
        t (transport {:getenv {"PATH" (str "/nonexistent:" old ":" new)}})]
    (try
      (is (= works (call t "echo")))
      (is (= new-cli (:cli (port/describe t))))
      (is (empty? (fake/pids old)) "the old one served nothing")
      (is (str/includes? (get-in (service/doctor entries t) [:ok :hint]) "0.24.1") "doctor names it")
      (finally (close! t) (fake/kill-all! old) (fake/kill-all! new)))))

(deftest an-old-program-alone-is-refused-by-name-and-version
  (let [old (fake/tmp-dir) cli (fake/install! old "0.24.1")]
    (doseq [config [{:getenv {"PATH" old}} {:cli cli} {:getenv {"VECTORCRAFT_CLI" cli}}]
            :let [t (transport config) h (hint (call t "echo"))]]
      (is (str/includes? h (str cli " (0.24.1)")))
      (is (str/includes? h "0.27.0"))
      (is (empty? (fake/pids old)))
      (is (false? (:available? (port/describe t))))
      (is (str/includes? (get-in (service/doctor entries t) [:ok :hint]) "0.24.1"))
      (close! t))
    (fake/kill-all! old)))

(deftest health-and-doctor-start-no-session
  (let [dir (fake/tmp-dir) a (mounted {:cli (fake/install! dir "0.27.0")})]
    (is (= :ok (:status (protocol/health a))))
    (is (true? (get-in (service/doctor entries (:transport @(:state a))) [:ok :available?])))
    (is (empty? (fake/pids dir)))
    (protocol/shutdown! a)))

(deftest a-missing-program-is-named-by-health-and-doctor
  (doseq [[config named] [[{:cli "/nonexistent/vectorcraft-cli"} "/nonexistent/vectorcraft-cli"]
                          [{} "vectorcraft-cli"]]
          :let [a (mounted config)
                health (protocol/health a)
                doctor (:ok (service/doctor entries (:transport @(:state a))))]]
    (is (= :degraded (:status health)))
    (is (str/includes? (str (get-in health [:details :hint])) named))
    (is (str/includes? (:hint doctor) (str "Cannot start " named)))
    (is (str/includes? (:hint doctor) "0.27.0"))
    (is (not (str/includes? (:hint doctor) "calls run")))
    (is (false? (:available? doctor)))))

(deftest a-second-initialize-ends-the-first-child
  (let [dir (fake/tmp-dir) a (mounted {:cli (fake/install! dir "0.27.0")})]
    (try
      (is (= works (call (:transport @(:state a)) "echo")))
      (protocol/initialize! a {})
      (is (fake/gone? (first (fake/pids dir))))
      (is (= works (call (:transport @(:state a)) "echo")))
      (protocol/shutdown! a)
      (is (every? fake/gone? (fake/pids dir)))
      (finally (fake/kill-all! dir)))))

(deftest shutdown-ends-the-child-after-the-protocols-were-loaded-again
  (let [dir (fake/tmp-dir)
        a (mounted {:cli (fake/install! dir "0.27.0")})
        before (mapv (fn [v] [v @v]) (vals (ns-interns 'hive-vectorcraft.port)))]
    (is (= works (call (:transport @(:state a)) "echo")))
    (try
      (require 'hive-vectorcraft.port :reload)
      (protocol/shutdown! a)
      (is (every? fake/gone? (fake/pids dir)))
      (finally
        ;; The loaded namespaces still implement the first protocols: put those back.
        (doseq [[v value] before] (alter-var-root v (constantly value)))
        (fake/kill-all! dir)))))

(deftest a-picture-answer-keeps-its-text
  (let [dir (fake/tmp-dir) t (transport {:cli (fake/install! dir "0.27.0")})]
    (try (is (= {:ok {:path "/tmp/a.png" :width 40}} (call t "picture")))
         (finally (close! t) (fake/kill-all! dir)))))

(deftest a-method-that-needs-the-window-is-refused-with-the-reason
  (let [dir (fake/tmp-dir) t (transport {:cli (fake/install! dir "0.27.0")})
        r (service/control entries t "app.quit" {} 1)]
    (is (= :vectorcraft/needs-window (get-in r [:error :kind])))
    (is (str/includes? (hint r) ":control-port"))
    (is (empty? (fake/pids dir)))
    (close! t) (fake/kill-all! dir)))

(deftest the-configuration-reaches-the-transport
  (is (= {:read-roots ["/r"] :write-roots ["/w"] :timeout-ms 5}
         (select-keys (:config (addon/resolve-transport {:timeout-ms 5}
                                                        {:read-roots ["/r"] :write-roots ["/w"] :timeout-ms 9}
                                                        no-env))
                      [:read-roots :write-roots :timeout-ms]))))

(deftest the-declared-contracts-are-true
  (let [output (fn [f] (-> (get-in (m/function-schemas) ['hive-vectorcraft.transport.headless f :schema])
                           m/form last))]
    (is (m/validate (output 'headless-tool-call)
                    (headless/headless-tool-call {:method "engine.execute" :params {:command "c"}})))
    (doseq [reply [{:error {:message "bad"}} {:result {:isError true :content [{:text "x"}]}}
                   {:result {:content [{:type "text" :text "1"}]}}]]
      (is (m/validate (output 'mcp-result) (headless/mcp-result reply))))
    (is (not (m/validate (output 'mcp-result) {:error {:kind :k :hint "h"}})))))
