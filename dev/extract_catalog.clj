(ns extract-catalog
  "Extract command metadata from VectorCraft's Rust registry and MCP tool declarations.
   Run from this repository: clojure -M dev/extract_catalog.clj <reference-root>."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str]))

(defn calls [text marker]
  (loop [at 0 found []]
    (if-let [start (str/index-of text marker at)]
      (let [open (+ start (count marker))
            end (loop [i open depth 1 quoted false escaped false]
                  (when (= i (count text))
                    (throw (ex-info "Unclosed Rust invocation" {:marker marker :start start})))
                  (let [ch (.charAt text i)
                        depth' (if quoted depth (case ch \( (inc depth) \) (dec depth) depth))
                        quoted' (if (and (= ch \") (not escaped)) (not quoted) quoted)
                        escaped' (and quoted (= ch \\) (not escaped))]
                    (if (zero? depth') i
                        (recur (inc i) depth' quoted' escaped'))))]
        (recur (inc end) (conj found (subs text open end))))
      found)))

(defn fields [body]
  (loop [i 0 start 0 depth 0 quoted false escaped false result []]
    (if (= i (count body))
      (conj result (str/trim (subs body start)))
      (let [ch (.charAt body i)
            delim? (and (not quoted) (zero? depth) (= ch \,))
            depth' (if quoted depth (case ch \( (inc depth) \[ (inc depth) \{ (inc depth)
                                            \) (dec depth) \] (dec depth) \} (dec depth) depth))
            quoted' (if (and (= ch \") (not escaped)) (not quoted) quoted)
            escaped' (and quoted (= ch \\) (not escaped))]
        (recur (inc i) (if delim? (inc i) start) depth' quoted' escaped'
               (if delim? (conj result (str/trim (subs body start i))) result))))))

(defn literal
  "The value of a Rust literal; a string that goes on after a backslash at a line end is joined."
  [s]
  (try (edn/read-string (str/replace s #"\\\n\s*" "")) (catch Exception _ s)))

(defn split-on [text delimiter]
  (loop [start 0 pieces []]
    (if-let [at (str/index-of text delimiter start)]
      (recur (+ at (count delimiter)) (conj pieces (subs text start at)))
      (conj pieces (subs text start)))))

(defn backtick-values [text]
  (loop [at 0 values []]
    (if-let [open (str/index-of text "`" at)]
      (if-let [close (str/index-of text "`" (inc open))]
        (recur (inc close) (conj values (subs text (inc open) close)))
        values)
      values)))

(defn- text-styles
  "The commands of cmd/textstyles.rs. Its `spec(id, label, menu, params, ...)` calls stand partly
   in the macro `style_cmds!(kind, $p, $menu, $what, $bounds)`, with ids built by `concat!`: read
   them once for each use of the macro."
  [root]
  (let [file "crates/engine/src/cmd/textstyles.rs"
        text (slurp (io/file root file))
        uses (for [use (calls text "style_cmds!(") :let [[_ p _ what bounds] (map literal (fields use))]]
               {"$p" p "$what" what "$bounds" bounds})
        load-params (some->> text (re-find #"(?s)const LOAD_PARAMS: &str = (\".*?[^\\]\");") second literal)
        value (fn value [vars expr]
                (cond
                  (str/starts-with? expr "concat!(") (apply str (map #(value vars %) (fields (first (calls expr "concat!(")))))
                  (= "LOAD_PARAMS" expr) load-params
                  (str/starts-with? expr "$") (get vars expr)
                  :else (literal expr)))]
    (for [call (calls text "spec(")
          :let [parts (fields call)]
          :when (some #(str/starts-with? (first parts) %) ["\"" "concat!("])
          vars (if (str/includes? (first parts) "$") uses [{}])]
      {:id (value vars (nth parts 0)) :label (value vars (nth parts 1)) :params (value vars (nth parts 3))
       :source file})))

(defn- host-commands
  "HOST_COMMANDS of the headless server, (id, label, params) each: file.open, tool.select ..."
  [root]
  (let [path "crates/mcp/src/headless.rs"
        text (slurp (io/file root path))
        start (str/index-of text "const HOST_COMMANDS")
        table (subs text start (str/index-of text "\n];" start))]
    (for [call (calls (subs table (str/index-of table "= &[")) "(")
          :let [[id label params] (map literal (fields call))]]
      {:id id :label label :params params :source path})))

(defn engine
  "Every command a session without a window runs: the registry's `cmd!` entries (`cmd!(query ...)`
   are the read commands), the text style commands built from a macro, and the commands the
   headless server adds itself. The commands of the open window (`ui: true` in
   `vectorcraft-cli commands`) are registered elsewhere and are left out."
  [root]
  (let [registry (for [file (file-seq (io/file root "crates/engine/src/cmd"))
                       :when (and (.isFile file) (str/ends-with? (.getName file) ".rs"))
                       call (calls (slurp file) "cmd!(")
                       :let [parts (fields (str/replace-first (str/triml call) #"^query\s+" ""))]
                       :when (and (<= 7 (count parts)) (str/starts-with? (first parts) "\""))]
                   {:id (literal (nth parts 0)) :label (literal (nth parts 1))
                    :params (literal (nth parts 4))
                    :source (str "crates/engine/src/cmd/" (.getName file))})
        entries (vec (sort-by :id (concat registry (text-styles root) (host-commands root))))]
    (when-not (= (count entries) (count (set (map :id entries))))
      (throw (ex-info "A command id was extracted twice"
                      {:ids (keep (fn [[id n]] (when (< 1 n) id)) (frequencies (map :id entries)))})))
    entries))

(defn- relative [root file]
  (str (.relativize (.toPath (.getCanonicalFile (io/file root)))
                    (.toPath (.getCanonicalFile (io/file file))))))

(defn- mcp-files
  "Rust files that declare MCP tools. Upstream kept them in crates/mcp/src/tools.rs and
   later split that file into the crates/mcp/src/tools/ module; read whichever exist."
  [root]
  (let [base (io/file root "crates/mcp/src")
        single (io/file base "tools.rs")
        dir (io/file base "tools")]
    (concat (when (.isFile single) [single])
            (when (.isDirectory dir)
              (->> (file-seq dir)
                   (filter #(and (.isFile %) (str/ends-with? (.getName %) ".rs")))
                   (sort-by #(.getPath %)))))))

(defn mcp [root]
  (->> (mcp-files root)
       (mapcat (fn [file]
                 (let [source (relative root file)]
                   (keep (fn [body]
                           (let [parts (fields body)]
                             (when (and (<= 5 (count parts)) (str/starts-with? (first parts) "\""))
                               {:name (literal (first parts)) :title (literal (second parts))
                                :description (literal (nth parts 2))
                                ;; Rust composes schema expressions dynamically. Retain their exact
                                ;; expression; do not misrepresent this as evaluated JSON Schema.
                                :input-schema-source (nth parts 3)
                                :source source})))
                         (calls (slurp file) "tool(")))))
       vec))

(defn- head-sha
  "Short revision of the reference checkout, so :reference-revision names what was read. An
   exported tree (git archive) is not a checkout: pass VECTORCRAFT_REV and VECTORCRAFT_VERSION."
  [root]
  (or (System/getenv "VECTORCRAFT_REV")
      (let [process (.start (ProcessBuilder. ["git" "-C" (str root) "rev-parse" "--short=7" "HEAD"]))
            sha (str/trim (slurp (.getInputStream process)))]
        (when-not (zero? (.waitFor process))
          (throw (ex-info "Reference root is not a git checkout; set VECTORCRAFT_REV" {:root root})))
        sha)))

(defn- head-version
  "The reference program version: VECTORCRAFT_VERSION, else the exact tag on HEAD, else nil."
  [root]
  (or (System/getenv "VECTORCRAFT_VERSION")
      (let [process (.start (ProcessBuilder. ["git" "-C" (str root) "describe" "--tags" "--exact-match" "HEAD"]))
            tag (str/trim (slurp (.getInputStream process)))]
        (when (zero? (.waitFor process))
          (str/replace tag #"^v" "")))))

(defn control [root]
  (let [lines (str/split-lines (slurp (io/file root "docs/control-protocol.md")))
        rows (->> lines (drop-while #(not (str/starts-with? % "| Method |")))
                  (drop 2) (take-while #(str/starts-with? % "|"))
                  (take-while #(not (str/includes? % " with `useArtboards`"))))]
    (->> rows
         (mapcat (fn [row]
                   (let [cell (second (split-on row "|"))
                         methods (backtick-values cell)
                         prefix (first methods)]
                     (map (fn [method]
                            (if (and (str/starts-with? method ".")
                                     (str/includes? prefix "."))
                              (str (subs prefix 0 (inc (str/last-index-of prefix "."))) (subs method 1))
                              method)) methods))))
         distinct sort vec)))

(defn -main [root]
  (when-not root (throw (ex-info "Supply VectorCraft reference checkout root" {})))
  (let [catalog (cond-> {:reference-revision (head-sha root) :engine (engine root)
                         :mcp (mcp root) :control (control root)}
                  (head-version root) (assoc :reference-version (head-version root)))]
    (when (or (empty? (:engine catalog)) (empty? (:mcp catalog)) (empty? (:control catalog)))
      (throw (ex-info "Incomplete extraction" (update-vals (dissoc catalog :reference-revision) count))))
    (with-open [writer (io/writer "resources/hive_vectorcraft/catalog.edn")]
      (binding [*out* writer] (pprint/pprint catalog)))
    (println "Extracted" (count (:engine catalog)) "engine commands,"
             (count (:mcp catalog)) "MCP tools," (count (:control catalog)) "control methods")))

(apply -main *command-line-args*)
