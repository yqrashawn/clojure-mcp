;; REPL Helper Functions for Clojure MCP

(ns clj-mcp.repl-tools
  "Namespace containing helper functions for REPL-driven development"
  (:require [clojure.pprint :as pprint]
            [clojure.spec.alpha :as s]
            [clojure.string :as str]))

;; Namespace exploration
(defn list-ns
  "List all available namespaces, sorted alphabetically."
  []
  (let [namespaces (sort (map str (all-ns)))]
    (println "Available Namespaces:")
    (doseq [ns-name namespaces]
      (println (str "  " ns-name)))
    (println (str "\nTotal: " (count namespaces) " namespaces"))
    nil))

(defn list-vars
  "List all public vars in the given namespace with their arglists and docstrings.
   ns-name can be a symbol or string."
  [ns-nm]
  (let [ns-obj (if (symbol? ns-nm)
                 (find-ns ns-nm)
                 (find-ns (symbol ns-nm)))]
    (if ns-obj
      (let [vars (sort-by first (ns-publics ns-obj))]
        (println (str "Vars in " (ns-name ns-obj) ":"))
        (println (str "-------------------------------------------"))
        (doseq [[sym var] vars]
          (let [m (meta var)]
            (println (str (name sym)))
            (when-let [arglists (:arglists m)]
              (println (str "  " arglists)))
            (when-let [doc (:doc m)]
              (println (str "  " doc)))
            (println)))
        (println (str "Total: " (count vars) " vars")))
      (println (str "Error: Namespace not found: " ns-nm)))
    nil))

;; Symbol exploration
(defn doc-symbol
  "Show documentation for a symbol. Accepts symbol or string."
  [sym]
  (if-let [v (resolve (if (symbol? sym) sym (symbol sym)))]
    (let [m (meta v)]
      (println (str "-------------------------"))
      (println (str (:name m) " - " (or (:doc m) "No documentation")))
      (println (str "  Defined in: " (:ns m)))
      (when-let [arglists (:arglists m)]
        (println (str "  Arguments: " arglists)))
      (when-let [added (:added m)]
        (println (str "  Added in: " added)))
      (when-let [fn-spec (s/get-spec (symbol v))]
        (println "  Function Spec: " (with-out-str (pprint/pprint (s/describe fn-spec)))))
      (when-let [deprecated (:deprecated m)]
        (println (str "  DEPRECATED: " deprecated)))
      (println (str "-------------------------")))
    (println (str "Error: Symbol not found: " sym)))
  nil)

(defn doc-namespace
  "Show documentation for a namespace. Accepts symbol or string."
  [sym]
  (if-let [ns (find-ns (if (symbol? sym) sym (symbol sym)))]
    (let [m (meta ns)]
      (println (str "-------------------------"))
      (println (str (name sym) " - " (or (:doc m) "No documentation")))
      (println (str "-------------------------")))
    (println (str "Error: Namespace not found: " sym)))
  nil)

