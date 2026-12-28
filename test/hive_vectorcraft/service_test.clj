(ns hive-vectorcraft.service-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [hive-test.trifecta :refer [deftrifecta]]
            [hive-vectorcraft.catalog :as catalog]
            [hive-vectorcraft.service :as service]
            [hive-vectorcraft.addon :as addon]
            [hive-vectorcraft.stub :as stub]
            [hive-addon.protocol :as protocol]))

(def entries {:engine [{:id "shape.rectangle" :label "Rectangle"}]
              :mcp [{:name "run_command"}]
              :control ["engine.execute"] :reference-revision "65c5953"})

(deftrifecta catalog-contract service/catalog
  {:golden-path "test/golden/service-catalog.edn"
   :cases {:overview [entries nil] :mcp [entries "mcp"] :unknown [entries "unknown"]}
   :apply? true :gen (gen/tuple (gen/return entries) (gen/elements [nil "mcp" "engine" "unknown"]))
   :pred #(or (contains? % :ok) (contains? % :error)) :num-tests 80
   :mutations [["empty-catalog" (fn [& _] {:ok []})]]})

(deftrifecta doctor-contract service/doctor
  {:golden-path "test/golden/service-doctor.edn"
   :cases {:absent [entries nil]}
   :apply? true :gen (gen/tuple (gen/return entries) (gen/return nil))
   :pred #(= :absent (get-in % [:ok :transport])) :num-tests 80
   :mutations [["pretend-present" (fn [& _] {:ok {:transport :injected}})]]})

(deftest stub-and-recording
  (let [[transport calls] (stub/recording (stub/stub {:ok true :result {:id 17}}))
        response (service/call entries transport "shape.rectangle" {:x 2} 6)]
    (is (= {:ok {:id 17}} response))
    (is (= [{:id 6 :method "engine.execute" :params {:command "shape.rectangle" :params {:x 2}}}] @calls))
    (is (= :vectorcraft/unknown-command (get-in (service/call entries transport "fake" {} 1) [:error :kind])))
    (is (= 1 (count @calls)))
    (is (= :vectorcraft/no-transport (get-in (service/call entries nil "shape.rectangle" {} 1) [:error :kind])))))

(deftest addon-mounts-without-a-configured-window
  (let [instance (addon/addon-ctor {:transport (stub/stub {:ok true :result {:id 7}})})]
    (is (:success? (protocol/initialize! instance {})))
    (is (= :ok (:status (protocol/health instance))))
    (let [definition (first (protocol/tools instance))
          handler (:handler definition)]
      (is (= "vectorcraft" (:name definition)))
      (is (= true (:isError (handler {"command" "call" "engine_command" "shape.rectangle" "params" nil}))))
      (is (= true (:isError (handler {"command" "call" "engine_command" "shape.rectangle" "id" -1}))))
      (is (= true (:isError (handler {"command" "wrong"}))))
      (is (not (:isError (handler {"command" "doctor"})))))
    (protocol/shutdown! instance))
  (let [instance (addon/addon-ctor {:getenv (constantly nil)})]
    (is (:success? (protocol/initialize! instance {})))
    (is (= :headless (:transport (:details (protocol/health instance)))))
    (protocol/shutdown! instance)))

(deftest reference-catalog-loaded
  (let [actual (catalog/load-catalog)]
    (is (= 1185 (count (:engine actual))))
    (is (= "0.27.0" (:reference-version actual)))
    (is (= 33 (count (:mcp actual))))
    (is (= 28 (count (:control actual))))
    (is (some #(= "ui.dialog.confirm" %) (:control actual)))
    (is (not-any? #(= ".confirm" %) (:control actual)))))

(deftest catalog-holds-every-kind-of-headless-command
  (let [entry (into {} (map (juxt :id identity)) (:engine (catalog/load-catalog)))]
    (doseq [[kind id label] [["a read command, cmd!(query ...)" "document.node" "Inspect Object"]
                             ["built by the text style macro" "charStyle.apply" "Apply Character Style"]
                             ["beside that macro" "paraStyle.edit" "Edit Paragraph Style"]
                             ["added by the headless server" "tool.select" "Select Tool"]]]
      (is (= label (:label (entry id))) kind)
      (is (string? (:params (entry id))) kind))
    (is (nil? (entry "ui.action.play")) "a command of the open window is not callable by id")
    (is (not-any? #(re-find #"\\\n" (str (:params %))) (vals entry)))))
