(ns clojure-mcp.tools.eval.core
  "Core implementation for the eval tool.
   This namespace contains the pure functionality without any MCP-specific code."
  (:require
   [clojure-mcp.nrepl :as nrepl]
   [clojure-mcp.delimiter :as delimiter]
   [clojure-mcp.sexp.paren-utils :as paren-utils]
   [clojure.edn :as edn]
   [clojure.string :as string]
   [taoensso.timbre :as log]))

;; Eval results formatting
;; The goal is to make it clear for the LLM to understand

(defn format-divider
  "Creates a divider string with namespace and env-type info.
   Format: *======== user | clj ========*"
  [ns-str env-type]
  (str "*======== " (or ns-str "?") " | " (if env-type (name env-type) "?") " ========*"))

(defn shadow-cljs-mode-message
  "Returns a message about the shadow-cljs REPL mode status."
  [in-cljs-mode?]
  (if in-cljs-mode?
    ";; shadow-cljs repl is in CLJS mode"
    (str ";; shadow-cljs repl is NOT in CLJS mode\n"
         ";; use (shadow/active-builds) to list builds available\n"
         ";; use (shadow/repl <build-id>) to jack into a CLJS repl")))

(defn partition-outputs
  "Partitions outputs into groups, each ending with a :ns entry.
   This groups all output leading up to and including the namespace divider."
  [outputs]
  (when (not-empty outputs)
    (let [[pre-ns-parts [ns-entry & xs]] (split-with #(not= :ns (first %)) outputs)]
      (cons (cond-> (vec pre-ns-parts)
              ns-entry (conj ns-entry))
            (partition-outputs xs)))))

(defn format-value
  "Formats a single output entry.
   - :value entries show the result with => prefix
   - :ns entries show the divider with namespace and env-type
   - :out/:err entries show raw text"
  [[k v] env-type]
  (string/trim-newline
   (case k
     :value (str "=> " v
                 (when (<= nrepl/truncation-length (count v))
                   " ... RESULT TRUNCATED"))
     :ns (format-divider v env-type)
     (str v))))

(defn format-eval-outputs
  "Formats a group of outputs (leading up to and including a value)."
  [outputs env-type]
  (->> outputs
       (map #(format-value % env-type))
       (string/join "\n")))

(defn partition-and-format-outputs
  "Formats all outputs, grouping by expression (each ending with :ns divider).
   Context map can include:
   - :env-type - the environment type keyword (:clj, :shadow, etc.)
   - :shadow-cljs-mode? - boolean for shadow-cljs CLJS mode status

   For shadow-cljs, prepends a mode status message."
  ([outputs] (partition-and-format-outputs outputs nil))
  ([outputs {:keys [env-type shadow-cljs-mode? show-shadow-message?]}]
   (let [prefix (when (and (= env-type :shadow)
                           (not (false? show-shadow-message?)))
                  [(shadow-cljs-mode-message shadow-cljs-mode?)])
         formatted (mapv #(format-eval-outputs % env-type) (partition-outputs outputs))]
     (if prefix
       (into prefix formatted)
       formatted))))

(defn repair-code
  [code]
  (if (delimiter/delimiter-error? code)
    (or (paren-utils/parinfer-repair code) code)
    code))

;; Exception details
;; nREPL's :err text names only Clojure's "triaged" cause, so intermediate
;; causes, their ex-data and the trace are lost. After an error we read `*e`
;; in the same session and format its cause chain and a trimmed stack trace.

(def exception-details-code
  "Evaluated in the failed eval's session. Returns a string holding an EDN map
   {:chain [{:class :message :data-keys :data-preview}] :omitted n :root {...} :frames [[class method file line]]}
   or nil when `*e` is unset. :chain holds at most 10 causes; when the real
   chain is longer, :omitted counts the rest and :root describes the real root
   cause. :frames come from the real root cause. Printing is bounded so a huge
   or infinite ex-data value cannot hang the eval."
  "(when-let [e *e]
     (let [bp (fn [x] (binding [*print-length* 10 *print-level* 3] (pr-str x)))]
       (let [all (->> (iterate #(.getCause ^Throwable %) e) (take-while some?) (take 200) vec)
             root (peek all)
             trunc (fn [s n] (let [s (str s)] (if (< n (count s)) (str (subs s 0 n) \"...\") s)))
             desc (fn [^Throwable t]
                    (cond-> {:class (.getName (class t))
                             :message (trunc (.getMessage t) 500)}
                      (instance? clojure.lang.IExceptionInfo t)
                      (assoc :data-keys (mapv #(trunc (bp %) 60) (keys (ex-data t)))
                             :data-preview (trunc (bp (ex-data t)) 120))))]
         (pr-str
          (cond-> {:chain (mapv desc (take 10 all))
                   :frames (mapv (fn [^StackTraceElement f]
                                   [(.getClassName f) (.getMethodName f) (.getFileName f) (.getLineNumber f)])
                                 (take 80 (.getStackTrace ^Throwable root)))}
            (< 10 (count all)) (assoc :omitted (- (count all) 10) :root (desc root)))))))")

(def ^:private machinery-prefixes
  "Class-name prefixes of frames that are how evaluation happens, not what
   happened: nREPL, the Clojure compiler/REPL loop, threads and executors."
  ["nrepl." "clojure.lang.Compiler" "clojure.main" "clojure.core$eval"
   "clojure.lang.RestFn" "clojure.lang.AFn" "clojure.lang.Var"
   "clojure.core$apply" "clojure.core$binding_conveyor_fn"
   "java.lang.Thread" "java.util.concurrent" "java.lang.reflect"
   "jdk.internal.reflect" "sun.reflect"
   "clojure.lang.LazySeq"])

(def max-trace-frames 8)

(defn- machinery-frame? [[class-name]]
  (some #(string/starts-with? class-name %) machinery-prefixes))

(defn- format-frame [[class-name method file line]]
  (let [loc (when file (str file (when (pos? line) (str ":" line))))
        fn-frame? (#{"invoke" "invokeStatic" "doInvoke" "invokePrim" "applyTo"} method)
        sym (if fn-frame?
              (string/replace (clojure.lang.Compiler/demunge class-name) #"--\d+$" "")
              (str class-name "." method))]
    (str sym (when loc (str " (" loc ")")))))

(defn trim-frames
  "Formats raw [class method file line] frames: drops machinery frames,
   collapses the invoke/invokeStatic pair Clojure emits per call, and keeps at
   most `max-trace-frames`. Returns {:lines [...] :omitted n}."
  [frames]
  (let [lines (->> frames
                   (remove machinery-frame?)
                   (map format-frame)
                   (dedupe)
                   vec)]
    {:lines (subvec lines 0 (min max-trace-frames (count lines)))
     :omitted (max 0 (- (count lines) max-trace-frames))}))

(defn format-exception-details
  "Formats the map returned by `exception-details-code` (already read as data)
   as text: the cause chain with ex-data, then the trimmed root-cause trace.
   Returns nil when there is nothing to show."
  [{:keys [chain frames omitted root]}]
  (when (seq chain)
    (let [n (count chain)
          chain-lines (map-indexed
                       (fn [i {:keys [class message data-keys data-preview]}]
                         (str "  " (inc i) ". " class ": " message
                              (when (and (= i (dec n)) (not omitted)) " (root cause)")
                              (when (seq data-keys)
                                (str "\n     ex-data keys " (string/join " " data-keys)
                                     "\n     ex-data " data-preview))))
                       chain)
          {:keys [lines] omitted-frames :omitted} (trim-frames frames)]
      (str "Cause chain:\n" (string/join "\n" chain-lines)
           (when omitted
             (str "\n  ... " omitted " more causes\n  root cause: " (:class root) ": " (:message root)))
           (when (seq lines)
             (str "\nRoot cause stack trace (nREPL/eval frames removed):\n"
                  (string/join "\n" (map #(str "  " %) lines))
                  (when (pos? omitted-frames) (str "\n  ... " omitted-frames " more frames"))))))))

(defn parse-exception-details
  "Reads the `:value` string of `exception-details-code`'s eval. The value is
   the printed form of a string holding EDN. Returns nil if it can't be read."
  [value]
  (try
    (when-let [s (edn/read-string value)]
      (edn/read-string s))
    (catch Exception _ nil)))

(defn- add-exception-details
  "When the eval failed on a JVM Clojure nREPL, appends the exception details
   read from `*e` to the outputs. Any failure here leaves the result as is."
  [result nrepl-client conn session-id session-type]
  (if-not (and (:error result)
               ;; other session types (e.g. :figwheel) may be ClojureScript
               (contains? #{nil :default :tools} session-type)
               (contains? #{nil :clj} (nrepl/get-port-env-type nrepl-client)))
    result
    (try
      (let [{:keys [responses]} (nrepl/eval-code* nrepl-client conn exception-details-code
                                                  {:session-type session-type
                                                   :session-id session-id})
            details (some-> (some :value responses) parse-exception-details format-exception-details)]
        (cond-> result
          details (update :outputs conj [:err details])))
      (catch Exception e
        (log/debug e "Could not read exception details")
        result))))

(defn- process-responses [responses]
  (let [outputs (atom [])
        error-occurred (atom false)]
    (doseq [msg responses]
      (when (:out msg) (swap! outputs conj [:out (:out msg)]))
      (when (:err msg) (swap! outputs conj [:err (:err msg)]))
      (when (:value msg)
        (swap! outputs conj [:value (:value msg)])
        (swap! outputs conj [:ns (:ns msg)]))
      (when (:ex msg)
        (reset! error-occurred true)
        (swap! outputs conj [:err (:ex msg)]))
      (when (some #{"error" "eval-error"} (:status msg))
        (reset! error-occurred true)))
    {:outputs @outputs :error @error-occurred}))

(defn evaluate-code
  "Evaluates Clojure code using the nREPL client.
   
   Parameters:
   - nrepl-client: The nREPL client to use for evaluation
   - opts: A map of options:
     - :code The Clojure code to evaluate as a string
     - :timeout_ms the timeout in milliseconds
   
   Returns:
   - A map with :outputs (raw outputs), :error (boolean flag)"
  [nrepl-client opts]
  (let [{:keys [code timeout_ms session-type]} opts
        timeout-ms (or timeout_ms 20000)
        form-str code
        session-type (or session-type :default)
        conn (nrepl/open-connection nrepl-client)]

    (try
      (let [session-id (nrepl/ensure-session nrepl-client conn session-type)
            eval-id (nrepl/new-eval-id)
            fut (future
                  (try
                    (let [{:keys [responses]} (nrepl/eval-code* nrepl-client conn form-str
                                                                {:session-type session-type
                                                                 :session-id session-id
                                                                 :eval-id eval-id})]
                      (-> (process-responses responses)
                          (add-exception-details nrepl-client conn session-id session-type)))
                    (catch Exception e
                      (log/error e "Error during nREPL eval")
                      {:outputs [[:err (str "Internal Error: " (.getMessage e))]] :error true})
                    (finally
                      ;; The connection is closed after the eval thread completes.
                      (nrepl/close-connection conn))))
            res (deref fut timeout-ms :timeout)]
        (if (= res :timeout)
          (do
            (nrepl/interrupt* conn session-id eval-id)
            (future-cancel fut)
            {:outputs [[:err (str "Eval timed out after " timeout-ms "ms.")]
                       [:err "Perhaps, you had an infinite loop or an eval that ran too long."]]
             :error true})
          res))
      (catch Exception e
        ;; ensure the connection is closed if something failed before the future started
        (nrepl/close-connection conn)
        ;; prevent connection errors from confusing the LLM
        (log/error e "Error when trying to eval on the nrepl connection")
        (throw
         (ex-info
          (str "Internal Error: Unable to reach the nREPL "
               "thus we are unable to execute the bash command.")
          {:error-type :connection-error}
          e))))))

(defn evaluate-with-repair
  "Evaluates Clojure code with automatic repair of delimiter errors.
   First attempts to repair any delimiter errors in the code, 
   then evaluates the repaired code if successful.
   
   Parameters:
   - nrepl-client: The nREPL client to use for evaluation
   - opts: A map of options:
     - :code The Clojure code to evaluate as a string
     - :session Optional session
   Returns:
   - A map with :outputs (raw outputs), :error (boolean flag), :repaired (boolean flag)"
  [nrepl-client opts]
  (let [{:keys [code]} opts
        repaired-code (repair-code code)
        repaired? (not= repaired-code code)
        opts (assoc opts :code repaired-code)]
    (assoc (evaluate-code nrepl-client opts)
           :repaired repaired?)))
