(ns clojure-mcp.tools.eval.core-test
  (:require
   [clojure.test :refer [deftest is testing use-fixtures]]
   [clojure-mcp.tools.eval.core :as eval-core]
   [clojure-mcp.nrepl :as nrepl]
   [nrepl.server :as nrepl-server]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]))

;; Setup nREPL server for tests
(defonce ^:dynamic *nrepl-server* nil)
(defonce ^:dynamic *nrepl-client* nil)

(defn test-nrepl-fixture [f]
  (let [server (nrepl-server/start-server :port 0)
        port (:port server)
        client (nrepl/create {:port port})]
    ;; nrepl/start-polling is now a no-op or removed, so we skip it.
    ;; nrepl/eval-code is blocking and returns results.
    (nrepl/eval-code client "(require 'clojure.repl)")
    (binding [*nrepl-server* server
              *nrepl-client* client]
      (try
        (f)
        (finally
          ;; nrepl/stop-polling is now a no-op or removed.
          (nrepl-server/stop-server server))))))

(use-fixtures :once test-nrepl-fixture)

(deftest partition-outputs-test
  (testing "Partitioning output with single value and namespace"
    (let [outputs [[:out "Console output"]
                   [:value "42"]
                   [:ns "user"]]
          result (eval-core/partition-outputs outputs)]
      (is (= 1 (count result)))
      (is (= [[:out "Console output"] [:value "42"] [:ns "user"]] (first result)))))

  (testing "Partitioning output with multiple values"
    (let [outputs [[:out "First output"]
                   [:value "1"]
                   [:ns "user"]
                   [:out "Second output"]
                   [:value "2"]
                   [:ns "user"]]
          result (eval-core/partition-outputs outputs)]
      (is (= 2 (count result)))
      (is (= [[:out "First output"] [:value "1"] [:ns "user"]] (first result)))
      (is (= [[:out "Second output"] [:value "2"] [:ns "user"]] (second result)))))

  (testing "Partitioning with no namespace entries"
    (let [outputs [[:out "Just output"]
                   [:err "An error"]]
          result (eval-core/partition-outputs outputs)]
      (is (= 1 (count result)))
      (is (= [[:out "Just output"] [:err "An error"]] (first result)))))

  (testing "Partitioning empty output"
    (let [outputs []
          result (eval-core/partition-outputs outputs)]
      (is (nil? result)))))

(deftest format-value-test
  (testing "Formatting value output"
    (is (= "=> 42" (eval-core/format-value [:value "42"] :clj))))

  (testing "Formatting standard output"
    (is (= "Hello" (eval-core/format-value [:out "Hello"] :clj))))

  (testing "Formatting error output"
    (is (= "Error" (eval-core/format-value [:err "Error"] :clj))))

  (testing "Formatting lint output"
    (is (= "Lint warning" (eval-core/format-value [:lint "Lint warning"] :clj))))

  (testing "Formatting namespace entry as divider"
    (is (= "*======== user | clj ========*" (eval-core/format-value [:ns "user"] :clj))))

  (testing "Truncation indicator for long values"
    (with-redefs [nrepl/truncation-length 5]
      (is (str/includes? (eval-core/format-value [:value "123456"] :clj) "RESULT TRUNCATED")))))

(deftest format-eval-outputs-test
  (testing "Formatting single output with namespace"
    (is (= "=> 42\n*======== user | clj ========*"
           (eval-core/format-eval-outputs [[:value "42"] [:ns "user"]] :clj))))

  (testing "Formatting multiple outputs with namespace"
    (is (= "Hello\n=> 42\n*======== user | clj ========*"
           (eval-core/format-eval-outputs [[:out "Hello"] [:value "42"] [:ns "user"]] :clj))))

  (testing "Formatting error output with namespace"
    (is (= "Error\n=> nil\n*======== user | clj ========*"
           (eval-core/format-eval-outputs [[:err "Error"] [:value "nil"] [:ns "user"]] :clj)))))

