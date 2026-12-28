(ns hive-vectorcraft.transport.auth
  "Control-token references for VectorCraft 0.27.0's --control port (docs/control-protocol.md).
   A configuration carries only a reference, never a value: :token-ref
   {:scheme :env :name \"VECTORCRAFT_CONTROL_TOKEN\"} or {:scheme :file :path \"...\"}; with none,
   the environment variables VECTORCRAFT_CONTROL_TOKEN or VECTORCRAFT_CONTROL_TOKEN_FILE name it.
   The value is read per connection into a Redacted box that prints <redacted>; no log, error or
   return value of this namespace carries its value."
  (:require [clojure.string :as str]
            [hive-vectorcraft.core :as core]
            [malli.core :as m])
  (:import (java.nio.charset StandardCharsets)
           (java.nio.file Files LinkOption Paths)
           (java.nio.file.attribute PosixFileAttributes PosixFilePermissions)))

(def max-token-bytes
  "Largest a token file may be (the app writes 64 hex digits and a newline)."
  4096)

(deftype Redacted [value]
  Object
  (toString [_] "<redacted>"))

(defmethod print-method Redacted [_ ^java.io.Writer w] (.write w "#<redacted>"))

(def token-file-advice
  "How to keep a control-token file trustworthy."
  "Keep the token in a regular file only you can read (mode 600), e.g. `umask 077; python3 -c 'import secrets;print(secrets.token_hex(32))' > ~/.private/vectorcraft-control.token`.")

(def ^:private env-name-pattern #"^[A-Z][A-Z0-9_]*_CONTROL_(TOKEN|KEY)(_FILE)?$")

(defn- expand-home
  "Expand a leading ~/ to the user's home directory; other paths pass through."
  [path]
  (if (or (= "~" path) (.startsWith ^String path "~/"))
    (str (System/getProperty "user.home") (subs path 1))
    path))

(defn- env-value [getenv name]
  (some-> ((or getenv #(System/getenv ^String %)) name) str str/trim not-empty))

(defn- valid-ref?
  "Whether `ref` is a reference, not a value."
  [ref]
  (and (map? ref)
       (boolean
         (case (:scheme ref)
           :env (and (string? (:name ref)) (re-matches env-name-pattern (:name ref)))
           :file (and (string? (:path ref)) (not (str/blank? (:path ref))))
           false))))

(defn- token-like?
  "Whether `path` holds a run of 32 or more hex digits as a whole path segment: a pasted token."
  [path]
  (and (string? path) (boolean (re-find #"(?:^|[/\s])[0-9A-Fa-f]{32,}\s*$" path))))

(defn- ref-of
  "The TokenRef a configuration names: :token-ref, else VECTORCRAFT_CONTROL_TOKEN, else
   VECTORCRAFT_CONTROL_TOKEN_FILE, else nil (none configured). A configured :token-ref that is not
   a reference, and a path that is a token, are refusals that do not repeat it."
  [config getenv]
  (let [configured (:token-ref config)
        env-file (env-value getenv "VECTORCRAFT_CONTROL_TOKEN_FILE")
        refuse #(core/refusal :vectorcraft/token-refused %)]
    (cond
      (and (map? configured) (= :file (:scheme configured)) (token-like? (:path configured)))
      (refuse "The :path of :token-ref looks like the token itself, not a file. Put the token in a file only you can read and name that file; never put the token value in config.")
      (some? configured)
      (if (valid-ref? configured)
        configured
        (refuse "Configure :token-ref as a reference, {:scheme :env :name \"VECTORCRAFT_CONTROL_TOKEN\"} or {:scheme :file :path \"...\"}; never put the token value in config."))
      (env-value getenv "VECTORCRAFT_CONTROL_TOKEN") {:scheme :env :name "VECTORCRAFT_CONTROL_TOKEN"}
      (token-like? env-file)
      (refuse "VECTORCRAFT_CONTROL_TOKEN_FILE looks like the token itself, not a file. Name the token file there, or use VECTORCRAFT_CONTROL_TOKEN for the token.")
      env-file {:scheme :file :path env-file}
      :else nil)))

(defn- source-name [ref]
  (case (:scheme ref)
    :env (str "environment variable " (:name ref))
    :file (str "token file " (:path ref))
    "the :token-ref"))

(defn- secret-problem
  "Why `value` cannot be VectorCraft's control token, or nil."
  [value]
  (when-not (re-matches #"[0-9A-Fa-f]{32,1024}" value)
    "does not hold 32 to 1024 hex characters, which VectorCraft 0.27.0's control port requires"))

(defn- same-file? [^PosixFileAttributes a ^PosixFileAttributes b]
  (and (some? (.fileKey a)) (= (.fileKey a) (.fileKey b))))

(defn- open-file
  "Open `p` for reading; a symbolic link is refused by the open itself."
  [p]
  (Files/newInputStream p (into-array java.nio.file.OpenOption [LinkOption/NOFOLLOW_LINKS])))

(defn- file-attributes ^PosixFileAttributes [p]
  (Files/readAttributes ^java.nio.file.Path p PosixFileAttributes
                        ^"[Ljava.nio.file.LinkOption;" (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])))

(defn- read-trusted
  "Read a small secret file as text: refuse a symlink, a non-regular file, a file another user
   owns, one other users can access, one over max-token-bytes, and one that `open` (path -> stream)
   finds to be another file than the checked one. Never reports the contents."
  ([path] (read-trusted path open-file))
  ([path open]
   (let [refuse (fn [problem] (core/refusal :vectorcraft/token-refused (str path ": " problem ". " token-file-advice)))]
     (try
       (let [p (Paths/get ^String (expand-home path) (make-array String 0))
             attrs (file-attributes p)
             mode (PosixFilePermissions/toString (.permissions attrs))]
         (cond
           (.isSymbolicLink attrs) (refuse "is a symbolic link, which could point at another user's file")
           (not (.isRegularFile attrs)) (refuse "is not a regular file")
           (not= (.getName (.owner attrs)) (System/getProperty "user.name"))
           (refuse (str "is owned by another user (" (.getName (.owner attrs)) ")"))
           (not (re-matches #"r[w-][x-]------" mode))
           (refuse (str "other users have access to it (mode " mode "; it must be readable by you alone)"))
           (> (.size attrs) max-token-bytes) (refuse "is too large for a token file")
           :else
           (with-open [in ^java.io.InputStream (open p)]
             (let [bytes (.readNBytes in (inc max-token-bytes))]
               ;; The name still means the checked file after the open, so the open file is that one.
               (cond
                 (not (same-file? attrs (file-attributes p))) (refuse "was replaced while it was read")
                 (> (alength bytes) max-token-bytes) (refuse "is too large for a token file")
                 :else {:ok (String. bytes StandardCharsets/UTF_8)})))))
       (catch java.nio.file.NoSuchFileException _
         (core/refusal :vectorcraft/token-missing (str path ": no such token file; start VectorCraft with --control-token-file so it writes one, or set VECTORCRAFT_CONTROL_TOKEN.")))
       (catch Exception e
         (refuse (str "could not be read (" (.getSimpleName (class e)) ")")))))))

(defn- read-ref
  "Resolve one TokenRef: {:ok Redacted :source string} or a refusal naming the source."
  [ref getenv]
  (let [src (source-name ref)
        raw (case (:scheme ref)
              :env (if-let [v (env-value getenv (:name ref))]
                     {:ok v}
                     (core/refusal :vectorcraft/token-missing
                                   (str (:name ref) " is not set in the hive JVM's environment; export the token VectorCraft was started with before starting hive, or use :token-ref {:scheme :file :path ...}.")))
              :file (read-trusted (:path ref))
              (core/refusal :vectorcraft/token-refused "Configure :token-ref as {:scheme :env :name ...} or {:scheme :file :path ...}."))
        value (some-> (:ok raw) str str/trim)]
    (cond
      (:error raw) raw
      (secret-problem value) (core/refusal :vectorcraft/token-refused (str "The " src " " (secret-problem value) "."))
      :else {:ok (->Redacted value) :source src})))

(defn resolve-token
  "Resolve the configured control token: nil when no token is configured (0.24.1 works without one),
   {:ok Redacted :source string} when one resolved, or a refusal. Read per connection."
  [config getenv]
  (let [ref (ref-of (or config {}) getenv)]
    (cond
      (:error ref) ref
      (nil? ref) nil
      :else (let [r (read-ref ref getenv)]
              (cond-> r (:error r) (assoc-in [:error :source] (source-name ref)))))))

(def none-hint
  "token wanted, none configured: VectorCraft 0.27.0 refuses a connection without its control token. Start it with --control-token-file FILE (or --control-token) and set VECTORCRAFT_CONTROL_TOKEN_FILE (or export VECTORCRAFT_CONTROL_TOKEN) for hive, or configure :token-ref; without a window, unset :control-port and hive uses vectorcraft-cli mcp --headless, which needs no window, port or token.")

(defn token-status
  "Doctor's view of the control token: {:status :configured|:token-missing|:token-refused|:none,
   :source string-or-nil, :hint string-or-nil}. Never carries the token's value."
  [config getenv]
  (let [r (resolve-token config getenv)]
    (cond
      (nil? r) {:status :none :source nil :hint none-hint}
      (:error r) {:status (if (= :vectorcraft/token-missing (get-in r [:error :kind])) :token-missing :token-refused)
                  :source (get-in r [:error :source])
                  :hint (get-in r [:error :hint])}
      :else {:status :configured :source (:source r) :hint nil})))

(defn wire-lines
  "The request lines one connection sends, in order: when a token (a Redacted or nil) is given the
   auth handshake comes first ({\"id\":\"auth\",\"method\":\"auth\",\"params\":{\"token\":...}}),
   then the request. Without a token only the request goes out, as for VectorCraft 0.24.1."
  [token request]
  (if token
    [{:id "auth" :method "auth" :params {:token (.-value ^Redacted token)}} request]
    [request]))

(defn redact
  "Replace every occurrence of the secret (a Redacted or a string) in `text` with <redacted>."
  [text token]
  (let [value (if (instance? Redacted token) (.-value ^Redacted token) (some-> token str))]
    (if (and (string? text) (string? value) (not (str/blank? value)))
      (str/replace text value "<redacted>")
      text)))

(m/=> resolve-token [:=> [:cat [:maybe :map] [:maybe ifn?]]
                     [:maybe [:or [:map [:ok [:fn #(instance? Redacted %)]] [:source :string]]
                                  [:map [:error [:map [:kind :keyword] [:hint :string]]]]]]])
(m/=> token-status [:=> [:cat [:maybe :map] [:maybe ifn?]]
                    [:map [:status [:enum :configured :token-missing :token-refused :none]]
                     [:source [:maybe :string]] [:hint [:maybe :string]]]])
(m/=> wire-lines [:=> [:cat [:maybe [:fn #(instance? Redacted %)]] [:map [:method :string]]] [:vector :map]])
(m/=> redact [:=> [:cat :any [:maybe [:or [:fn #(instance? Redacted %)] :string]]] :any])