(defn source-symbol
  "Show source code for a var. Accepts symbol or string."
  [sym]
  (if-let [v (resolve (if (symbol? sym) sym (symbol sym)))]
    (if-let [source-fn (resolve 'clojure.repl/source-fn)]
      (println (source-fn (symbol v)))
      (println "Error: clojure.repl/source-fn not available"))
    (println (str "Error: Symbol not found: " sym)))
  nil)

(defn describe-spec
  "Show detailed information about a keyword/symbol/var `spec`."
  [spec]
  (if-let [spec-form (s/get-spec spec)]
    (do
      (println (str "-------------------------"))
      (println (str "Spec: " spec))
      (pprint/pprint (s/describe spec-form))
      (println (str "-------------------------")))
    (println (str "Error: Spec not found: " spec)))
  nil)

(def ^:private default-search-limit 50)
(def ^:private default-outline-limit 200)

(defn- glob->pattern
  "Case-insensitive pattern: text is literal except `*`, which matches any run."
  [s]
  (re-pattern (str "(?i)"
                   (str/join ".*" (map #(java.util.regex.Pattern/quote %)
                                       (str/split s #"\*" -1))))))

(defn- stem
  "Name without one conventional decoration: earmuffs, a leading `map->`, `->`
   or `-`, or a trailing `?`, `!` or `*`."
  [n]
  (let [n (cond
            (and (< 2 (count n)) (str/starts-with? n "*") (str/ends-with? n "*"))
            (subs n 1 (dec (count n)))
            (and (< 5 (count n)) (str/starts-with? n "map->")) (subs n 5)
            (and (< 2 (count n)) (str/starts-with? n "->")) (subs n 2)
            (and (< 1 (count n)) (str/starts-with? n "-")) (subs n 1)
            :else n)]
    (if (and (< 1 (count n)) (#{\? \! \*} (nth n (dec (count n)))))
      (subs n 0 (dec (count n)))
      n)))

(defn- first-doc-line [doc]
  (when doc (str/trim (first (str/split-lines (str/triml doc))))))

(defn- bounded
  "Takes at most `limit` of `xs` into a vector. When some are left out, says so
   on stdout and records :total and :omitted in the result's metadata."
  [xs limit]
  (let [total (count xs)
        shown (vec (take limit xs))
        omitted (- total (count shown))]
    (when (pos? omitted)
      (println (str "... " omitted " more not shown (" total " total, showing "
                    (count shown) "). Narrow the query or pass {:limit n}.")))
    (with-meta shown {:total total :omitted omitted})))

(defn- score-var
  "Score for var named `nm` with docstring `doc`; nil when neither matches.
   A name hit always outranks a docstring-only hit."
  [q-str pat nm doc]
  (let [lnm (str/lower-case nm)
        lq (str/lower-case q-str)]
    (cond
      (= lnm lq) 100
      (= (str/lower-case (stem nm)) lq) 90
      (and (not (str/includes? q-str "*")) (str/starts-with? lnm lq)) 70
      (re-find pat nm) 50
      (and doc (re-find pat doc)) 10)))

(defn search-vars
  "Search public vars of all loaded namespaces by name and docstring.
   Returns a vector of maps {:name 'ns/var :arglists .. :doc <first line> :score n},
   best hits first (name hits outrank docstring-only hits), so it can be
   `take`n or `filter`ed.

   Query is spelled like Clojure names; `*` is a wildcard, case-insensitive:
     \"join\"        vars whose name or docstring match
     \"str/join\"    only in namespaces matching \"str\" (substring), vars matching \"join\"
     \"some.ns/\"    every var of namespaces matching \"some.ns\"
   A regex query is matched against the fully qualified name.

   At most :limit results (default 50) are returned; when more matched, the
   count left out is printed and kept in the result's metadata (:total, :omitted)."
  ([query] (search-vars query nil))
  ([query {:keys [limit] :or {limit default-search-limit}}]
   (let [regex? (instance? java.util.regex.Pattern query)
         q (str query)
         slash (when-not (or regex? (= q "/")) (str/index-of q "/"))
         ns-pat (when (and slash (pos? slash)) (glob->pattern (subs q 0 slash)))
         name-q (if slash (subs q (inc slash)) q)
         list-all? (and slash (str/blank? name-q))
         name-pat (when-not (or regex? list-all?) (glob->pattern name-q))
         results
         (for [ns-obj (all-ns)
               :let [ns-str (str (ns-name ns-obj))]
               :when (or (not ns-pat) (re-find ns-pat ns-str))
               [sym v] (ns-publics ns-obj)
               :let [m (meta v)
                     nm (name sym)
                     qualified (str ns-str "/" nm)
                     score (cond
                             regex? (when (re-find query qualified) 50)
                             list-all? 0
                             :else (score-var name-q name-pat nm (:doc m)))]
               :when score]
           (cond-> {:name (symbol ns-str nm) :score score}
             (:arglists m) (assoc :arglists (:arglists m))
             (:doc m) (assoc :doc (first-doc-line (:doc m)))))]
     (bounded (sort-by (juxt (comp - :score) (comp str :name)) results)
              (or limit default-search-limit)))))

(defn- dispatch-values [v]
  (when (bound? v)
    (let [x @v]
      (when (instance? clojure.lang.MultiFn x)
        (vec (sort-by str (keys (methods x))))))))

(defn outline
  "Outline of one namespace (symbol, string or Namespace): a vector of maps in
   source order, one per var: {:name :arglists :line :private :macro :dynamic
   :dispatches}. Flags appear only when true; :dispatches lists a multimethod's
   dispatch values.

   Options map:
     :private? include private vars (default false)
     :match    only vars whose name matches (string, `*` wildcard, case-insensitive)
     :limit    at most this many vars (default 200); the number left out is
               printed and kept in the result's metadata (:total, :omitted)"
  ([ns-nm] (outline ns-nm nil))
  ([ns-nm {:keys [private? match limit] :or {limit default-outline-limit}}]
   (let [ns-obj (cond
                  (instance? clojure.lang.Namespace ns-nm) ns-nm
                  :else (or (find-ns (symbol ns-nm))
                            (throw (ex-info (str "Namespace not found: " ns-nm)
                                            {:namespace ns-nm}))))
         pat (when match (glob->pattern (str match)))
         vars (for [[_ v] (if private? (ns-interns ns-obj) (ns-publics ns-obj))
                    :let [m (meta v)]
                    :when (and (= ns-obj (:ns m))
                               (or (not pat) (re-find pat (str (:name m)))))]
                (let [dv (dispatch-values v)]
                  (cond-> {:name (:name m)}
                    (:arglists m) (assoc :arglists (:arglists m))
                    (:line m) (assoc :line (:line m))
                    (:private m) (assoc :private true)
                    (:macro m) (assoc :macro true)
                    (:dynamic m) (assoc :dynamic true)
                    dv (assoc :dispatches dv))))]
     (bounded (sort-by (juxt #(or (:line %) Long/MAX_VALUE) (comp str :name)) vars)
              (or limit default-outline-limit)))))

(defn complete
  "Find symbol completions for the given prefix.
   Works with namespaced symbols, unqualified symbols, and namespace prefixes."
  [prefix]
  (let [all-ns-strs (map str (all-ns))
        exact-ns (first (filter #(= prefix %) all-ns-strs))
        has-ns (str/includes? prefix "/")
        matches
        (cond
          ;; Exact namespace match - return all vars in that namespace
          exact-ns
          (map #(str exact-ns "/" %)
            (map name (keys (ns-publics (find-ns (symbol exact-ns))))))

          ;; Namespace prefix - return matching namespaces
          (and (not has-ns) (some #(.startsWith ^String % prefix) all-ns-strs))
          (filter #(.startsWith ^String % prefix) all-ns-strs)

          ;; Namespaced symbol - return matching symbols
          has-ns
          (let [ns-part (subs prefix 0 (str/index-of prefix "/"))
                sym-part (subs prefix (inc (str/index-of prefix "/")))
                ns-obj (find-ns (symbol ns-part))]
            (if ns-obj
              (let [ns-symbols (keys (ns-publics ns-obj))
                    matching-symbols (filter #(.startsWith ^String (name %) sym-part) ns-symbols)]
                (map #(str ns-part "/" (name %)) matching-symbols))
              []))

          ;; Unqualified symbol - return matching symbols from all namespaces
          :else
          (sort (distinct (mapcat (fn [ns]
                                    (let [matching-symbols (filter #(.startsWith ^String (name %) prefix)
                                                             (keys (ns-publics ns)))]
                                      (map name matching-symbols)))
                            (all-ns)))))]
    (println (str "Completions for '" prefix "':"))
    (doseq [m (sort matches)]
      (println (str "  " m)))
    (println (str "\nTotal: " (count matches) " matches"))
    nil))

;; Eval results kept by id
;;
;; clojure_eval keeps each eval's last value here under the id its result
;; shows, so a large value can be filtered with (res id) without re-running
;; the eval. defonce: this file is loaded again by every MCP server that
;; connects, and the kept results must survive that.
(defonce ^:private eval-registry
  (atom {:next-id 1 :tick 0 :entries (sorted-map)}))

(def ^:private retained-limit
  "How many settled evals are kept; the least recently used go first."
  20)

(defn- evict-settled
  "Drops the least recently used settled entries over retained-limit.
   Running evals are never dropped."
  [{:keys [entries] :as registry}]
  (let [settled (remove #(= :running (:status %)) (vals entries))
        excess (- (count settled) retained-limit)]
    (if (pos? excess)
      (assoc registry :entries
             (apply dissoc entries (map :id (take excess (sort-by :touched settled)))))
      registry)))

(defn -begin!
  "Used by clojure_eval: registers an eval that has run for `ms` and still
   runs, and returns its id."
  [code ms]
  (let [registry (swap! eval-registry
                        (fn [{:keys [next-id] :as registry}]
                          (-> registry
                              (assoc :next-id (inc next-id) :begun next-id)
                              (assoc-in [:entries next-id]
                                        {:id next-id
                                         :status :running
                                         :code code
                                         :started (- (System/currentTimeMillis) ms)}))))]
    (:begun registry)))

(defn -settle!
  "Used by clojure_eval: records how eval `id` ended (status :done, :error or
   :cancelled) and its value, under a new id when `id` is nil; `ms` is how
   long it ran. Prints `eval-id:<id>` and returns nil."
  [id status value code ms]
  (let [now (System/currentTimeMillis)
        registry (swap! eval-registry
                        (fn [{:keys [next-id tick] :as registry}]
                          (let [id (or id next-id)]
                            (-> registry
                                (assoc :next-id (max next-id (inc id))
                                       :tick (inc tick)
                                       :settled id)
                                (update-in [:entries id]
                                           #(merge {:code code :started (- now ms)}
                                                   %
                                                   {:id id
                                                    :status status
                                                    :value value
                                                    :ended now
                                                    :touched tick}))
                                evict-settled))))]
    (print (str "eval-id:" (:settled registry)))
    nil))

(defn res
  "The value eval `id` returned, without running it again. For an eval that
   threw, the exception it threw. Throws when the eval is still running, was
   cancelled, or was evicted (only the most recently used settled results
   are kept)."
  [id]
  (let [registry (swap! eval-registry
                        (fn [{:keys [tick entries] :as registry}]
                          (if (contains? entries id)
                            (-> registry
                                (assoc :tick (inc tick))
                                (assoc-in [:entries id :touched] tick))
                            registry)))
        {:keys [status value] :as entry} (get-in registry [:entries id])
        fail (fn [msg] (throw (ex-info msg {:eval-id id :status (or status :unknown)})))]
    (cond
      (and (nil? entry) (integer? id) (< 0 id (:next-id registry)))
      (throw (ex-info (str "eval " id " was evicted: only the " retained-limit
                           " most recently used settled results are kept. Run it again.")
                      {:eval-id id :status :evicted}))
      (nil? entry) (fail (str "No eval " (pr-str id) "."))
      (= :running status) (fail (str "eval " id " is still running."))
      (= :cancelled status) (fail (str "eval " id " was cancelled: it has no value."))
      :else value)))

(defn evals
  "The evals that are running or whose result is kept, oldest first:
   [{:id :status :ms :code}], :ms being how long it ran or has run."
  []
  (let [now (System/currentTimeMillis)]
    (mapv (fn [{:keys [id status code started ended]}]
            {:id id
             :status status
             :ms (- (or ended now) started)
             :code code})
          (vals (:entries @eval-registry)))))

(defn help
  "Show help for REPL helper functions."
  []
  (println "REPL Helper Functions:")
  (println "  clj-mcp.repl-tools/list-ns           - List all available namespaces")
  (println "  clj-mcp.repl-tools/list-vars         - List all vars in namespace")
  (println "  clj-mcp.repl-tools/doc-symbol        - Show documentation for symbol")
  (println "  clj-mcp.repl-tools/doc-namespace     - Show documentation for a namespace")
  (println "  clj-mcp.repl-tools/source-symbol     - Show source code for symbol")
  (println "  clj-mcp.repl-tools/describe-spec     - Show detailed information about spec")
  (println "  clj-mcp.repl-tools/search-vars       - Search vars by name and docstring (returns data)")
  (println "  clj-mcp.repl-tools/outline           - Outline a namespace (returns data)")
  (println "  clj-mcp.repl-tools/complete          - Find completions for prefix")
  (println "  clj-mcp.repl-tools/res               - Value of an earlier eval, by its eval id")
  (println "  clj-mcp.repl-tools/evals             - List running and kept evals")
  (println "  clj-mcp.repl-tools/help              - Show this help message")
  (println)
  (println "Usage Examples:")
  (println "  (clj-mcp.repl-tools/list-ns)                     ; List all namespaces")
  (println "  (clj-mcp.repl-tools/list-vars 'clojure.string)   ; List functions in clojure.string")
  (println "  (clj-mcp.repl-tools/doc-symbol 'map)             ; Show documentation for map")
  (println "  (clj-mcp.repl-tools/doc-namespace 'clojure.repl) ; Show documentation for a namespace")
  (println "  (clj-mcp.repl-tools/source-symbol 'map)          ; Show source code for map")
  (println "  (clj-mcp.repl-tools/describe-spec :my/spec)      ; Show detailed information about a clojure spec")
  (println "  (clj-mcp.repl-tools/search-vars \"str/join\")    ; Scored search; \"some.ns/\" lists a namespace")
  (println "  (clj-mcp.repl-tools/outline 'clojure.string {:private? true :match \"re*\"})")
  (println "  (clj-mcp.repl-tools/complete \"clojure.string/j\") ; Find completions for prefix")
  (println)
  (println "For convenience, you can require the namespace with an alias:")
  (println "  (require '[clj-mcp.repl-tools :as rt])")
  (println "  (rt/list-ns)")
  (println)
  (println "To import all functions into the current namespace:")
  (println "  (use 'clj-mcp.repl-tools)"))

;; Print loading message
(println "REPL tools loaded in namespace clj-mcp.repl-tools")
(println "Type (clj-mcp.repl-tools/help) for more information")
