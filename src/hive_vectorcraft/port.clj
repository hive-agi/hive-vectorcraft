(ns hive-vectorcraft.port
  "Boundary port. Every transport (injected stub, loopback window, headless CLI) implements it.")

(defprotocol ControlTransport
  (send-request [transport request] "Send one validated control request and return a response value."))

(defprotocol TransportInfo
  "Self-description of a transport for doctor and health. Never carries a secret:
   {:kind :window|:headless, :available? boolean, :token {:status ... :source ... :hint ...}}."
  (describe [transport] "What this transport is and whether it can send now."))

(defprotocol TransportLifecycle
  (close-transport! [transport] "Release the transport's resources (a child process); nil."))