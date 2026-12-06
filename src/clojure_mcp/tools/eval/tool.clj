(ns clojure-mcp.tools.eval.tool
  "Implementation of the eval tool using the tool-system multimethod approach."
  (:require
   [clojure-mcp.tool-system :as tool-system]
   [clojure-mcp.tools.eval.core :as core]
   [clojure-mcp.config :as config]
   [clojure-mcp.nrepl :as nrepl]
   [clojure-mcp.tools.eval.deadline :as deadline]
   [clojure-mcp.tools.eval.discovery :as discovery]
   [clojure.string :as str]))

;; Factory function to create the tool configuration
(defn create-eval-tool
  "Creates the evaluation tool configuration"
  ([nrepl-client-atom]
   (create-eval-tool nrepl-client-atom {}))
  ([nrepl-client-atom {:keys [session-type deadline-grace-ms] :as _config}]
   (cond-> {:tool-type ::clojure-eval
            :nrepl-client-atom nrepl-client-atom
            :timeout 20000
            :deadline-grace-ms (or deadline-grace-ms deadline/default-grace-ms)}
     session-type (assoc :session-type session-type))))

;; Implement the required multimethods for the eval tool
(defmethod tool-system/tool-annotations ::clojure-eval [_]
  {:title "Evaluate Clojure Code"
   :destructive? true})

