(ns hive-vectorcraft.headless-test
  "The windowless transport: MCP tools/call mapping, reply handling, and a real child process
   speaking the MCP JSON-RPC lines (a python3 script, so no JVM child is spawned)."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [hive-test.trifecta :refer [deftrifecta]]
            [hive-vectorcraft.addon :as addon]
            [hive-vectorcraft.port :as port]
            [hive-vectorcraft.service :as service]
            [hive-vectorcraft.transport.headless :as headless]
            [hive-vectorcraft.fake-cli :as fake])
  (:import (hive_vectorcraft.transport.headless HeadlessTransport)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute PosixFilePermissions)))

(def entries {:engine [{:id "shape.rectangle" :label "Rectangle"} {:id "boom" :label "Boom"}]
              :mcp []
              :control ["engine.execute" "document.inspect" "ui.render"]
              :reference-revision "0.27.0"})

(defn- tmp-dir [] (str (Files/createTempDirectory "hive-vectorcraft-mcp" (make-array FileAttribute 0))))

(def ^:private fake-server
  "A tiny MCP stdio server: initialize, notifications/initialized (ignored), tools/call -> a reply
   naming the tool and its arguments; run_command with command 'boom' answers isError."
  "import sys, json\ndef reply(i, result):\n    sys.stdout.write(json.dumps({'jsonrpc':'2.0','id':i,'result':result})+'\\n'); sys.stdout.flush()\nfor line in sys.stdin:\n    m = json.loads(line)\n    if m.get('method') == 'initialize':\n        reply(m.get('id'), {'protocolVersion':'2025-06-18','capabilities':{'tools':{}},'serverInfo':{'name':'fake','version':'0.27.0'}})\n    elif m.get('method') == 'notifications/initialized':\n        pass\n    elif m.get('method') == 'tools/call':\n        p = m['params']; args = p.get('arguments', {})\n        if p.get('name') == 'run_command' and args.get('command') == 'boom':\n            reply(m.get('id'), {'content':[{'type':'text','text':'boom: failed'}],'isError':True})\n        else:\n            sys.stdout.write(json.dumps({'jsonrpc':'2.0','method':'notifications/message','params':{'level':'info','data':'log'}})+'\\n')\n            reply(m.get('id'), {'content':[{'type':'text','text':json.dumps({'tool':p.get('name'),'arguments':args})}],'isError':False})\n")

(defn- fake-cli []
  (let [dir (tmp-dir) f (str dir "/fake-vectorcraft-cli.sh")]
    (spit f (str "#!/bin/sh\nexec python3 -c '" (str/replace fake-server "'" "'\\''") "'\n"))
    (Files/setPosixFilePermissions (java.nio.file.Paths/get f (make-array String 0)) (PosixFilePermissions/fromString "rwx------"))
    f))

(deftrifecta headless-tool-call-contract headless/headless-tool-call
  {:golden-path "test/golden/headless-tool-call.edn"
   :cases {:engine [{:id 1 :method "engine.execute" :params {:command "shape.rectangle" :params {:x 2}}}]
           :inspect [{:id 2 :method "document.inspect" :params {:depth 0}}]
           :unknown-method [{:id 3 :method "ui.dialog.confirm" :params {}}]}
   :apply? true
   :gen (gen/fmap (fn [n] [{:id n :method "engine.execute" :params {:command "c" :params {}}}]) gen/nat)
   :pred #(and (string? (get % "name")) (map? (get % "arguments"))) :num-tests 20
   :mutations [["always-run" (fn [_] {"name" "run_command" "arguments" {"command" "x" "params" {}}})]]})

(deftrifecta headless-transport-contract headless/headless-transport
  {:golden-path "test/golden/headless-transport.edn"
   :cases {:default [{}] :cli [{:cli "/opt/vectorcraft-cli"}]}
   :apply? true :xf #(let [d (:config %)] {:args (:args d) :cli (:cli d)})
   :gen (gen/tuple (gen/return {}))
   :pred #(and (string? (:cli (:config %))) (= ["mcp" "--headless"] (:args (:config %)))) :num-tests 10
   :mutations [["no-args" (fn [_] (headless/->HeadlessTransport {:cli "x" :args []} (atom {}) (Object.) (fn [_] nil)))]]})

(deftrifecta mcp-result-contract headless/mcp-result
  {:golden-path "test/golden/mcp-result.edn"
   :cases {:json [{:result {:content [{:type "text" :text "{\"ok\": 1}"}] :isError false}}]
           :text [{:result {:content [{:type "text" :text "plain"}] :isError false}}]
           :picture [{:result {:content [{:type "image" :data "QUJD"} {:type "text" :text "{\"width\": 40}"}]}}]
           :is-error [{:result {:content [{:type "text" :text "boom"}] :isError true}}]
           :rpc-error [{:error {:code -32602 :message "bad"}}]}
   :apply? true :gen (gen/fmap (fn [s] [{:result {:content [{:type "text" :text s}] :isError false}}]) gen/string-ascii)
   :pred #(and (true? (:ok %)) (contains? % :result)) :num-tests 20
   :mutations [["ignore-isError" (fn [r] {:ok true :result (get-in r [:result :content 0 :text])})]]})

