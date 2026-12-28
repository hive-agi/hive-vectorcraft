(ns hive-vectorcraft.transport.headless
  "Windowless transport over `vectorcraft-cli mcp --headless` (MCP JSON-RPC 2.0, one message per
   line on the child's stdin/stdout). No window, no port, no token: the CLI hosts an in-process
   VectorCraft session.

   One child serves all requests, one at a time. It starts on the first request; every request has
   a time limit. A child that ends, or that is ended because it did not answer, is replaced on the
   next request (its unsaved documents are lost; describe says so in :last-end). close-transport!
   and describe never wait for a running request.

   The program is :cli in the config, else $VECTORCRAFT_CLI, else vectorcraft-cli on PATH. One
   older than minimum-version never serves: on PATH the next one is taken, a configured one is
   refused. A child gets no DISPLAY, so that even a wrong program cannot open a window."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [hive-vectorcraft.port :as port]
            [malli.core :as m])
  (:import (java.io BufferedReader File InputStreamReader OutputStreamWriter Writer)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent TimeUnit)))

(def default-config
  "The program name (unless :cli or $VECTORCRAFT_CLI names one), its subcommand, how long a new
   child may take to greet and how long one request may take."
  {:cli "vectorcraft-cli" :args ["mcp" "--headless"] :start-timeout-ms 20000 :timeout-ms 120000})

(def minimum-version
  "The oldest VectorCraft this addon drives without a window; its catalogue is from that version."
  "0.27.0")

(def ^:private version-timeout-ms 5000)

(def ^:private install-advice
  (str "Install vectorcraft-cli " minimum-version " (inside the VectorCraft " minimum-version
       " AppImage, usr/bin/vectorcraft-cli) on PATH or set :cli / VECTORCRAFT_CLI."))

(def control->tool
  "The catalogued control methods a session without a window has, and the MCP tool behind each."
  {"document.inspect" "doc_inspect"
   "ui.render" "screenshot"
   "ui.screenshot" "screenshot"
   "app.open" "open_file"
   "app.save" "save_file"
   "app.export" "export"
   "engine.commands" "list_commands"})

(defn- needs-window
  "The refusal for a control method that no headless session has, or nil."
  [method]
  (when-not (or (= "engine.execute" method) (contains? control->tool method))
    (ex-info (str method " needs the open VectorCraft window. Set :control-port (with the control token) to use it; "
                  "without a window these control methods work: engine.execute, "
                  (str/join ", " (sort (keys control->tool))) ".")
             {:kind :vectorcraft/needs-window :refusal? true})))

;; ---------------------------------------------------------------- which program