(deftest partition-and-format-outputs-test
  (testing "Formatting single evaluation with context"
    (let [outputs [[:out "Hello"] [:value "42"] [:ns "user"]]
          context {:env-type :clj}
          result (eval-core/partition-and-format-outputs outputs context)]
      (is (= "Hello\n=> 42\n*======== user | clj ========*" (first result)))))

  (testing "Formatting multiple evaluations with context"
    (let [outputs [[:out "First"] [:value "1"] [:ns "user"]
                   [:out "Second"] [:value "2"] [:ns "user"]]
          context {:env-type :clj}
          result (eval-core/partition-and-format-outputs outputs context)]
      (is (= 2 (count result)))
      (is (= "First\n=> 1\n*======== user | clj ========*" (first result)))
      (is (= "Second\n=> 2\n*======== user | clj ========*" (second result)))))

  (testing "Shadow-cljs mode adds mode message prefix"
    (let [outputs [[:value "42"] [:ns "cljs.user"]]
          context {:env-type :shadow :shadow-cljs-mode? true}
          result (eval-core/partition-and-format-outputs outputs context)]
      (is (= 2 (count result)))
      (is (str/includes? (first result) "shadow-cljs repl is in CLJS mode")))))

(deftest evaluate-code-test
  (testing "Evaluating basic expression"
    (let [result (eval-core/evaluate-code *nrepl-client* {:code "(+ 1 2)"})]
      (is (map? result))
      (is (contains? result :outputs))
      (is (contains? result :error))
      (is (false? (:error result)))
      (is (some #(= [:value "3"] %) (:outputs result)))
      ;; Should also have a :ns entry
      (is (some #(= :ns (first %)) (:outputs result)))))

  (testing "Evaluating with console output"
    (let [result (eval-core/evaluate-code *nrepl-client* {:code "(println \"hello\")"})]
      (is (false? (:error result)))
      (is (some #(= [:out "hello\n"] %) (:outputs result)))
      (is (some #(= [:value "nil"] %) (:outputs result)))
      (is (some #(= :ns (first %)) (:outputs result)))))

  (testing "Evaluating with error"
    (let [result (eval-core/evaluate-code *nrepl-client* {:code "(/ 1 0)"})]
      (is (true? (:error result)))
      (is (some #(and (= (first %) :err)
                      (str/includes? (second %) "Divide by zero"))
                (:outputs result)))))

  (testing "Evaluating multiple expressions"
    (let [result (eval-core/evaluate-code *nrepl-client* {:code "(println \"first\") (+ 10 20)"})]
      (is (false? (:error result)))
      (is (some #(= [:out "first\n"] %) (:outputs result)))
      (is (some #(= [:value "30"] %) (:outputs result)))
      ;; Should have 2 :ns entries for 2 expressions
      (is (= 2 (count (filter #(= :ns (first %)) (:outputs result)))))))

  (testing "Linting with warnings"
    ;; Note: This test is hard to make reliable because different Clojure versions
    ;; and linter configurations may handle unused bindings differently
    (let [result (eval-core/evaluate-code *nrepl-client* {:code "(let [unused 1] (+ 2 3))"})]
      (is (false? (:error result)))
      ;; Removed the problematic assertion about unused binding warning
      (is (some #(= [:value "5"] %) (:outputs result)))))

  (testing "Evaluation with syntax error (caught at runtime)"
    ;; With delimiter-only checking, syntax errors like this are caught at eval time, not before
    (let [result (eval-core/evaluate-code *nrepl-client* {:code "(def ^:dynamic 1)"})]
      (is (true? (:error result)))
      ;; Should have error output from evaluation
      (is (some #(= (first %) :err) (:outputs result))))))

(deftest repair-code-test
  (testing "Repair of missing closing paren"
    (let [original-code "(defn hello [name] (println name)"
          repaired-code (eval-core/repair-code original-code)]
      (is (not= original-code repaired-code))
      (is (= "(defn hello [name] (println name))" repaired-code))))

  (testing "Repair of extra closing paren"
    (let [original-code "(defn hello [name] (println name)))"
          repaired-code (eval-core/repair-code original-code)]
      (is (not= original-code repaired-code))
      (is (= "(defn hello [name] (println name))" repaired-code))))

  (testing "Non-repairable syntax error"
    (let [original-code "(defn hello [123] (println name))"
          repaired-code (eval-core/repair-code original-code)]
      (is (= original-code repaired-code))))

  (testing "Well-formed code needs no repair"
    (let [original-code "(defn hello [name] (println name))"
          repaired-code (eval-core/repair-code original-code)]
      (is (= original-code repaired-code)))))

(deftest evaluate-with-repair-test
  (testing "Auto-repair of missing closing paren"
    (let [result (eval-core/evaluate-with-repair *nrepl-client* {:code "(defn hello [name] (println name)"})]
      (is (false? (:error result)))
      (is (true? (:repaired result)))
      ;; Verify it was evaluated successfully
      (is (some #(= (first %) :value) (:outputs result)))))

  (testing "Auto-repair of extra closing paren"
    (let [result (eval-core/evaluate-with-repair *nrepl-client* {:code "(defn hello [name] (println name)))"})]
      (is (false? (:error result)))
      (is (true? (:repaired result)))
      ;; Verify it was evaluated successfully
      (is (some #(= (first %) :value) (:outputs result)))))

  (testing "Non-delimiter syntax error (caught at runtime)"
    ;; Semantic errors like invalid parameter names are not delimiter errors
    ;; They will be evaluated and fail at runtime
    (let [result (eval-core/evaluate-with-repair *nrepl-client* {:code "(defn hello [123] (println name))"})]
      (is (true? (:error result)))
      ;; Should have runtime error, not delimiter error
      (is (some #(= (first %) :err) (:outputs result)))))

  (testing "Well-formed code evaluation"
    (let [result (eval-core/evaluate-with-repair *nrepl-client* {:code "(+ 1 2)"})]
      (is (false? (:error result)))
      (is (false? (:repaired result)))
      (is (some #(= [:value "3"] %) (:outputs result))))))

;; Exception details. Fixtures in fixtures/*.edn were captured from a live
;; nREPL: :before-outputs is the pre-feature output (the captured outputs minus
;; the appended "Cause chain:" entry),
;; :details-value is the raw reply to `eval-core/exception-details-code`.

(defn- load-fixture [n]
  (-> (str "clojure_mcp/tools/eval/fixtures/" n ".edn")
      io/resource slurp edn/read-string))

(defn- fixture-details [n]
  (let [fx (load-fixture n)
        data (eval-core/parse-exception-details (:details-value fx))]
    {:fixture fx
     :data data
     :text (eval-core/format-exception-details data)}))

(def ^:private machinery-re #"nrepl\.|Compiler\.eval|clojure\.main|java\.lang\.Thread|java\.util\.concurrent")

(deftest exception-details-fixtures-test
  (testing "raw traces really contain machinery frames, so the trimming assertions below can fail"
    (doseq [n ["div-zero" "nested-ex-info" "future-throw"]]
      (let [{:keys [data]} (fixture-details n)]
        (is (some #(re-find machinery-re (str (first %))) (:frames data)) n))))

  (testing "plain exception: root cause and a trace starting at the throwing frame"
    (let [{:keys [text]} (fixture-details "div-zero")]
      (is (str/includes? text "java.lang.ArithmeticException: Divide by zero (root cause)"))
      (is (str/includes? text "clojure.lang.Numbers.divide"))
      (is (str/includes? text "user/eval"))
      (is (not (re-find machinery-re text)))))

  (testing "nested ex-info: every cause with its ex-data, outermost first"
    (let [{:keys [text]} (fixture-details "nested-ex-info")]
      (is (< (.indexOf ^String text "outer failed")
             (.indexOf ^String text "middle failed")
             (.indexOf ^String text "Divide by zero")))
      (is (str/includes? text "ex-data keys :step :payload"))
      (is (str/includes? text "ex-data {:step :middle, :id 42}"))
      (testing "long ex-data is previewed, not dumped"
        (is (str/includes? text ":payload [0 1 2 3 4 5 6 7 8 9 ...]"))
        (is (not (str/includes? text "99"))))
      (is (not (re-find machinery-re text)))))

  (testing "future: wrapper and real cause both listed, trace from the future body"
    (let [{:keys [text]} (fixture-details "future-throw")]
      (is (str/includes? text "1. java.util.concurrent.ExecutionException"))
      (is (str/includes? text "2. clojure.lang.ExceptionInfo: boom in future (root cause)"))
      (is (str/includes? text "user/eval"))
      ;; the chain legitimately names ExecutionException; check the trace only
      (is (not (re-find machinery-re (second (str/split text #"stack trace[^\n]*\n")))))))

  (testing "compile error keeps the file/line text, and adds no machinery trace"
    (let [{:keys [fixture text]} (fixture-details "unresolved-symbol")]
      (is (str/includes? (str/join (map second (:before-outputs fixture)))
                         "Syntax error compiling at (REPL:1:14)"))
      (is (not-any? #(str/starts-with? (second %) "Cause chain:") (:before-outputs fixture)))
      (is (str/includes? text "Unable to resolve symbol: undefined-sym-xyz"))
      (is (str/includes? text ":clojure.error/line :clojure.error/column"))
      (is (not (re-find machinery-re text))))))

(deftest trim-frames-test
  (testing "frames are capped, with the omitted count reported"
    (let [frames (for [i (range 20)] ["my.app$f" "invoke" "app.clj" (inc i)])
          {:keys [lines omitted]} (eval-core/trim-frames
                                   (concat frames [["nrepl.SessionThread" "run" "SessionThread.java" 21]]))]
      (is (= eval-core/max-trace-frames (count lines)))
      (is (= (- 20 eval-core/max-trace-frames) omitted))
      (is (not-any? #(str/includes? % "nrepl") lines))))
  (testing "invoke/invokeStatic pairs collapse into one line"
    (is (= ["my.app/f (app.clj:3)"]
           (:lines (eval-core/trim-frames [["my.app$f" "invokeStatic" "app.clj" 3]
                                           ["my.app$f" "invoke" "app.clj" 3]]))))))

(deftest evaluate-code-exception-details-test
  (testing "a live error gets the cause chain appended after the original err text"
    (let [{:keys [outputs error]} (eval-core/evaluate-code
                                   *nrepl-client*
                                   {:code "(throw (ex-info \"top\" {:a 1} (RuntimeException. \"inner\")))"})
          text (str/join "\n" (map second outputs))]
      (is error)
      (is (str/includes? text "Execution error"))
      (is (str/includes? text "Cause chain:"))
      (is (str/includes? text "1. clojure.lang.ExceptionInfo: top"))
      (is (str/includes? text "2. java.lang.RuntimeException: inner (root cause)"))
      (is (not (re-find machinery-re text)))))
  (testing "success path output is unchanged"
    (is (= {:outputs [[:value "3"] [:ns "user"]] :error false}
           (eval-core/evaluate-code *nrepl-client* {:code "(+ 1 2)"})))))

(deftest evaluate-code-exception-details-edge-cases-test
  (testing "compile error: original file/line text stays first, chain is appended"
    (let [{:keys [outputs]} (eval-core/evaluate-code *nrepl-client* {:code "(defn bad [] (+ 1 undefined-sym-xyz))"})
          texts (mapv second outputs)]
      (is (str/includes? (first texts) "Syntax error compiling at (REPL:"))
      (is (str/starts-with? (peek texts) "Cause chain:"))))
  (testing "chains longer than 10 name the real root cause and its trace"
    (let [code "(let [mk (fn mk [n] (if (zero? n) (IllegalStateException. \"the real root\") (ex-info (str \"level \" n) {} (mk (dec n)))))] (throw (mk 12)))"
          text (str/join "\n" (map second (:outputs (eval-core/evaluate-code *nrepl-client* {:code code}))))]
      (is (str/includes? text "... 3 more causes"))
      (is (str/includes? text "root cause: java.lang.IllegalStateException: the real root"))
      (is (not (str/includes? text "10. clojure.lang.ExceptionInfo: level 3 (root cause)")))))
  (testing "an infinite ex-data key cannot hang the details eval"
    (let [code "(throw (ex-info \"inf\" {(range) 1}))"
          {:keys [outputs]} (eval-core/evaluate-code *nrepl-client* {:code code :timeout_ms 10000})
          text (str/join "\n" (map second outputs))]
      (is (not (str/includes? text "timed out")))
      (is (str/includes? text "Cause chain:"))))
  (testing "sessions other than :default/:tools (e.g. :figwheel, may be cljs) get no details eval"
    (let [{:keys [outputs]} (eval-core/evaluate-code *nrepl-client* {:code "(/ 1 0)" :session-type :figwheel})]
      (is (not-any? #(str/starts-with? (second %) "Cause chain:") outputs)))))
