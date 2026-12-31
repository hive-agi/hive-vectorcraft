(ns hive-vectorcraft.fake-cli
  "A fake vectorcraft-cli for tests: a /bin/sh MCP stdio server. It answers --version, appends its
   pid to <dir>/pids when it serves, and obeys three words in a request: hang (never answers, in a
   grandchild), die (exit 3) and picture (an image item before the text item)."
  (:require [clojure.string :as str])
  (:import (java.lang ProcessHandle)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def program-name "The file name looked for on PATH." "vectorcraft-cli")

(defn tmp-dir
  "A new private temporary directory, as a string."
  []
  (str (Files/createTempDirectory "hive-vectorcraft-cli" (make-array FileAttribute 0))))

(def ^:private script
  "#!/bin/sh
if [ \"$1\" = --version ]; then echo '@PROGRAM@ @VERSION@'; exit 0; fi
echo $$ >> '@DIR@/pids'
say() { printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":%s}\\n' \"$id\" \"$1\"; }
while IFS= read -r line; do
  id=$(printf '%s' \"$line\" | sed -n 's/.*\"id\":\\([0-9][0-9]*\\).*/\\1/p')
  case \"$line\" in
    *'\"method\":\"initialize\"'*)
      case '@VERSION@' in *-mute) sleep 600;; esac
      say '{\"serverInfo\":{\"name\":\"fake\",\"version\":\"@VERSION@\"}}';;
    *initialized*) ;;
    *hang*) sleep 600;;
    *die*) exit 3;;
    *picture*) say '{\"content\":[{\"type\":\"image\",\"data\":\"QUJD\",\"mimeType\":\"image/png\"},{\"type\":\"text\",\"text\":\"{\\\"path\\\":\\\"/tmp/a.png\\\",\\\"width\\\":40}\"}],\"isError\":false}';;
    *) say '{\"content\":[{\"type\":\"text\",\"text\":\"{\\\"program\\\":\\\"@VERSION@\\\"}\"}],\"isError\":false}';;
  esac
done
")

(defn install!
  "Write the fake with `version` into `dir`; its path."
  [dir version]
  (let [f (java.io.File. (str dir) ^String program-name)]
    (spit f (-> script (str/replace "@PROGRAM@" program-name) (str/replace "@VERSION@" version)
                (str/replace "@DIR@" (str dir))))
    (.setExecutable f true)
    (str f)))

(defn pids
  "Pids of the servers started from `dir`, oldest first."
  [dir]
  (let [f (java.io.File. (str dir) "pids")]
    (if (.isFile f) (mapv parse-long (str/split-lines (slurp f))) [])))

(defn- handle ^ProcessHandle [pid] (.orElse (ProcessHandle/of pid) nil))

(defn gone?
  "Whether the process `pid` ends within three seconds."
  [pid]
  (loop [n 60]
    (let [h (handle pid)]
      (cond (or (nil? h) (not (.isAlive h))) true
            (zero? n) false
            :else (do (Thread/sleep 50) (recur (dec n)))))))

(defn kill-all!
  "End whatever a test left running from `dir`."
  [dir]
  (doseq [pid (pids dir) :let [h (handle pid)] :when h]
    (run! #(.destroyForcibly ^ProcessHandle %) (iterator-seq (.iterator (.descendants h))))
    (.destroyForcibly h)))

(defn within
  "The value of (f), {:threw message}, or :blocked when it takes longer than `ms`."
  [ms f]
  (deref (future (try (f) (catch Throwable e {:threw (ex-message e)}))) ms :blocked))