(deftest headless-transport-drives-an-mcp-child
  (let [t (headless/headless-transport {:cli (fake-cli) :getenv (fn [_] nil)})]
    (try
      (is (instance? HeadlessTransport t))
      (is (= :headless (:kind (port/describe t))))
      (testing "engine command goes as run_command and its JSON text comes back as data"
        (let [r (service/call entries t "shape.rectangle" {:x 2} 7)]
          (is (= "run_command" (get-in r [:ok :tool])))
          (is (= {:command "shape.rectangle" :params {:x 2}} (get-in r [:ok :arguments])))))
      (testing "a known control method maps to its MCP tool"
        (is (= "doc_inspect" (get-in (service/control entries t "document.inspect" {:depth 0} 8) [:ok :tool]))))
      (testing "isError becomes an upstream error"
        (is (= :vectorcraft/upstream-error (get-in (service/call entries t "boom" {} 9) [:error :kind]))))
      (testing "an uncatalogued control method is refused before any child call"
        (is (= :vectorcraft/unknown-method (get-in (service/control entries t "ui.dialog.confirm" {} 10) [:error :kind]))))
      (testing "calls at the same time each get their own answer"
        (is (= (range 40)
               (map #(get-in % [:ok :arguments :params :n])
                    (pmap #(service/call entries t "shape.rectangle" {:n %} %) (range 40))))))
      (finally (is (nil? (port/close-transport! t)))))))

(deftest headless-is-the-default-without-a-control-port
  (let [d (addon/resolve-transport {} {} (fn [_] nil))]
    (is (instance? HeadlessTransport d))
    (is (= :headless (:kind (port/describe d)))))
  (let [w (addon/resolve-transport {} {:control-port 7992} (fn [_] nil))]
    (is (not (instance? HeadlessTransport w)))
    (is (= :window (:kind (port/describe w))))))

(deftest doctor-names-the-windowless-way
  (let [t (headless/headless-transport {:cli (fake/install! (fake/tmp-dir) "0.27.0") :getenv (constantly nil)})
        d (:ok (service/doctor entries t))]
    (is (= :headless (:transport d)))
    (is (str/includes? (:hint d) "mcp --headless"))
    (is (str/includes? (:hint d) "no window"))))

(deftest doctor-reports-catalog-and-program-versions
  (let [entries {:engine [{:id "shape.rectangle" :label "Rectangle"}] :mcp []
                 :control ["engine.execute" "document.inspect"]
                 :reference-revision "afcec8a" :reference-version "0.27.0"}
        t (headless/headless-transport {:cli (fake-cli) :getenv (fn [_] nil)})
        _ (service/control entries t "document.inspect" {} 1)
        d (:ok (service/doctor entries t))]
    (try
      (is (= "0.27.0" (get-in d [:catalog :version])))
      (is (= {:catalog "0.27.0" :program "0.27.0" :match? true} (:versions d)))
      (let [m (:ok (service/doctor (assoc entries :reference-version "0.26.0") t))]
        (is (= {:catalog "0.26.0" :program "0.27.0" :match? false} (:versions m)))
        (is (str/includes? (:hint m) "Version differs")))
      (finally (port/close-transport! t)))))

(deftest doctor-tells-what-to-do-about-another-version
  (let [versioned (assoc entries :reference-version "0.27.0")
        hint (fn [version]
               (get-in (service/doctor versioned (reify port/TransportInfo
                                                   (describe [_] {:kind :headless :available? true
                                                                  :cli "vectorcraft-cli" :program version})))
                       [:ok :hint]))]
    (testing "an old program: use the version of the catalog, and no word of a window"
      (is (str/includes? (hint "0.24.1") "Use VectorCraft 0.27.0."))
      (is (not (str/includes? (hint "0.24.1") "egenerate")))
      (is (not (str/includes? (hint "0.24.1") "running VectorCraft window"))))
    (testing "a newer program (0.100 is newer than 0.27): the catalog may be made again"
      (is (str/includes? (hint "0.100.0") "regenerate")))))

(deftest a-missing-program-is-a-refusal
  (let [t (headless/headless-transport {:cli "/nonexistent/vectorcraft-cli" :getenv (fn [_] nil)})
        r (service/control entries t "document.inspect" {} 1)]
    (is (= :vectorcraft/transport-failed (get-in r [:error :kind])))
    (is (false? (:available? (port/describe t))))
    (port/close-transport! t)))