(defmethod tool-system/tool-description ::clojure-eval [_]
  "Takes a Clojure Expression and evaluates it in the current namespace. For example, providing \"(+ 1 2)\" will evaluate to 3.

This tool is intended to execute Clojure code. This is very helpful for verifying that code is working as expected. It's also helpful for REPL driven development.

If you send multiple expressions they will all be evaluated individually and their output will be clearly partitioned.

RESULTS BY ID: on a Clojure JVM REPL a result ends with `;; eval N`, and the eval's last value is kept in that JVM. A long value is printed truncated; evaluate e.g. `(count (clj-mcp.repl-tools/res N))` to work on the whole value without running the eval again (for an eval that threw, `res` returns the exception, and the result shows its cause chain). The 20 most recently used results are kept; `res` on an older id says it was evicted.

LONG EVALS: an eval still running after `timeout_ms` is not interrupted. The result says `eval N still running` and other evals work meanwhile. Call again with `eval_id` N (no `code`) to wait up to `timeout_ms` for its result and output, add `cancel` true to interrupt it, and evaluate `(clj-mcp.repl-tools/evals)` to list running and kept evals. Other REPLs (shadow-cljs, babashka ...) keep no results and interrupt an eval at its timeout.

IMPORTANT: When using `require` to reload namespaces ALWAYS use `:reload` to ensure you get the latest version of files.

PORT PARAMETER: when a project runs more than one nREPL (e.g. a Clojure JVM AND a shadow-cljs build on different ports), pass `port` to target a specific one. Without it the port comes from the project's `.nrepl-port`, which may be the wrong REPL or none. If no port resolves, the result lists the running nREPLs and how to start this project's REPL.

SOCKET PARAMETER: an nREPL listening on a Unix domain socket (e.g. `zgh serve --nrepl-socket <path>`) has no port: pass its path as `socket` instead of `port`.

CLOJURESCRIPT: a shadow-cljs nREPL is a Clojure REPL until upgraded. To evaluate in a build's live runtime (browser or Node), use the `cljs_eval` tool, which reads `.shadow-cljs/nrepl.port` and needs no nested REPL. `cljs_build_status` shows compile errors; `cljs_project_state` lists builds and runtimes.

REPL helper functions are automatically loaded in the 'clj-mcp.repl-tools' namespace, providing convenient namespace and symbol exploration:

Namespace/Symbol inspection functions:
  clj-mcp.repl-tools/list-ns           - List all available namespaces
  clj-mcp.repl-tools/list-vars         - List all vars in namespace
  clj-mcp.repl-tools/doc-symbol        - Show documentation for symbol
  clj-mcp.repl-tools/source-symbol     - Show source code for symbol
  clj-mcp.repl-tools/search-vars       - Search vars by name and docstring; returns scored data
  clj-mcp.repl-tools/outline           - Outline a namespace (arglists, line, flags); returns data
  clj-mcp.repl-tools/complete          - Find completions for prefix
  clj-mcp.repl-tools/res               - Value of an earlier eval, by its eval id
  clj-mcp.repl-tools/evals             - List running and kept evals
  clj-mcp.repl-tools/help              - Show this help message

Examples:
  (clj-mcp.repl-tools/list-ns)                     ; List all namespaces
  (clj-mcp.repl-tools/list-vars 'clojure.string)   ; List functions in clojure.string
  (clj-mcp.repl-tools/doc-symbol 'map)             ; Show documentation for map
  (clj-mcp.repl-tools/source-symbol 'map)          ; Show source code for map
  (take 5 (clj-mcp.repl-tools/search-vars \"str/join\")) ; \"ns-part/name-part\" scopes; \"some.ns/\" lists a ns
  (clj-mcp.repl-tools/outline 'clojure.string {:private? true :match \"re*\"}) ; options :private? :match :limit
  (clj-mcp.repl-tools/complete \"clojure.string/j\") ; Find completions for prefix")

(defmethod tool-system/tool-schema ::clojure-eval [_]
  {:type :object
   :properties {:code {:type :string
                       :description "The Clojure code to evaluate. Required unless eval_id is given."}
                :timeout_ms {:type :integer
                             :description "Optional time to wait for the result, in milliseconds (default 20000). On a Clojure JVM REPL the eval keeps running past it."}
                :eval_id {:type :integer
                          :description "Instead of code: the id of an eval that is still running, to wait for its result."}
                :cancel {:type :boolean
                         :description "With eval_id: interrupt that eval."}
                :port {:type :integer
                       :description "Optional nREPL port to evaluate on. If not specified, uses the default port. Useful for evaluating on different nREPL servers (e.g., ClojureScript via shadow-cljs)."}
                :socket {:type :string
                         :description "Optional path of an nREPL's Unix domain socket to evaluate on (an nREPL started with :socket, e.g. `zgh serve --nrepl-socket`), instead of a port. Not with `port`."}}
   :required []})

(defmethod tool-system/validate-inputs ::clojure-eval [{:keys [nrepl-client-atom]} inputs]
  (let [{:keys [code timeout_ms port socket eval_id cancel]} inputs]
    (when-not (or code eval_id)
      (throw (ex-info (str "Missing required parameter: code " (pr-str inputs))
                      {:inputs inputs})))
    (when (and code eval_id)
      (throw (ex-info (str "Pass code or eval_id, not both " (pr-str inputs))
                      {:inputs inputs})))
    (when (and eval_id (not (pos-int? eval_id)))
      (throw (ex-info (str "Error parameter must be positive integer: eval_id " (pr-str inputs))
                      {:inputs inputs})))
    (when (and cancel (not eval_id))
      (throw (ex-info (str "cancel needs eval_id " (pr-str inputs))
                      {:inputs inputs})))
    (when (and timeout_ms (not (number? timeout_ms)))
      (throw (ex-info (str "Error parameter must be number: timeout_ms " (pr-str inputs))
                      {:inputs inputs})))
    (when (and port (not (pos-int? port)))
      (throw (ex-info (str "Error parameter must be positive integer: port " (pr-str inputs))
                      {:inputs inputs})))
    (when (and socket (not (and (string? socket) (not (str/blank? socket)))))
      (throw (ex-info (str "Error parameter must be a socket path: socket " (pr-str inputs))
                      {:inputs inputs})))
    (when (and socket port)
      (throw (ex-info (str "Pass port or socket, not both " (pr-str inputs))
                      {:inputs inputs})))
    ;; Resolve effective port: provided, configured, or from .nrepl-port file.
    ;; nil makes execute-tool answer with discovery help instead of evaluating.
    (if socket
      inputs
      (let [service @nrepl-client-atom
            project-dir (config/get-nrepl-user-dir service)
            effective-port (or port
                               (:port service)
                               (nrepl/read-nrepl-port-file project-dir))]
        (assoc inputs :port effective-port)))))

(defmethod tool-system/execute-tool ::clojure-eval [{:keys [nrepl-client-atom timeout session-type deadline-grace-ms]}
                                                    {:keys [timeout_ms port socket eval_id] :as inputs}]
  ;; port is already resolved by validate-inputs; a socket needs none
  (let [base-client @nrepl-client-atom
        session-type (or session-type :default)
        where (if socket (str "socket " socket) (str "port " port))]
    (if (and (nil? socket) (nil? port) (nil? (:port base-client)))
      (discovery/no-nrepl-help base-client (config/get-nrepl-user-dir base-client))
      (deadline/call-with-deadline
       "clojure_eval"
       (deadline/deadline-ms (or timeout_ms timeout)
                             (or deadline-grace-ms deadline/default-grace-ms))
       (fn []
         (try
           (let [client (if socket
                          (nrepl/with-socket-initialized base-client socket)
                          (nrepl/with-port-initialized base-client port))
                 env-type (nrepl/get-port-env-type client)
                 show-shadow-msg? (config/get-shadow-cljs-repl-message base-client)
                 ;; Check CLJS mode for shadow-cljs (skip probe if message disabled)
                 cljs-mode? (when (and (= env-type :shadow) show-shadow-msg?)
                              (nrepl/shadow-cljs-mode? client session-type))
                 ;; Only a Clojure JVM holds the result registry, so only
                 ;; there are results kept and long evals left running
                 clj? (= env-type :clj)
                 inputs (cond-> inputs
                          (nil? timeout_ms) (assoc :timeout_ms timeout))
                 ;; Execute the eval
                 eval-result (cond
                               (and eval_id clj?)
                               (core/await-eval client inputs)

                               eval_id
                               {:outputs [[:err "eval_id works only on a Clojure JVM REPL: this REPL interrupts an eval at its timeout."]]
                                :error true}

                               :else
                               (core/evaluate-with-repair client (cond-> inputs
                                                                   session-type (assoc :session-type session-type)
                                                                   clj? (assoc :background? true))))]
             ;; Add context to result for formatting
             (assoc eval-result :context {:env-type env-type
                                          :shadow-cljs-mode? cljs-mode?
                                          :show-shadow-message? show-shadow-msg?
                                          :not-retained? (not clj?)}))
           (catch java.net.ConnectException e
             {:outputs [[:err (format "Failed to connect to nREPL server on %s: %s. Ensure an nREPL server is running there."
                                      where (.getMessage e))]]
              :error true
              :context nil})
           (catch java.net.SocketException e
             ;; a socket path nothing listens on throws SocketException, not
             ;; ConnectException: it never reached a server
             {:outputs [[:err (if (and socket (not (.exists (java.io.File. ^String socket))))
                                (format "Failed to connect to nREPL server on %s: no such socket file. Ensure an nREPL server is listening there."
                                        where)
                                (format "Connection error to nREPL server on %s: %s. The server may have disconnected."
                                        where (.getMessage e)))]]
              :error true
              :context nil})))))))

(defmethod tool-system/format-results ::clojure-eval [_ {:keys [outputs error repaired context eval-id value-kept running] :as _eval-result}]
  ;; The core implementation returns :outputs, :error, :repaired, and :context
  ;; Pass context to formatting for namespace/env-type display in dividers
  (let [result (core/partition-and-format-outputs outputs (cond-> context
                                                            ;; a truncated value points at `res`
                                                            ;; only when `res` returns that value
                                                            (and eval-id value-kept) (assoc :eval-id eval-id)))
        ;; a still-running result names its id itself
        id-line (when (and eval-id (not running)) (str ";; eval " eval-id))]
    {:result (cond
               (nil? id-line) result
               (empty? result) [id-line]
               :else (update result (dec (count result)) str "\n" id-line))
     :error error
     :repaired repaired}))

;; Backward compatibility function that returns the registration map
(defn eval-code
  ([nrepl-client-atom]
   (tool-system/registration-map (create-eval-tool nrepl-client-atom)))
  ([nrepl-client-atom config]
   (tool-system/registration-map (create-eval-tool nrepl-client-atom config))))