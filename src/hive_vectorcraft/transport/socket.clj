(ns hive-vectorcraft.transport.socket
  "JVM loopback client for the app's --control channel: one JSON line out, one JSON line back.
   VectorCraft 0.27.0 authenticates every connection first with
   {\"id\":\"auth\",\"method\":\"auth\",\"params\":{\"token\":...}} (docs/control-protocol.md); when a
   token is configured (:token-ref, VECTORCRAFT_CONTROL_TOKEN or VECTORCRAFT_CONTROL_TOKEN_FILE)
   the handshake goes first and must answer ok, and the token is redacted out of every reply.
   With no token configured the request goes out exactly as before, so VectorCraft 0.24.1 still
   works. The token value never appears in a log, an error or a return value."
  (:require [clojure.data.json :as json]
            [hive-vectorcraft.core :as core]
            [hive-vectorcraft.port :as port]
            [hive-vectorcraft.transport.auth :as auth]
            [malli.core :as m]
            [hive-vectorcraft.schema :as schema])
  (:import (java.io BufferedReader InputStreamReader OutputStreamWriter)
           (java.net InetSocketAddress Socket)
           (java.nio.charset StandardCharsets)))

(def default-config
  "Loopback host, the port the app was started with, and per-request connect and read bounds."
  {:host "127.0.0.1" :port 7979 :connect-ms 2000 :timeout-ms 30000})

(defn- exchange!
  "Send `lines` over one fresh connection; for each line read one reply line and return the last.
   Throws on I/O failure."
  [{:keys [host port connect-ms timeout-ms]} lines]
  (with-open [socket (doto (Socket.)
                       (.connect (InetSocketAddress. ^String host (int port)) (int connect-ms))
                       (.setSoTimeout (int timeout-ms)))]
    (let [out (OutputStreamWriter. (.getOutputStream socket) StandardCharsets/UTF_8)
          in (BufferedReader. (InputStreamReader. (.getInputStream socket) StandardCharsets/UTF_8))]
      (loop [[line & more] lines replies []]
        (if-not line
          replies
          (do (.write out ^String line)
              (.flush out)
              (let [got (or (.readLine in)
                            (throw (ex-info "VectorCraft closed the connection without a reply." {:host host :port port})))]
                (recur more (conj replies got)))))))))

(defn- encode [value]
  (let [framed (core/frame (json/write-str value))]
    (if (:error framed)
      (throw (ex-info (get-in framed [:error :hint]) framed))
      (:ok framed))))

(defn- secret! [config]
  (let [r (auth/resolve-token config (:getenv config))]
    (if (:error r)
      (throw (ex-info (get-in r [:error :hint]) {:kind (get-in r [:error :kind]) :refusal? true}))
      (:ok r))))

(defrecord SocketTransport [config]
  port/ControlTransport
  (send-request [_ request]
    (let [token (secret! config)
          lines (mapv encode (auth/wire-lines token request))
          [first-line & more] (exchange! config lines)
          parsed (fn [line] (json/read-str (auth/redact line token) :key-fn keyword))]
      (if token
        (let [ack (parsed first-line)]
          (when-not (true? (:ok ack))
            (throw (ex-info (str "VectorCraft refused the control token handshake: " (or (:error ack) "no ok")
                                 ". The token hive read does not match the running VectorCraft's.")
                            {:kind :vectorcraft/auth-refused :refusal? true})))
          (parsed (or (first more) (throw (ex-info "VectorCraft closed the connection after the handshake." {})))))
        (parsed first-line))))
  port/TransportInfo
  (describe [_]
    (let [st (auth/token-status config (:getenv config))]
      {:kind :window
       :available? (not (contains? #{:token-missing :token-refused} (:status st)))
       :port (:port config)
       :token st})))

(defn socket-transport
  "Build a transport for an app listening on --control <port>; config overrides default-config.
   Carry :token-ref (a reference) or let VECTORCRAFT_CONTROL_TOKEN / VECTORCRAFT_CONTROL_TOKEN_FILE
   name the token; never a token value."
  [config]
  (->SocketTransport (merge default-config config)))

(m/=> socket-transport [:=> [:cat [:maybe :map]] [:fn #(satisfies? port/ControlTransport %)]])