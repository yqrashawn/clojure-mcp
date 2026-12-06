(ns clojure-mcp.repl-helpers-test
  "Tests for the helpers loaded into the target JVM as clj-mcp.repl-tools.
   The helper file is loaded in-process, as nrepl/load-repl-helpers does remotely."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing use-fixtures]]))

(defn- load-helpers [f]
  (binding [*out* (java.io.StringWriter.)]
    (load-reader (io/reader (io/resource "clojure-mcp/repl_helpers.clj"))))
  (f))

(use-fixtures :once load-helpers)

;; Fixture namespaces, created at runtime so the names are unique to this test.
(create-ns 'rhtest.alpha)
(binding [*ns* (the-ns 'rhtest.alpha)]
  (refer-clojure)
  (eval '(do
           (defn frobnicate "Does the thing." [x] x)
           (defn helper "Mentions frobnicate only in its docstring." [] nil)
           (defn- hidden [a b] a)
           (defmacro mac "A macro." [& body] `(do ~@body))
           (def ^:dynamic *dyn* 1)
           (defmulti shape "Shape dispatch." :kind)
           (defmethod shape :circle [_] 1)
           (defmethod shape :square [_] 2)
           (defn zeta [] nil)))
  (eval '(defn zeta2 [] nil)))

(defn- call [sym & args]
  (let [out (java.io.StringWriter.)
        r (binding [*out* out] (apply (resolve (symbol "clj-mcp.repl-tools" (name sym))) args))]
    {:result r :out (str out)}))

(deftest search-ranking-test
  (let [{:keys [result]} (call 'search-vars "frobnicate")
        names (mapv :name result)]
    (testing "name hit ranks above docstring-only hit"
      (is (= 'rhtest.alpha/frobnicate (first names)))
      (is (< (.indexOf names 'rhtest.alpha/frobnicate)
             (.indexOf names 'rhtest.alpha/helper)))
      (is (> (:score (first result))
             (:score (first (filter #(= 'rhtest.alpha/helper (:name %)) result))))))
    (testing "entries are plain data with arglists and first docstring line"
      (is (= '([x]) (:arglists (first result))))
      (is (= "Does the thing." (:doc (first result))))
      (is (vector? result)))))

(deftest search-scoping-test
  (testing "ns-part/name-part restricts to matching namespaces"
    (let [{:keys [result]} (call 'search-vars "rhtest.alpha/frob")]
      (is (= 'rhtest.alpha/frobnicate (:name (first result))))
      (is (every? #(= "rhtest.alpha" (namespace (:name %))) result))))
  (testing "scope does not leak other namespaces"
    (let [{:keys [result]} (call 'search-vars "str/join")]
      (is (seq result))
      (is (every? #(string/includes? (namespace (:name %)) "str") result))
      (is (= 'clojure.string/join (:name (first result))))))
  (testing "trailing slash lists the whole namespace"
    (let [{:keys [result]} (call 'search-vars "rhtest.alpha/")]
      (is (= '#{rhtest.alpha/frobnicate rhtest.alpha/helper rhtest.alpha/mac
                rhtest.alpha/*dyn* rhtest.alpha/shape rhtest.alpha/zeta
                rhtest.alpha/zeta2}
             (set (map :name result)))))))

(deftest search-bound-notice-test
  (let [{:keys [result out]} (call 'search-vars "rhtest.alpha/" {:limit 2})]
    (is (= 2 (count result)))
    (is (= 5 (:omitted (meta result))))
    (is (= 7 (:total (meta result))))
    (is (string/includes? out "5 more not shown"))
    (is (string/includes? out "7 total")))
  (testing "no notice when everything fits"
    (is (= "" (:out (call 'search-vars "rhtest.alpha/" {:limit 100}))))))

(deftest outline-flags-test
  (let [{:keys [result]} (call 'outline 'rhtest.alpha {:private? true})
        by-name (into {} (map (juxt :name identity)) result)]
    (testing "private included only on request"
      (is (true? (:private (by-name 'hidden))))
      (is (not (contains? (into {} (map (juxt :name identity))
                                (:result (call 'outline 'rhtest.alpha)))
                          'hidden))))
    (testing "arglists and flags"
      (is (= '([a b]) (:arglists (by-name 'hidden))))
      (is (true? (:macro (by-name 'mac))))
      (is (true? (:dynamic (by-name '*dyn*))))
      (is (not (:macro (by-name 'frobnicate)))))
    (testing "multimethod dispatch values"
      (is (= [:circle :square] (:dispatches (by-name 'shape))))
      (is (nil? (:dispatches (by-name 'frobnicate)))))))

(deftest outline-match-and-bound-test
  (testing "match filters by name, with * wildcard"
    (is (= '[zeta zeta2] (mapv :name (:result (call 'outline 'rhtest.alpha {:match "zet*"})))))
    (is (= '[frobnicate] (mapv :name (:result (call 'outline 'rhtest.alpha {:match "FROB"}))))))
  (testing "limit prints how many were left out"
    (let [{:keys [result out]} (call 'outline 'rhtest.alpha {:limit 3})]
      (is (= 3 (count result)))
      (is (= 4 (:omitted (meta result))))
      (is (string/includes? out "4 more not shown"))))
  (testing "unknown namespace throws"
    (is (thrown? clojure.lang.ExceptionInfo (call 'outline 'no.such.ns)))))

(deftest outline-real-namespace-test
  (let [{:keys [result]} (call 'outline 'clojure.string {:match "join"})]
    (is (= '[join] (mapv :name result)))
    (is (pos? (:line (first result))))))

(deftest edge-cases-test
  (testing "a query of just / finds the division var instead of listing everything"
    (let [{:keys [result]} (call 'search-vars "/")]
      (is (= 'clojure.core// (:name (first result))))
      (is (< (count result) 51))))
  (testing "an explicit nil limit uses the default instead of throwing"
    (is (seq (:result (call 'search-vars "rhtest.alpha/" {:limit nil}))))
    (is (seq (:result (call 'outline 'rhtest.alpha {:limit nil}))))))
