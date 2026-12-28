(ns hive-vectorcraft.transport.headless
  "Windowless transport over `vectorcraft-cli mcp --headless` (MCP JSON-RPC 2.0 newline-delimited
   on the child's stdin/stdout). No window, no port, no token: the CLI hosts an in-process
   VectorCraft engine session. One child process is started lazily on the first request and
   reused; requests are serialized through a lock; close-transport! destroys the child. The
   program is vectorcraft-cli: :cli in the config, else $VECTORCRAFT_CLI, else vectorcraft-cli on
   PATH."
  (:require [clojure.data.json :as json]
            [hive-vectorcraft.port :as port]
            [malli.core :as m])
  (:import (java.io BufferedReader BufferedWriter InputStreamReader OutputStreamWriter)
           (java.nio.charset StandardCharsets)))

(def default-config
  "The program name (unless :cli or $VECTORCRAFT_CLI names one) and its subcommand."
  {:cli "vectorcraft-cli" :args ["mcp" "--headless"]})

(def control->tool
  "How a catalogued control method maps onto an MCP tool of `vectorcraft-cli mcp --headless`."
  {"document.inspect" "doc_inspect"
   "ui.inspect" "ui_inspect"
   "ui.render" "screenshot"
   "ui.screenshot" "screenshot"
   "app.open" "open_file"
   "app.save" "save_file"
   "app.export" "export"
   "engine.commands" "list_commands"
   "document.export" "export"})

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
   method -> run_command, which the server refuses when it does not run it headless."
  [request]
  (let [{:keys [method params]} request
        args (string-keys (or params {}))]
    (if (= "engine.execute" method)
      {"name" "run_command"
       "arguments" {"command" (get args "command") "params" (or (get args "params") {})}}
      (if-let [tool (get control->tool method)]
        {"name" tool "arguments" args}
        {"name" "run_command" "arguments" {"command" method "params" args}}))))

(defn- parse-line [text]
  (try (json/read-str text :key-fn keyword) (catch Exception _ nil)))

(defn mcp-result
  "The {ok, result|error} shape core/response-line checks from one tools/call reply: content's
   first text is parsed as JSON when it is JSON, else kept as text; isError or a JSON-RPC error
   is {:ok false :error ...}."
  [reply]
  (cond
    (:error reply) {:ok false :error (str (get-in reply [:error :message]))}
    (true? (get-in reply [:result :isError]))
    {:ok false :error (str (or (get-in reply [:result :content 0 :text]) "tool error"))}
    :else
    (let [text (get-in reply [:result :content 0 :text])
          parsed (if (string? text) (parse-line text) nil)]
      {:ok true :result (if (some? parsed) parsed text)})))

(defn- rpc!
  "Send one JSON-RPC request through the injected line client `{:send-line f :read-line f}` and
   read until the reply with `id` arrives; lines that are not its reply (notifications, logs) are
   skipped. Returns the reply map."
  [{:keys [send-line read-line]} id method params]
  (send-line (str (json/write-str {:jsonrpc "2.0" :id id :method method :params params}) "\n"))
  (loop [n 0]
    (when (> n 200000)
      (throw (ex-info "vectorcraft-cli mcp: too many lines before the reply" {})))
    (let [line (read-line)]
      (when (nil? line)
        (throw (ex-info "vectorcraft-cli mcp closed stdout without a reply" {})))
      (let [msg (parse-line line)]
        (if (and (map? msg) (= id (:id msg)))
          msg
          (recur (inc n)))))))