(defn- version-parts [version]
  (some->> version (re-find #"(\d+)\.(\d+)\.(\d+)") rest (mapv parse-long)))

(defn- too-old? [version]
  (boolean (some-> (version-parts version) (compare (version-parts minimum-version)) neg?)))

(defn- executable? [^File f] (and (.isFile f) (.canExecute f)))

(defn- candidates
  "{:named string :found [path ...]}: what the configuration names and the programs that exist."
  [config getenv]
  (let [configured (:cli config)
        named (if (= configured (:cli default-config))
                (or (some-> (getenv "VECTORCRAFT_CLI") str/trim not-empty) configured)
                configured)
        files (if (str/includes? named "/")
                [(File. ^String named)]
                (for [dir (str/split (or (getenv "PATH") "") #":") :when (not (str/blank? dir))]
                  (File. ^String dir ^String named)))]
    {:named named :found (vec (distinct (map str (filter executable? files))))}))

(defn- choose
  "The program to run: {:cli path :version v :skipped note}, or {:cli named :hint why}. `version-of`
   answers a path's version, or nil when it is not known."
  [config getenv version-of]
  (let [{:keys [named found]} (candidates config getenv)
        known (map (juxt identity version-of) found)
        shown (fn [rows] (str/join ", " (map (fn [[path v]] (str path " (" v ")")) rows)))
        [old [[cli version]]] (split-with (comp too-old? second) known)]
    (cond
      cli (cond-> {:cli cli :version version}
            (seq old) (assoc :skipped (str "Passed over " (shown old) ": older than " minimum-version ".")))
      (seq old) {:cli named
                 :hint (str "Cannot start " (shown old) ": older than VectorCraft " minimum-version ". " install-advice)}
      :else {:cli named :hint (str "Cannot start " named ": no such program. " install-advice)})))

(defn- process-builder ^ProcessBuilder [config command]
  (let [builder (ProcessBuilder. ^java.util.List command)
        env (.environment builder)]
    (doseq [k ["DISPLAY" "WAYLAND_DISPLAY" "VECTORCRAFT_CONTROL_TOKEN" "VECTORCRAFT_CONTROL_TOKEN_FILE"]]
      (.remove env k))
    (doseq [[k v] (:env config)] (.put env (name k) (str v)))
    builder))

(defn- end-process!
  "End the process and everything it started."
  [^Process proc]
  (let [below (vec (iterator-seq (.iterator (.descendants proc))))]
    (.destroyForcibly proc)
    (run! #(.destroyForcibly ^java.lang.ProcessHandle %) below)))

(defn- ask-version
  "What `<cli> --version` says, as x.y.z; nil when it says none in time."
  [config cli]
  (try
    (let [out (File/createTempFile "vectorcraft-cli-version" ".txt")]
      (try
        (let [proc (.start (doto (process-builder config [cli "--version"])
                             (.redirectErrorStream true) (.redirectOutput out)))]
          (.close (.getOutputStream proc))
          (if (.waitFor proc version-timeout-ms TimeUnit/MILLISECONDS)
            (re-find #"\d+\.\d+\.\d+" (slurp out))
            (do (end-process! proc) nil)))
        (finally (.delete out))))
    (catch java.io.IOException _ nil)))

(defn- stamp [cli] (let [f (File. ^String cli)] [(.lastModified f) (.length f)]))

(defn- remembered-version [state cli]
  (let [{:keys [at version]} (get-in @state [:versions cli])]
    (when (= at (stamp cli)) version)))

(defn- version-of!
  "The version of `cli`, asked once for each state of the file."
  [state config cli]
  (or (remembered-version state cli)
      (let [at (stamp cli) version (ask-version config cli)]
        (swap! state assoc-in [:versions cli] {:at at :version version})
        version)))

;; ---------------------------------------------------------------- one child

(defn- daemon! [f] (doto (Thread. ^Runnable f "vectorcraft-cli") (.setDaemon true) (.start)))

(defn- finish!
  "End `child` for `reason` (the first reason stays), answer whoever waits for it, and forget it."
  [state {:keys [proc ended pending] :as child} reason]
  (deliver ended reason)
  (end-process! proc)
  (swap! state #(cond-> % (identical? child (:child %)) (-> (dissoc :child) (assoc :last-end @ended))))
  (run! #(deliver % {:ended @ended}) (vals @pending)))

(defn- parse-line [text]
  (try (json/read-str text :key-fn keyword) (catch Exception _ nil)))

(defn- read-replies!
  "Hand each reply line to the request with its id until the child closes its output."
  [state {:keys [^Process proc last-words pending] :as child}]
  (try
    (with-open [in (BufferedReader. (InputStreamReader. (.getInputStream proc) StandardCharsets/UTF_8))]
      (loop []
        (when-let [line (.readLine in)]
          (let [message (parse-line line)]
            (when-let [reply (and (map? message) (get @pending (:id message)))]
              (deliver reply {:reply message})))
          (recur))))
    (catch java.io.IOException _ nil))
  (let [exit (if (.waitFor proc 1000 TimeUnit/MILLISECONDS) (str "exit " (.exitValue proc)) "it closed its output")]
    (finish! state child (str "ended (" exit (some->> @last-words (str "; ")) ")"))))

(defn- keep-last-words! [{:keys [^Process proc last-words]}]
  (try
    (with-open [in (BufferedReader. (InputStreamReader. (.getErrorStream proc) StandardCharsets/UTF_8))]
      (loop []
        (when-let [line (.readLine in)]
          (when-not (str/blank? line) (reset! last-words (subs line 0 (min 300 (count line)))))
          (recur))))
    (catch java.io.IOException _ nil)))

(defn- send-line! [{:keys [^Writer in]} message]
  (locking in
    (.write in (str (json/write-str message) "\n"))
    (.flush in)))

(defn- ask!
  "Send one JSON-RPC request and wait at most `timeout-ms` for its reply. A child that does not
   answer in time is ended, because its session can no longer be trusted. Nothing is sent twice."
  [state {:keys [next-id pending ended] :as child} method params timeout-ms]
  (let [id (swap! next-id inc)
        reply (promise)
        lost "Its unsaved documents are lost and the command may have been done; the next call starts a new session."]
    (swap! pending assoc id reply)
    (when (realized? ended) (deliver reply {:ended @ended}))
    (daemon! #(try (send-line! child {:jsonrpc "2.0" :id id :method method :params params})
                   (catch java.io.IOException _ nil)))
    (let [answer (try (deref reply timeout-ms nil) (finally (swap! pending dissoc id)))]
      (cond
        (nil? answer)
        (do (finish! state child (str "did not answer in " timeout-ms " ms and was ended"))
            (throw (ex-info (str "vectorcraft-cli did not answer in " timeout-ms " ms and was ended. " lost) {})))
        (:ended answer)
        (throw (ex-info (str "vectorcraft-cli " (:ended answer) " before it answered. " lost) {}))
        :else (:reply answer)))))

(defn- unavailable [hint] (ex-info hint {:kind :vectorcraft/headless-unavailable :hint hint}))

(defn- launch!
  "Start `cli` and put it in the state, unless the transport was closed since `generation`."
  [state config cli generation]
  (let [command (vec (concat [cli] (:args config)
                             (mapcat #(vector "--automation-read-root" (str %)) (:read-roots config))
                             (mapcat #(vector "--automation-write-root" (str %)) (:write-roots config))))
        proc (try (.start (process-builder config command))
                  (catch java.io.IOException e
                    (throw (unavailable (str "Cannot start " cli ": " (ex-message e) ". " install-advice)))))
        child {:proc proc :next-id (atom 0) :pending (atom {}) :ended (promise) :server (promise)
               :last-words (atom nil)
               :in (OutputStreamWriter. (.getOutputStream ^Process proc) StandardCharsets/UTF_8)}
        now (swap! state #(cond-> % (= generation (:generation %)) (assoc :child child)))]
    (when-not (identical? child (:child now))
      (end-process! proc)
      (throw (ex-info "The vectorcraft-cli session was closed while it started." {})))
    (daemon! #(read-replies! state child))
    (daemon! #(keep-last-words! child))
    child))

(defn- greet!
  "The MCP handshake; refuses a program whose own answer says it is too old."
  [state child config cli]
  (try
    (let [reply (ask! state child "initialize"
                      {"protocolVersion" "2025-06-18" "capabilities" {}
                       "clientInfo" {"name" "hive-vectorcraft" "version" "0.2.0"}}
                      (:start-timeout-ms config))
          version (get-in reply [:result :serverInfo :version])]
      (when-let [error (:error reply)]
        (throw (ex-info (str cli " refused the MCP handshake: " (:message error)) {})))
      (when (too-old? version)
        (throw (unavailable (str "Cannot start " cli " (" version "): older than VectorCraft " minimum-version ". " install-advice))))
      (send-line! child {:jsonrpc "2.0" :method "notifications/initialized" :params {}})
      (deliver (:server child) version)
      child)
    (catch Exception e
      (finish! state child (str "could not be used: " (ex-message e)))
      (throw e))))

(defn- live-child!
  "The running child, or a new one. Each call looks again: neither a dead child nor a failed start
   is kept."
  [state config getenv generation]
  (let [{:keys [child] now :generation} @state]
    (when (not= generation now)
      (throw (ex-info "The vectorcraft-cli session was closed before this request ran." {})))
    (if (and child (not (realized? (:ended child))) (.isAlive ^Process (:proc child)))
      child
      (let [_ (when child (finish! state child "ended"))
            {:keys [cli hint]} (choose config getenv #(version-of! state config %))]
        (when hint (throw (unavailable hint)))
        (greet! state (launch! state config cli generation) config cli)))))

;; ---------------------------------------------------------------- requests and replies

(defn- string-keys
  "Keyword or string map keys as strings, deeply."
  [x]
  (cond
    (map? x) (into {} (map (fn [[k v]] [(if (keyword? k) (name k) (str k)) (string-keys v)]) x))
    (vector? x) (mapv string-keys x)
    :else x))

(defn headless-tool-call
  "The MCP tools/call {name, arguments} for one hive request: engine.execute -> run_command
   {command, params}; a known control method -> its MCP tool with the same params; any other
   method -> run_command (send-request refuses those first, they need the window)."
  [request]
  (let [{:keys [method params]} request
        args (string-keys (or params {}))]
    (if (= "engine.execute" method)
      {"name" "run_command"
       "arguments" {"command" (get args "command") "params" (or (get args "params") {})}}
      (if-let [tool (get control->tool method)]
        {"name" tool "arguments" args}
        {"name" "run_command" "arguments" {"command" method "params" args}}))))

(defn mcp-result
  "The {ok, result|error} shape core/response-line checks from one tools/call reply: the text of
   its content (a picture comes before its text; the picture itself is left out) parsed as JSON
   when it is JSON, else as it is; isError or a JSON-RPC error is {:ok false :error ...}."
  [reply]
  (let [text (some->> (get-in reply [:result :content]) (keep :text) seq (str/join "\n"))]
    (cond
      (:error reply) {:ok false :error (str (get-in reply [:error :message]))}
      (true? (get-in reply [:result :isError])) {:ok false :error (or text "tool error")}
      :else (let [parsed (some-> text parse-line)]
              {:ok true :result (if (some? parsed) parsed text)}))))

(defrecord HeadlessTransport [config state lock getenv]
  port/ControlTransport
  (send-request [_ request]
    (when-let [refusal (needs-window (:method request))] (throw refusal))
    (let [generation (:generation @state)]
      (locking lock
        (mcp-result (ask! state (live-child! state config getenv generation)
                          "tools/call" (headless-tool-call request) (:timeout-ms config))))))
  port/TransportInfo
  (describe [_]
    (let [{:keys [child last-end]} @state
          {:keys [cli version hint skipped]} (choose config getenv #(remembered-version state %))
          served (when child (deref (:server child) 0 nil))]
      (cond-> {:kind :headless :available? (nil? hint) :cli cli :program (or served version)}
        hint (assoc :hint hint)
        skipped (assoc :skipped skipped)
        last-end (assoc :last-end (str "The last vectorcraft-cli session " last-end "; its unsaved documents are lost.")))))
  port/TransportProbe
  (probe! [_] (choose config getenv #(version-of! state config %)) nil)
  port/TransportLifecycle
  (close-transport! [_]
    (let [[{:keys [child]}] (swap-vals! state #(-> % (dissoc :child :last-end) (update :generation (fnil inc 0))))]
      (when child (finish! state child "was closed")))
    nil))

(defn headless-transport
  "Build the windowless transport driving `vectorcraft-cli mcp --headless`; config overrides
   default-config (:cli, :args, :start-timeout-ms, :timeout-ms, :read-roots, :write-roots, :env,
   :getenv). The child starts on the first request."
  [config]
  (let [cfg (merge default-config config)]
    (->HeadlessTransport cfg (atom {:generation 0}) (Object.) (or (:getenv cfg) #(System/getenv ^String %)))))

(m/=> headless-tool-call [:=> [:cat [:map [:method :string]]] [:map ["name" :string] ["arguments" :map]]])
(m/=> mcp-result [:=> [:cat :map] [:or [:map [:ok [:= true]] [:result :any]] [:map [:ok [:= false]] [:error :string]]]])
(m/=> headless-transport [:=> [:cat [:maybe :map]] [:fn #(satisfies? port/ControlTransport %)]])
