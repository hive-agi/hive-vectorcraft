(ns hive-vectorcraft.service
  "Promote request values into catalog results and boundary dispatch; no transport is created here."
  (:require [malli.core :as m]
            [hive-vectorcraft.schema :as schema]
            [hive-vectorcraft.core :as core]
            [hive-vectorcraft.port :as port]
            [hive-vectorcraft.transport.auth :as auth]
            [clojure.string :as str]))

(defn catalog
  "Describe the pinned vocabulary; query selects engine, mcp, control or one exact command id."
  [entries query]
  (case query
    "engine" {:ok (:engine entries)}
    "mcp" {:ok (:mcp entries)}
    "control" {:ok (:control entries)}
    nil {:ok {:revision (:reference-revision entries)
              :engine (count (:engine entries)) :mcp (count (:mcp entries))
              :control (count (:control entries))}}
    (core/lookup entries query)))

(def ^:private window-remedy
  "How to drive VectorCraft 0.27.0 in its window. Names the program, never a path in a build tree."
  "vectorcraft-cli 0.27.0 ships inside the VectorCraft 0.27.0 AppImage (usr/bin/vectorcraft-cli) or on PATH; `vectorcraft-cli mcp --headless` needs no window, no port and no token.")

(defn- window-hint
  "Doctor's hint for a window transport, from its token status (never the token's value)."
  [token]
  (case (:status token)
    :configured "Transport ready; calls go to the running VectorCraft window with the control token."
    :none (str "token wanted, none configured — " auth/none-hint)
    (:token-missing :token-refused) (str (:hint token) " " auth/none-hint)
    "Transport ready; calls go to the running VectorCraft window."))

(defn- headless-hint
  "Doctor's hint for the windowless transport: why it cannot run, or what runs, what was passed
   over and what was lost."
  [{:keys [available? cli hint skipped last-end]}]
  (if available?
    (str/join " " (remove nil? [(str "Headless: calls run `" cli " mcp --headless`, no window, no port, no token.")
                                skipped last-end]))
    hint))

(defn- version-hint
  "What to do when the program and the catalog are of different versions."
  [catalog-version program-version]
  (let [parts (fn [v] (mapv parse-long (re-seq #"\d+" v)))]
    (str "Version differs: the catalog is from VectorCraft " catalog-version
         " but the program reports " program-version ". "
         (if (neg? (compare (parts program-version) (parts catalog-version)))
           (str "Use VectorCraft " catalog-version ".")
           (str "Use VectorCraft " catalog-version ", or regenerate resources/hive_vectorcraft/catalog.edn"
                " with dev/extract_catalog.clj from the newer version.")))))

(defn doctor
  "Report installed capability honestly, the transport's kind and state, the control token's
   status (never its value), the catalog version, and the remedy naming the windowless way first.
   When the program's version differs from the catalog's :reference-version it says so in
   :versions and in the hint."
  [entries transport]
  (when (and transport (satisfies? port/TransportProbe transport)) (port/probe! transport))
  (let [info (when (and transport (satisfies? port/TransportInfo transport))
               (port/describe transport))
        kind (cond (nil? transport) :absent (:kind info) (:kind info) :else :injected)
        token (:token info)
        catalog-version (:reference-version entries)
        program-version (:program info)
        mismatch? (boolean (and catalog-version program-version (not= catalog-version program-version)))
        hint (case kind
               :headless (headless-hint info)
               :window (window-hint token)
               :injected "Injected transport ready."
               :absent (str "No transport configured. Without a window: put vectorcraft-cli 0.27.0 (inside the VectorCraft 0.27.0 AppImage, usr/bin/vectorcraft-cli) on PATH or set :cli / VECTORCRAFT_CLI. For the open window: set :control-port (or VECTORCRAFT_CONTROL_PORT) and give the control token."))]
    {:ok (cond-> {:catalog (cond-> {:revision (:reference-revision entries)
                                    :engine (count (:engine entries)) :mcp (count (:mcp entries))
                                    :control (count (:control entries))}
                             catalog-version (assoc :version catalog-version))
                  :transport kind
                  :hint (if mismatch? (str (version-hint catalog-version program-version) " " hint) hint)}
           (or catalog-version program-version)
           (assoc :versions (cond-> {}
                              catalog-version (assoc :catalog catalog-version)
                              program-version (assoc :program program-version)
                              (and catalog-version program-version) (assoc :match? (not mismatch?))))
           (and (= kind :window) token) (assoc :token (cond-> (select-keys token [:status :source])
                                                        (:hint token) (assoc :hint (:hint token))))
           (= kind :headless) (assoc :cli (:cli info) :available? (:available? info)))}))

(defn- dispatch!
  "Send one validated request and normalise the outcome; a token refusal keeps its kind."
  [transport request]
  (try
    (core/response-line (port/send-request transport request))
    (catch Exception e
      (if (:refusal? (ex-data e))
        (core/refusal (:kind (ex-data e)) (ex-message e))
        (core/refusal :vectorcraft/transport-failed
                      (str "VectorCraft transport failed: " (ex-message e)))))))

(def no-transport-hint
  "No transport configured. For the open window: set :control-port (or VECTORCRAFT_CONTROL_PORT), with the control token. Without a window: put vectorcraft-cli 0.27.0 on PATH (usr/bin in the AppImage) or set :cli / VECTORCRAFT_CLI.")

(defn call
  "Validate first; send only approved engine requests through the transport."
  [entries transport command params request-id]
  (let [built (core/request entries command params request-id)]
    (cond
      (:error built) built
      (nil? transport) (core/refusal :vectorcraft/no-transport no-transport-hint)
      :else (dispatch! transport (:ok built)))))

(defn control
  "Validate a catalogued control method (document.inspect, ui.render, app.export, ...) and send it through the transport."
  [entries transport method params request-id]
  (let [built (core/control-request entries method params request-id)]
    (cond
      (:error built) built
      (nil? transport) (core/refusal :vectorcraft/no-transport no-transport-hint)
      :else (dispatch! transport (:ok built)))))

(m/=> catalog [:=> [:cat schema/Catalog [:maybe :string]] (schema/envelope :any)])
(m/=> doctor [:=> [:cat schema/Catalog :any] (schema/envelope :map)])
(m/=> call [:=> [:cat schema/Catalog :any :any :any :any] (schema/envelope :any)])
(m/=> control [:=> [:cat schema/Catalog :any :any :any :any] (schema/envelope :any)])