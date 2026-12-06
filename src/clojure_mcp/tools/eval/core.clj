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
   - :out/:err entries show raw text
   A truncated value says where the whole value is: opts' :eval-id is the id
   it is kept under, :not-retained? says this REPL keeps none."
  ([entry env-type] (format-value entry env-type nil))
  ([[k v] env-type {:keys [eval-id not-retained?]}]
   (string/trim-newline
    (case k
      :value (str "=> " v
                  (when (<= nrepl/truncation-length (count v))
                    (cond
                      eval-id
                      (str " ... RESULT TRUNCATED: the full value is (clj-mcp.repl-tools/res " eval-id ")")
                      not-retained?
                      " ... RESULT TRUNCATED (not kept by id: only a Clojure JVM REPL keeps results)"
                      :else " ... RESULT TRUNCATED")))
      :ns (format-divider v env-type)
      (str v)))))

(defn format-eval-outputs
  "Formats a group of outputs (leading up to and including a value)."
  ([outputs env-type] (format-eval-outputs outputs env-type nil))
  ([outputs env-type opts]
   (->> outputs
        (map #(format-value % env-type opts))
        (string/join "\n"))))

(defn partition-and-format-outputs
  "Formats all outputs, grouping by expression (each ending with :ns divider).
   Context map can include:
   - :env-type - the environment type keyword (:clj, :shadow, etc.)
   - :shadow-cljs-mode? - boolean for shadow-cljs CLJS mode status
   - :eval-id - the id the eval's last value is kept under in the REPL
   - :not-retained? - true when this REPL keeps no values by id

   For shadow-cljs, prepends a mode status message."
  ([outputs] (partition-and-format-outputs outputs nil))
  ([outputs {:keys [env-type shadow-cljs-mode? show-shadow-message? eval-id not-retained?]}]
   (let [prefix (when (and (= env-type :shadow)
                           (not (false? show-shadow-message?)))
                  [(shadow-cljs-mode-message shadow-cljs-mode?)])
         groups (vec (partition-outputs outputs))
         value-group? (fn [group] (some #(= :value (first %)) group))
         ;; only the last value is the one kept under eval-id
         kept (->> groups (keep-indexed #(when (value-group? %2) %1)) last)
         formatted (vec (map-indexed
                         (fn [i group]
                           (format-eval-outputs group env-type
                                                {:eval-id (when (= i kept) eval-id)
                                                 :not-retained? not-retained?}))
                         groups))]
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

;; Background evals and retained results
;;
;; With :background? an eval that outlasts its timeout is left running in the
;; target JVM, and every eval's last value is kept there by id, in the
;; registry of clj-mcp.repl-tools (resources/clojure-mcp/repl_helpers.clj).

(defonce ^{:doc "Evals this server left running, and their results once they
  settle: [endpoint eval-id] -> {:fut :responses :conn :session-id
  :nrepl-eval-id :started}."}
  background-evals
  (atom {}))

(def ^:private settled-background-limit
  "How many settled background evals this server keeps for reading by id."
  20)

(defn- code-preview [code]
  (let [code (string/trim (str code))]
    (if (< 120 (count code))
      (str (subs code 0 120) "...")
      code)))

(defn- register-background!
  [k entry]
  (swap! background-evals
         (fn [evals]
           (let [settled (->> evals
                              (filter #(realized? (:fut (val %))))
                              (sort-by #(:started (val %))))
                 excess (- (count settled) settled-background-limit)]
             (assoc (apply dissoc evals (map key (take (max 0 excess) settled)))
                    k entry)))))

(defn- begin-eval!
  "Registers a running eval in the target JVM and returns its id, or nil.
   Runs in its own session: the eval's session is busy."
  [nrepl-client code started]
  (let [form (str "(clj-mcp.repl-tools/-begin! " (pr-str (code-preview code)) " "
                  (- (System/currentTimeMillis) started) ")")
        begin #(some->> (nrepl/eval-code nrepl-client form :session-type :eval-registry)
                        (some :value)
                        parse-long)]
    (try
      (or (begin)
          ;; a restarted JVM has lost the helpers this server loaded once
          (do (nrepl/load-repl-helpers nrepl-client :clj)
              (begin)))
      (catch Exception e
        (log/warn e "Could not register a background eval")
        nil))))

(defn- interrupted? [responses]
  (boolean (some #(some #{"interrupted"} (:status %)) responses)))

(defn- settle-form
  "A form that records, in the eval's own session, how the eval ended. It
   leaves *1, *2 and *3 as the eval left them: the REPL shifts them once
   more after this form, so the form shifts them back first and returns *1."
  [id status value-expr code ms]
  (str "(clojure.core/let [v clojure.core/*1]"
       " (set! clojure.core/*1 clojure.core/*2)"
       " (set! clojure.core/*2 clojure.core/*3)"
       " (clojure.core/when-let [f (clojure.core/resolve 'clj-mcp.repl-tools/-settle!)]"
       " (f " (pr-str id) " " status " " value-expr " " (pr-str (code-preview code)) " " ms "))"
       " v)"))

(defn- settle!
  "Records the eval's end in the target JVM's registry and returns its id
   (`id`, or a new one when `id` is nil), or nil when it could not."
  [nrepl-client conn session-id id code started responses {:keys [outputs error]}]
  (let [value? (some #(= :value (first %)) outputs)
        [status value-expr] (cond
                              (interrupted? responses) [:cancelled "nil"]
                              error [:error "clojure.core/*e"]
                              value? [:done "v"]
                              :else [:done "nil"])]
    ;; an eval that returned nothing and did not fail has nothing to keep
    (when (or id value? (not= status :done))
      (let [form (settle-form id status value-expr code (- (System/currentTimeMillis) started))
            settle #(some->> (nrepl/eval-in-session* conn session-id form)
                             (keep :out)
                             (apply str)
                             (re-find #"eval-id:(\d+)")
                             second
                             parse-long)]
        (try
          (or (settle)
              (do (nrepl/load-repl-helpers nrepl-client :clj)
                  (settle))
              id)
          (catch Exception e
            (log/warn e "Could not record the eval's result")
            id))))))

(defn- running-result
  "The result for an eval that is still running: its output so far and how
   to reach it."
  [id responses started]
  {:outputs (conj (:outputs (process-responses responses))
                  [:note (str ";; eval " id " still running after "
                              (- (System/currentTimeMillis) started) "ms, not interrupted. "
                              "clojure_eval with eval_id " id " waits for its result; "
                              "add cancel true to interrupt it.")])
   :error false
   :eval-id id
   :running true})

(defn- interrupt-on-timeout [conn session-id eval-id fut timeout-ms why]
  (nrepl/interrupt* conn session-id eval-id)
  ;; Wait for the interrupt to land before answering: nREPL replaces the
  ;; session's queue when it interrupts, and an eval sent to the session
  ;; before that is dropped and never answered.
  (when (= ::waiting (deref fut 2000 ::waiting))
    (future-cancel fut))
  {:outputs (cond-> [[:err (str "Eval timed out after " timeout-ms "ms.")]
                     [:err "Perhaps, you had an infinite loop or an eval that ran too long."]]
              why (conj [:err why]))
   :error true})

(defn evaluate-code
  "Evaluates Clojure code using the nREPL client.
   
   Parameters:
   - nrepl-client: The nREPL client to use for evaluation
   - opts: A map of options:
     - :code The Clojure code to evaluate as a string
     - :timeout_ms the timeout in milliseconds
     - :background? for a Clojure JVM nREPL with clj-mcp.repl-tools loaded:
       keep the eval's last value in the JVM under an id, and when the
       timeout passes leave the eval running instead of interrupting it
   
   Returns:
   - A map with :outputs (raw outputs), :error (boolean flag). With
     :background? also :eval-id, :value-kept true when `res` of that id is
     the eval's last value, and :running true when the eval outlasted the
     timeout; `await-eval` reads such an eval later."
  [nrepl-client opts]
  (let [{:keys [code timeout_ms session-type background?]} opts
        timeout-ms (or timeout_ms 20000)
        form-str code
        session-type (or session-type :default)
        conn (nrepl/open-connection nrepl-client)]

    (try
      (let [session-id (nrepl/ensure-session nrepl-client conn session-type)
            eval-id (nrepl/new-eval-id)
            started (System/currentTimeMillis)
            responses (atom [])
            ;; :foreground until the caller stops waiting (:background) or the
            ;; eval ends first (:settling); whoever wins the swap decides
            mode (atom :foreground)
            ;; delivered once backgrounding is done: {:id :detached?} or nil
            background (promise)
            fut (future
                  (try
                    (nrepl/eval-code* nrepl-client conn form-str
                                      {:session-type session-type
                                       :session-id session-id
                                       :eval-id eval-id
                                       :on-response #(swap! responses conj %)})
                    (let [responses @responses
                          ;; read in the eval's own session, before that
                          ;; session is closed; a cancelled eval has no
                          ;; failure to explain
                          result (cond-> (process-responses responses)
                                   (not (interrupted? responses))
                                   (add-exception-details nrepl-client conn session-id session-type))]
                      (if-not background?
                        result
                        (let [{:keys [id detached?]}
                              (when-not (compare-and-set! mode :foreground :settling)
                                @background)
                              id (settle! nrepl-client conn session-id id code started responses result)]
                          ;; a detached session served only this eval
                          (when detached?
                            (nrepl/close-session* conn session-id))
                          (cond-> result
                            id (assoc :eval-id id)
                            ;; `res id` is the value only for an eval that
                            ;; returned: after a throw it is the exception
                            (and id (not (:error result)) (not (interrupted? responses)))
                            (assoc :value-kept true)
                            (interrupted? responses)
                            (update :outputs conj [:note ";; eval cancelled"])))))
                    (catch Exception e
                      (log/error e "Error during nREPL eval")
                      {:outputs [[:err (str "Internal Error: " (.getMessage e))]] :error true})
                    (finally
                      ;; The connection is closed after the eval thread completes.
                      (nrepl/close-connection conn))))
            res (deref fut timeout-ms :timeout)]
        (cond
          (not= res :timeout) res

          (not background?)
          (interrupt-on-timeout conn session-id eval-id fut timeout-ms nil)

          ;; the eval ended as the timeout passed and is recording its result
          (not (compare-and-set! mode :foreground :background)) @fut

          :else
          (try
            (if-let [id (begin-eval! nrepl-client code started)]
              (let [detached? (try
                                (nrepl/detach-session! nrepl-client session-type session-id)
                                true
                                (catch Exception e
                                  (log/warn e "Could not give the next eval its own session")
                                  false))]
                (register-background! [(nrepl/endpoint nrepl-client) id]
                                      {:fut fut
                                       :responses responses
                                       :conn conn
                                       :session-id session-id
                                       :nrepl-eval-id eval-id
                                       :started started})
                (deliver background {:id id :detached? detached?})
                (running-result id @responses started))
              (do
                ;; first: the eval thread may already wait on the promise,
                ;; and interrupt-on-timeout waits for that thread
                (deliver background nil)
                (interrupt-on-timeout conn session-id eval-id fut timeout-ms
                                      "It could not be left running: clj-mcp.repl-tools did not answer.")))
            (finally
              ;; never leave the eval thread waiting on the promise
              (deliver background nil)))))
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

(defn await-eval
  "Reads a background eval by the id `evaluate-code` returned for it: waits
   up to :timeout_ms for it to settle and returns its result, or its output
   so far when it still runs. With :cancel it is interrupted first."
  [nrepl-client {:keys [eval_id timeout_ms cancel]}]
  (if-let [{:keys [fut responses conn session-id nrepl-eval-id started]}
           (get @background-evals [(nrepl/endpoint nrepl-client) eval_id])]
    (do
      (when (and cancel (not (realized? fut)))
        ;; nREPL answers an interrupt, and ends the interrupted eval, on the
        ;; connection the interrupt came in on: it has to be the eval's own
        (nrepl/interrupt* conn session-id nrepl-eval-id))
      (let [res (deref fut (if cancel 5000 (or timeout_ms 20000)) :timeout)]
        (cond
          (not= res :timeout) res
          cancel (update (running-result eval_id @responses started) :outputs conj
                         [:note ";; interrupt sent, but the eval has not stopped yet"])
          :else (running-result eval_id @responses started))))
    {:outputs [[:err (str "No background eval " eval_id " on this REPL: only evals that outlasted "
                          "their timeout are read by eval_id. For a finished eval's value, "
                          "evaluate (clj-mcp.repl-tools/res " eval_id ").")]]
     :error true}))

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
