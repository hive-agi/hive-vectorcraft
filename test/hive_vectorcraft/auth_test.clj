(ns hive-vectorcraft.auth-test
  "Control-token references, trust checks and the handshake wire lines. Secrets below are fakes."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [hive-test.trifecta :refer [deftrifecta]]
            [hive-vectorcraft.service :as service]
            [hive-vectorcraft.stub :as stub]
            [hive-vectorcraft.transport.auth :as auth]
            [hive-vectorcraft.transport.socket :as socket]
            [hive-vectorcraft.port :as port])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute PosixFilePermissions)))

(def token "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
(def other-token "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210")

(defn leaks? [x]
  (or (str/includes? (pr-str x) token) (str/includes? (pr-str x) other-token)))

(defn env-of [m] (fn [k] (get m k)))

(defn- tmp-dir []
  (str (Files/createTempDirectory "hive-vectorcraft-auth" (make-array FileAttribute 0))))

(defn- secret-file! [dir rel body perms]
  (let [f (java.io.File. dir rel)]
    (.mkdirs (.getParentFile f))
    (spit f body)
    (Files/setPosixFilePermissions (.toPath f) (PosixFilePermissions/fromString perms))
    (str f)))

(def ^:private scrub #(str/replace % #"/tmp/hive-vectorcraft-auth\d+" "<tmp>"))

(def ^:private golden-xf
  #(cond-> %
     (:ok %) (update :ok pr-str)
     (:source %) (update :source scrub)
     (:error %) (update-in [:error :hint] scrub)))

(deftrifecta resolve-token-contract auth/resolve-token
  {:golden-path "test/golden/resolve-token.edn"
   :cases {:env [{} (env-of {"VECTORCRAFT_CONTROL_TOKEN" token})]
           :env-file [{} (env-of {"VECTORCRAFT_CONTROL_TOKEN_FILE" "/tmp/hive-vectorcraft-auth0/control.token"})]
           :none [{} (env-of {})]
           :bad-ref [{:token-ref token} (env-of {})]
           :short [{:token-ref {:scheme :env :name "VECTORCRAFT_CONTROL_TOKEN"}} (env-of {"VECTORCRAFT_CONTROL_TOKEN" "abcd"})]
           :missing [{:token-ref {:scheme :env :name "VECTORCRAFT_CONTROL_TOKEN"}} (env-of {})]}
   :apply? true :xf golden-xf
   :gen (gen/tuple (gen/return {}) (gen/fmap (fn [s] (env-of {"VECTORCRAFT_CONTROL_TOKEN" s})) gen/string-ascii))
   :pred #(and (or (:error %) (nil? %)) (not (leaks? %))) :num-tests 30
   :mutations [["leak" (fn [_ _] {:error {:kind :vectorcraft/token-refused :hint token}})]
               ["accept-anything" (fn [_ _] nil)]]})

(deftrifecta token-status-contract auth/token-status
  {:golden-path "test/golden/token-status.edn"
   :cases {:configured [{} (env-of {"VECTORCRAFT_CONTROL_TOKEN" token})]
           :none [{} (env-of {})]
           :missing [{:token-ref {:scheme :env :name "VECTORCRAFT_CONTROL_TOKEN"}} (env-of {})]}
   :apply? true :xf #(update % :hint (fn [h] (when h (scrub h))))
   :gen (gen/tuple (gen/return {}) (gen/fmap (fn [s] (env-of {"VECTORCRAFT_CONTROL_TOKEN" s})) gen/string-ascii))
   :pred #(and (:status %) (not (leaks? %))) :num-tests 20
   :mutations [["leak" (fn [_ _] {:status :configured :source token :hint nil})]
               ["say-configured" (fn [_ _] {:status :configured :source nil :hint nil})]]})

(deftrifecta wire-lines-contract auth/wire-lines
  {:golden-path "test/golden/wire-lines.edn"
   :cases {:token [(auth/->Redacted "S3CR3T-0123456789") {:id 1 :method "document.inspect" :params {}}]
           :none [nil {:id 2 :method "document.inspect" :params {}}]}
   :apply? true :xf #(mapv (fn [m] (update-in m [:params :token] (constantly "<redacted>"))) %)
   :gen (gen/tuple (gen/return nil) (gen/fmap #(hash-map :id % :method "ui.inspect" :params {}) gen/nat))
   :pred #(= 1 (count %)) :num-tests 20
   :mutations [["always-handshake" (fn [_ r] [r r])]]})

(deftrifecta redact-contract auth/redact
  {:golden-path "test/golden/redact.edn"
   :cases {:plain [(str "the app said " token " is wrong") (auth/->Redacted token)]}
   :apply? true :gen (gen/fmap (fn [s] [s nil]) gen/string-alphanumeric)
   :pred string? :num-tests 20
   :mutations [["no-op" (fn [t _] t)]]})

(deftest token-from-file-and-trust
  (let [good-dir (tmp-dir)
        good (secret-file! good-dir "control.token" (str token "\n") "rw-------")
        open-dir (tmp-dir)
        open (secret-file! open-dir "control.token" token "rw-r--r--")
        link-dir (tmp-dir)
        link (str (java.io.File. link-dir "link.token"))
        _ (Files/createSymbolicLink (java.nio.file.Paths/get link (make-array String 0))
                                    (java.nio.file.Paths/get good (make-array String 0))
                                    (make-array java.nio.file.attribute.FileAttribute 0))]
    (testing "a private file is read"
      (let [r (auth/resolve-token {:token-ref {:scheme :file :path good}} (env-of {}))]
        (is (some? (:ok r)))
        (is (= "<redacted>" (str (:ok r))))
        (is (not (leaks? r)))))
    (testing "another user's access, a symlink and a missing file are refused without the value"
      (is (= :vectorcraft/token-refused (get-in (auth/resolve-token {:token-ref {:scheme :file :path open}} (env-of {})) [:error :kind])))
      (is (= :vectorcraft/token-refused (get-in (auth/resolve-token {:token-ref {:scheme :file :path link}} (env-of {})) [:error :kind])))
      (let [missing (auth/resolve-token {:token-ref {:scheme :file :path (str good-dir "/nope.token")}} (env-of {}))]
        (is (= :vectorcraft/token-missing (get-in missing [:error :kind])))
        (is (not (leaks? missing)))))
    (testing "VECTORCRAFT_CONTROL_TOKEN_FILE names the file when no env token is set"
      (let [r (auth/resolve-token {} (env-of {"VECTORCRAFT_CONTROL_TOKEN_FILE" good}))]
        (is (str/ends-with? (:source r) "control.token")))
      (is (some? (:ok (auth/resolve-token {} (env-of {"VECTORCRAFT_CONTROL_TOKEN" token}))))))))

(deftest a-token-pasted-as-a-path-is-not-printed
  (doseq [[config env] [[{:token-ref {:scheme :file :path token}} {}]
                        [{:token-ref {:scheme :file :path (str " " token "\n")}} {}]
                        [{} {"VECTORCRAFT_CONTROL_TOKEN_FILE" token}]]
          :let [r (auth/resolve-token config (env-of env))
                status (auth/token-status config (env-of env))]]
    (is (= :vectorcraft/token-refused (get-in r [:error :kind])))
    (is (= :token-refused (:status status)))
    (is (not-any? leaks? [r status (port/describe (socket/socket-transport (assoc config :getenv (env-of env))))]))))

(deftest a-token-file-swapped-after-the-check-is-refused
  (let [dir (tmp-dir)
        good (secret-file! dir "control.token" token "rw-------")
        other (secret-file! dir "other.token" other-token "rw-------")
        path #(java.nio.file.Paths/get % (make-array String 0))
        swap-then-open (fn [p]
                         (Files/move (path other) (path good)
                                     (into-array java.nio.file.CopyOption
                                                 [java.nio.file.StandardCopyOption/REPLACE_EXISTING]))
                         (Files/newInputStream p (make-array java.nio.file.OpenOption 0)))
        r (#'auth/read-trusted good swap-then-open)]
    (is (= :vectorcraft/token-refused (get-in r [:error :kind])))
    (is (not (leaks? r)))))

(deftest no-token-configured-is-nil-and-doctor-says-so
  (is (nil? (auth/resolve-token {} (env-of {}))))
  (let [entries {:engine [{:id "shape.rectangle" :label "Rectangle"}]
                 :mcp [] :control ["engine.execute"] :reference-revision "0.27.0"}
        t (socket/socket-transport
            {:port 7992 :getenv (env-of {})})
        d (:ok (service/doctor entries t))]
    (is (= :window (:transport d)))
    (is (= :none (get-in d [:token :status])))
    (is (str/includes? (:hint d) "token wanted, none configured"))
    (is (str/includes? (:hint d) "vectorcraft-cli mcp --headless"))
    (is (not-any? leaks? [d]))))

(deftest a-refused-token-keeps-its-kind-in-service
  (let [entries {:engine [{:id "shape.rectangle" :label "Rectangle"}]
                 :mcp [] :control ["engine.execute"] :reference-revision "0.27.0"}
        t (socket/socket-transport
            {:port 1 :connect-ms 300 :getenv (env-of {}) :token-ref {:scheme :env :name "VECTORCRAFT_CONTROL_TOKEN"}})
        r (service/control entries t "engine.execute" {} 1)]
    (is (= :vectorcraft/token-missing (get-in r [:error :kind])))
    (is (not (leaks? r)))))