(defn- initialize!
  "Run the MCP handshake on a line client: initialize then notifications/initialized. Returns the
   client with :server-info (serverInfo map from the reply, for doctor's version check)."
  [client]
  (let [reply (rpc! client 0 "initialize" {"protocolVersion" "2025-06-18" "capabilities" {}
                                           "clientInfo" {"name" "hive-vectorcraft" "version" "0.2.0"}})]
    (when (:error reply)
      (throw (ex-info (str "vectorcraft-cli mcp initialize failed: " (get-in reply [:error :message])) {})))
    ((:send-line client) (str (json/write-str {:jsonrpc "2.0" :method "notifications/initialized" "params" {}}) "\n"))
    (assoc client :server-info (get-in reply [:result :serverInfo]))))

(defn- program [config getenv]
  (or (:cli config) (some-> (getenv "VECTORCRAFT_CLI") not-empty) (:cli default-config)))

(defn- start-process
  "Start the CLI; {:in :out :proc :err-drain} or {:error refusal} when the program cannot start."
  [config getenv]
  (let [cli (program config getenv)
        args (vec (or (:args config) (:args default-config)))
        roots (vec (concat (mapcat #(vector "--automation-read-root" %) (:read-roots config))
                           (mapcat #(vector "--automation-write-root" %) (:write-roots config))))]
    (try
      (let [pb (ProcessBuilder. ^java.util.List (vec (cons cli (concat args roots))))]
        (doseq [[k v] (or (:env config) {})] (.put (.environment pb) (str k) (str v)))
        (let [proc (.start pb)]
          {:proc proc
           :in (BufferedWriter. (OutputStreamWriter. (.getOutputStream proc) StandardCharsets/UTF_8))
           :out (BufferedReader. (InputStreamReader. (.getInputStream proc) StandardCharsets/UTF_8))
           :err-drain (future (slurp (.getErrorStream proc)))}))
      (catch java.io.IOException e
        {:error {:kind :vectorcraft/headless-unavailable
                 :hint (str "Cannot start " cli ": " (ex-message e)
                            ". Install vectorcraft-cli 0.27.0 (inside the AppImage, usr/bin/vectorcraft-cli) or set :cli / VECTORCRAFT_CLI.")}}))))

(defn- line-client [writer reader]
  {:send-line (fn [s] (.write ^BufferedWriter writer ^String s) (.flush ^BufferedWriter writer))
   :read-line (fn [] (.readLine ^BufferedReader reader))
   :next-id (atom 0)})

(defn- ensure-child!
  "Start and initialize the child once; nil or a refusal in the state's :error."
  [state config getenv]
  (when-not (or (:client @state) (:error @state))
    (let [started (start-process config getenv)]
      (if (:error started)
        (swap! state assoc :error (:error started))
        (do (swap! state assoc :proc (:proc started) :err-drain (:err-drain started))
            (try
              (swap! state assoc :client (initialize! (line-client (:in started) (:out started))))
              (catch Exception e
                (swap! state assoc :error {:kind :vectorcraft/headless-failed :hint (ex-message e)}))))))))

(defrecord HeadlessTransport [config state lock getenv]
  port/ControlTransport
  (send-request [_ request]
    (locking lock
      (ensure-child! state config getenv)
      (when-let [error (:error @state)]
        (throw (ex-info (get-in error [:hint]) error)))
      (let [client (:client @state)
            id (swap! (:next-id client) inc)]
        (mcp-result (rpc! client id "tools/call" (headless-tool-call request))))))
  port/TransportInfo
  (describe [_]
    (locking lock
      (ensure-child! state config getenv)
      {:kind :headless
       :available? (not (boolean (:error @state)))
       :cli (program config getenv)
       :program (get-in @state [:client :server-info :version])}))
  port/TransportLifecycle
  (close-transport! [_]
    (locking lock
      (when-let [^Process proc (:proc @state)]
        (.destroyForcibly proc))
      (reset! state {}))
    nil))

(defn headless-transport
  "Build the windowless transport driving `vectorcraft-cli mcp --headless`; config overrides
   default-config (:cli, :args, :read-roots, :write-roots, :env, :getenv). The child starts on the
   first request."
  [config]
  (let [cfg (merge default-config config)]
    (->HeadlessTransport cfg (atom {}) (Object.) (or (:getenv cfg) #(System/getenv ^String %)))))

(m/=> headless-tool-call [:=> [:cat [:map [:method :string]]] [:map [:name :string] [:arguments :map]]])
(m/=> mcp-result [:=> [:cat :map] [:or [:map [:ok :any]] [:map [:error [:map [:kind :keyword] [:hint :string]]]]]])
(m/=> headless-transport [:=> [:cat [:maybe :map]] [:fn #(satisfies? port/ControlTransport %)]])