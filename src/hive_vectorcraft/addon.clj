(ns hive-vectorcraft.addon
  "Single host-neutral IAddon. Catalog and diagnosis work without VectorCraft. Calls go through an
   injected :transport; else the open window when :control-port (or VECTORCRAFT_CONTROL_PORT) is
   configured; else the windowless `vectorcraft-cli mcp --headless` transport."
  (:require [clojure.string :as str]
            [hive-addon.protocol :as addon]
            [malli.core :as m]
            [hive-vectorcraft.schema :as schema]
            [hive-vectorcraft.catalog :as catalog]
            [hive-vectorcraft.service :as service]
            [hive-vectorcraft.port :as port]
            [hive-vectorcraft.transport.socket :as socket]
            [hive-vectorcraft.transport.headless :as headless]))

(defn- env-value [env name]
  (some-> (env name) str str/trim not-empty))

(defn resolve-transport
  "Injected :transport wins. Else, when :control-port (or VECTORCRAFT_CONTROL_PORT) is configured,
   the loopback window transport (carrying :token-ref when configured; it sends the VectorCraft
   0.27.0 control-token handshake whenever a token resolves). Otherwise the windowless headless
   transport driving `vectorcraft-cli mcp --headless`: :cli (or VECTORCRAFT_CLI) names the program,
   :read-roots / :write-roots confine files. Never holds a token value."
  ([cfg configuration] (resolve-transport cfg configuration #(System/getenv ^String %)))
  ([cfg configuration getenv]
   (let [env (or getenv #(System/getenv ^String %))]
     (or (:transport cfg)
         (:transport configuration)
         (let [port (or (:control-port cfg) (:control-port configuration)
                        (some-> (env-value env "VECTORCRAFT_CONTROL_PORT") parse-long))
               token-ref (or (:token-ref cfg) (:token-ref configuration))]
           (if port
             (socket/socket-transport (cond-> {:port port}
                                        token-ref (assoc :token-ref token-ref)))
             (let [cli (or (:cli cfg) (:cli configuration) (env-value env "VECTORCRAFT_CLI"))]
               (headless/headless-transport
                 (cond-> {:getenv env}
                   cli (assoc :cli cli)
                   (:read-roots cfg) (assoc :read-roots (vec (:read-roots cfg)))
                   (:write-roots cfg) (assoc :write-roots (vec (:write-roots cfg)))
                   (:args cfg) (assoc :args (vec (:args cfg)))
                   (:env cfg) (assoc :env (:env cfg)))))))))))

(defn tool
  "Construct the one consolidated tool descriptor; clients discover commands through catalog."
  [entries transport]
  {:name "vectorcraft"
   :description "VectorCraft bridge. catalog lists engine commands/MCP tools/control methods; doctor diagnoses capabilities; call validates an engine command against the extracted reference catalog; control sends a catalogued control method (document.inspect, ui.render, app.export, ...). Without a configured window (:control-port) calls run `vectorcraft-cli mcp --headless` (no window, no port, no token); with one they go to the running VectorCraft window, with the control token VectorCraft 0.27.0 requires."
   :inputSchema {:type "object" :required ["command"] :additionalProperties false
                 :properties {"command" {:type "string" :enum ["catalog" "doctor" "call" "control"]}
                              "query" {:type "string" :description "Catalog section or exact engine command id."}
                              "engine_command" {:type "string" :description "Exact engine command id to execute."}
                              "method" {:type "string" :description "Control method for command=control (see catalog query=control)."}
                              "params" {:type "object" :description "Engine or control parameters."}
                              "id" {:description "Nonnegative integer or string request id."}}}
   :handler (fn [args]
              (let [command (or (get args "command") (:command args))
                    params (cond (contains? args "params") (get args "params")
                                 (contains? args :params) (:params args)
                                 :else {})
                    request-id (cond (contains? args "id") (get args "id")
                                     (contains? args :id) (:id args)
                                     :else 0)
                    outcome (case command
                              "catalog" (service/catalog entries (or (get args "query") (:query args)))
                              "doctor" (service/doctor entries transport)
                              "call" (service/call entries transport
                                                   (or (get args "engine_command") (:engine_command args))
                                                   params request-id)
                              "control" (service/control entries transport
                                                         (or (get args "method") (:method args))
                                                         params request-id)
                              {:error {:kind :vectorcraft/unknown-tool-command
                                       :hint "Choose catalog, doctor, call or control."}})]
                (if (:error outcome)
                  {:isError true :content [{:type "text" :text (str (get-in outcome [:error :kind]) ": " (get-in outcome [:error :hint]))}]}
                  {:content [{:type "text" :text (pr-str (:ok outcome))}]})))})

(defrecord VectorcraftAddon [state configuration]
  addon/IAddon
  (addon-id [_] "hive.vectorcraft")
  (addon-type [_] :external)
  (capabilities [_] #{:tools :health-reporting})
  (initialize! [_ cfg]
    (reset! state {:catalog (catalog/load-catalog)
                   :transport (resolve-transport cfg configuration)})
    (if (:error (:catalog @state))
      {:success? false :errors [(get-in @state [:catalog :error :hint])]}
      {:success? true :errors []}))
  (shutdown! [_]
    (when-let [t (:transport @state)]
      (when (satisfies? port/TransportLifecycle t)
        (port/close-transport! t)))
    (reset! state {})
    nil)
  (tools [_] (if-let [entries (:catalog @state)] [(tool entries (:transport @state))] []))
  (schema-extensions [_] {})
  (excluded-tools [_] #{})
  (hooks [_] {})
  (health [_]
    (let [t (:transport @state)
          info (when (and t (satisfies? port/TransportInfo t)) (port/describe t))
          ok? (cond (nil? t) false
                    info (not (false? (:available? info)))
                    :else true)]
      {:status (if ok? :ok :degraded)
       :details (cond
                  (nil? t) {:transport :absent :hint service/no-transport-hint}
                  info (cond-> {:transport (:kind info)} (:cli info) (assoc :cli (:cli info))
                               (and (= :window (:kind info)) (:token info))
                               (assoc :token (select-keys (:token info) [:status :source])))
                  :else {:transport :injected})})))

(defn addon-ctor
  "Host manifest entry point. Config may inject :transport, but never requires one to mount."
  [config]
  (->VectorcraftAddon (atom {}) (or config {})))

(m/=> resolve-transport [:function
                         [:=> [:cat [:maybe :map] [:maybe :map]] :any]
                         [:=> [:cat [:maybe :map] [:maybe :map] [:maybe ifn?]] :any]])
(m/=> tool [:=> [:cat schema/Catalog :any] :map])
(m/=> addon-ctor [:=> [:cat :map] :any])