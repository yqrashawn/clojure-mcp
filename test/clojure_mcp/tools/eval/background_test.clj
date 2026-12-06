(ns clojure-mcp.tools.eval.background-test
  "An eval that outlasts its timeout is left running and read later by id,
   and every eval's value is kept in the target JVM for `res`."
  (:require
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [clojure-mcp.nrepl :as nrepl]
   [clojure-mcp.tool-system :as tool-system]
   [clojure-mcp.tools.eval.core :as eval-core]
   [clojure-mcp.tools.eval.tool :as eval-tool]
   [nrepl.core :as nrepl-core]
   [nrepl.server :as nrepl-server]))

(def ^:dynamic *client* nil)

(use-fixtures :once
  (fn [f]
    (let [server (nrepl-server/start-server :port 0)]
      (try
        ;; initializing the port loads clj-mcp.repl-tools, which holds the registry
        (binding [*client* (nrepl/with-port-initialized (nrepl/create {:port (:port server)})
                             (:port server))]
          (f))
        (finally
          (nrepl-server/stop-server server))))))

(defn- bg-eval [code timeout-ms]
  (eval-core/evaluate-code *client* {:code code :timeout_ms timeout-ms :background? true}))

(defn- value-of [result]
  (some (fn [[k v]] (when (= :value k) v)) (:outputs result)))

(defn- text-of [result]
  (string/join "\n" (map second (:outputs result))))

(defn- live-sessions []
  (with-open [conn (nrepl-core/connect :port (:port *client*))]
    (-> (nrepl-core/client conn 5000)
        (nrepl-core/message {:op "ls-sessions"})
        nrepl-core/combine-responses
        :sessions
        set)))

(defn- wait-until [pred]
  (loop [n 100]
    (cond (pred) true
          (zero? n) false
          :else (do (Thread/sleep 50) (recur (dec n))))))

(deftest an-eval-that-outlasts-its-timeout-keeps-running-and-is-read-by-id
  (let [started (bg-eval "(do (println \"working\") (Thread/sleep 1500) :slow-done)" 200)
        id (:eval-id started)]
    (testing "the call returns at the timeout with an id, not an error"
      (is (true? (:running started)))
      (is (false? (:error started)))
      (is (pos-int? id))
      (is (string/includes? (text-of started) (str "eval " id " still running")))
      (is (string/includes? (text-of started) (str "eval_id " id))
          "the result says how to read it"))
    (testing "the registry in the JVM lists it as running, with how long it has run"
      (let [[listed] (->> (read-string (value-of (bg-eval "(clj-mcp.repl-tools/evals)" 5000)))
                          (filter #(= id (:id %))))]
        (is (= :running (:status listed)))
        (is (<= 200 (:ms listed)) "counted from the eval's start, not from the timeout")))
    (testing "reading the id waits for the value and the output: it was not interrupted"
      (let [done (eval-core/await-eval *client* {:eval_id id :timeout_ms 10000})]
        (is (= ":slow-done" (value-of done)))
        (is (false? (:error done)))
        (is (not (:running done)))
        (is (= id (:eval-id done)))
        (is (some #{[:out "working\n"]} (:outputs done)))))
    (testing "the value is kept under the same id"
      (is (= ":slow-done" (value-of (bg-eval (str "(clj-mcp.repl-tools/res " id ")") 5000)))))
    (testing "reading it again gives the same result"
      (is (= ":slow-done"
             (value-of (eval-core/await-eval *client* {:eval_id id :timeout_ms 1000})))))))

(deftest reading-a-running-eval-before-it-ends-says-it-still-runs
  (let [id (:eval-id (bg-eval "(do (Thread/sleep 1500) :later)" 100))
        early (eval-core/await-eval *client* {:eval_id id :timeout_ms 100})]
    (is (true? (:running early)))
    (is (nil? (value-of early)))
    (is (= ":later" (value-of (eval-core/await-eval *client* {:eval_id id :timeout_ms 10000}))))))

(deftest a-second-eval-is-not-blocked-by-the-running-one
  (let [first-eval (bg-eval "(do (Thread/sleep 3000) :first)" 100)
        t0 (System/currentTimeMillis)
        second-eval (bg-eval "(+ 1 2)" 2000)
        elapsed (- (System/currentTimeMillis) t0)]
    (is (true? (:running first-eval)))
    (is (= "3" (value-of second-eval)))
    (is (not (:running second-eval)))
    (is (< elapsed 1500) "it ran in another session instead of queueing behind the first")
    (is (true? (:running (eval-core/await-eval *client* {:eval_id (:eval-id first-eval) :timeout_ms 1})))
        "and the first was still running then")
    (is (= ":first" (value-of (eval-core/await-eval *client* {:eval_id (:eval-id first-eval)
                                                             :timeout_ms 10000}))))))

(deftest the-next-eval-keeps-the-namespace-of-the-session-it-left
  (bg-eval "(ns clojure-mcp.bg-test-ns)" 5000)
  (try
    (let [id (:eval-id (bg-eval "(do (Thread/sleep 800) :x)" 100))
          next-eval (bg-eval "(str *ns*)" 5000)]
      (is (= "\"clojure-mcp.bg-test-ns\"" (value-of next-eval))
          "the new session starts in the namespace the busy one was in")
      (eval-core/await-eval *client* {:eval_id id :timeout_ms 10000}))
    (finally
      (bg-eval "(in-ns 'user)" 5000))))

(deftest a-finished-background-eval-does-not-move-later-evals-to-its-namespace
  ;; A ran in `user`; the namespace was changed while it ran. When A ends, its
  ;; replies still say `user`, and the session the next long eval hands over
  ;; must not be put there.
  (try
    (let [a (:eval-id (bg-eval "(do (Thread/sleep 600) :a)" 100))]
      (bg-eval "(ns clojure-mcp.bg-test-later-ns)" 5000)
      (is (= ":a" (value-of (eval-core/await-eval *client* {:eval_id a :timeout_ms 10000}))))
      (let [b (:eval-id (bg-eval "(do (Thread/sleep 600) :b)" 100))]
        (is (= "\"clojure-mcp.bg-test-later-ns\"" (value-of (bg-eval "(str *ns*)" 5000))))
        (eval-core/await-eval *client* {:eval_id b :timeout_ms 10000})))
    (finally
      (bg-eval "(in-ns 'user)" 5000))))

(deftest an-eval-that-cannot-be-registered-is-interrupted-at-once
  (with-redefs [eval-core/begin-eval! (constantly nil)]
    (let [t0 (System/currentTimeMillis)
          result (bg-eval "(do (Thread/sleep 20000) :never)" 100)
          elapsed (- (System/currentTimeMillis) t0)]
      (is (true? (:error result)))
      (is (string/includes? (text-of result) "could not be left running"))
      (is (< elapsed 1500) "it does not wait out the 2 s meant for the interrupt")
      (is (= "3" (value-of (bg-eval "(+ 1 2)" 2000))) "and the session is free again"))))

(deftest a-failed-eval-shows-its-cause-chain-in-its-own-session
  (testing "within the timeout"
    (let [failed (bg-eval "(throw (ex-info \"outer\" {:o 1} (ex-info \"inner\" {:i 2})))" 5000)]
      (is (true? (:error failed)))
      (is (pos-int? (:eval-id failed)))
      (is (string/includes? (text-of failed) "Cause chain:"))
      (is (string/includes? (text-of failed) "inner (root cause)"))
      (is (= "{:o 1}" (value-of (bg-eval (str "(ex-data (clj-mcp.repl-tools/res " (:eval-id failed) "))")
                                         5000)))
          "reading the chain left *e, which res keeps, alone")))
  (testing "after it went to the background, though the next eval has another session"
    (let [id (:eval-id (bg-eval "(do (Thread/sleep 500) (throw (ex-info \"late outer\" {} (ex-info \"late inner\" {:i 3}))))" 100))]
      ;; fails in the session the type has now; its *e must not be the one shown
      (bg-eval "(throw (ex-info \"other\" {}))" 5000)
      (let [failed (eval-core/await-eval *client* {:eval_id id :timeout_ms 10000})]
        (is (true? (:error failed)))
        (is (string/includes? (text-of failed) "late inner (root cause)"))
        (is (not (string/includes? (text-of failed) "other")))))))

(deftest the-running-evals-session-is-closed-when-it-settles
  (let [id (:eval-id (bg-eval "(do (Thread/sleep 500) :x)" 100))
        session-id (:session-id (get @eval-core/background-evals [(nrepl/endpoint *client*) id]))]
    (is (contains? (live-sessions) session-id))
    (eval-core/await-eval *client* {:eval_id id :timeout_ms 10000})
    (is (wait-until #(not (contains? (live-sessions) session-id))))))

(deftest cancel-interrupts-a-running-eval
  (let [id (:eval-id (bg-eval "(do (Thread/sleep 60000) :never)" 100))
        t0 (System/currentTimeMillis)
        cancelled (eval-core/await-eval *client* {:eval_id id :cancel true})]
    (is (< (- (System/currentTimeMillis) t0) 5000) "it stopped instead of sleeping on")
    (is (not (:running cancelled)))
    (is (nil? (value-of cancelled)))
    (is (string/includes? (text-of cancelled) "cancelled"))
    (testing "the registry says so, and res has no value to give"
      (is (= [:cancelled]
             (->> (read-string (value-of (bg-eval "(clj-mcp.repl-tools/evals)" 5000)))
                  (filter #(= id (:id %)))
                  (map :status))))
      (let [res (bg-eval (str "(clj-mcp.repl-tools/res " id ")") 5000)]
        (is (true? (:error res)))
        (is (string/includes? (text-of res) (str "eval " id " was cancelled")))))))

(deftest every-evals-value-is-kept-by-id
  (testing "a value is read back without running the eval again"
    (let [id (:eval-id (bg-eval "(vec (range 5))" 5000))]
      (is (pos-int? id))
      (is (= "10" (value-of (bg-eval (str "(reduce + (clj-mcp.repl-tools/res " id "))") 5000))))))
  (testing "an eval that threw keeps its exception"
    (let [failed (bg-eval "(throw (ex-info \"boom\" {:k 1}))" 5000)]
      (is (true? (:error failed)))
      (is (= "{:k 1}" (value-of (bg-eval (str "(ex-data (clj-mcp.repl-tools/res " (:eval-id failed) "))")
                                         5000))))))
  (testing "keeping the value leaves *1 and *2 as the evals left them"
    (bg-eval ":one" 5000)
    (bg-eval ":two" 5000)
    (is (= "[:two :one]" (value-of (bg-eval "[*1 *2]" 5000)))))
  (testing "an unknown id is not reported as evicted"
    (let [res (bg-eval "(clj-mcp.repl-tools/res 99999999)" 5000)]
      (is (true? (:error res)))
      (is (string/includes? (text-of res) "No eval 99999999")))))

(deftest an-evicted-id-says-it-was-evicted-and-running-evals-are-kept
  (let [running-id (parse-long (value-of (bg-eval "(clj-mcp.repl-tools/-begin! \"(long-job)\" 0)" 5000)))
        old-id (:eval-id (bg-eval ":old" 5000))
        touched-id (:eval-id (bg-eval ":touched" 5000))]
    (dotimes [i 19]
      (bg-eval (str ":filler-" i) 5000))
    ;; using a result keeps it: touched-id is now the most recently used
    (is (= ":touched" (value-of (bg-eval (str "(clj-mcp.repl-tools/res " touched-id ")") 5000))))
    (dotimes [i 15]
      (bg-eval (str ":more-" i) 5000))
    (let [evicted (bg-eval (str "(clj-mcp.repl-tools/res " old-id ")") 5000)]
      (is (true? (:error evicted)))
      (is (nil? (value-of evicted)) "not a silent nil")
      (is (string/includes? (text-of evicted) (str "eval " old-id " was evicted"))))
    (is (= ":touched" (value-of (bg-eval (str "(clj-mcp.repl-tools/res " touched-id ")") 5000)))
        "a result that was read stayed, though as many evals followed it")
    (let [listed (read-string (value-of (bg-eval "(clj-mcp.repl-tools/evals)" 5000)))]
      (is (= [:running] (map :status (filter #(= running-id (:id %)) listed)))
          "a running eval is never evicted")
      (is (>= 20 (count (remove #(= :running (:status %)) listed)))))
    (bg-eval (str "(clj-mcp.repl-tools/-settle! " running-id " :cancelled nil nil 0)") 5000)))

(deftest without-background-a-timeout-still-interrupts
  ;; bash over nREPL and the shadow-cljs tools call evaluate-code this way
  (let [t0 (System/currentTimeMillis)
        result (eval-core/evaluate-code *client* {:code "(do (Thread/sleep 5000) :never)"
                                                  :timeout_ms 100})]
    (is (true? (:error result)))
    (is (not (:running result)))
    (is (nil? (:eval-id result)))
    (is (string/includes? (text-of result) "Eval timed out after 100ms"))
    (is (= "3" (value-of (eval-core/evaluate-code *client* {:code "(+ 1 2)" :timeout_ms 2000})))
        "the session is free again: the eval was interrupted")
    (is (< (- (System/currentTimeMillis) t0) 4000))))

(deftest truncation-notice-points-at-the-kept-value
  (with-redefs [nrepl/truncation-length 5]
    (testing "only the last value is the kept one"
      (is (= ["=> 123456 ... RESULT TRUNCATED\n*======== user | clj ========*"
              "=> abcdef ... RESULT TRUNCATED: the full value is (clj-mcp.repl-tools/res 7)\n*======== user | clj ========*"]
             (eval-core/partition-and-format-outputs
              [[:value "123456"] [:ns "user"] [:value "abcdef"] [:ns "user"]]
              {:env-type :clj :eval-id 7}))))
    (testing "after a throw, res is the exception: the notice does not point at it"
      (let [failed (bg-eval "(vec (range 20)) (/ 1 0)" 5000)
            tool (eval-tool/create-eval-tool (atom *client*))
            text (string/join "\n" (:result (tool-system/format-results
                                             tool (assoc failed :context {:env-type :clj}))))]
        (is (pos-int? (:eval-id failed)))
        (is (not (:value-kept failed)))
        (is (string/includes? text "RESULT TRUNCATED"))
        (is (not (string/includes? text "the full value is")))
        (is (string/ends-with? text (str ";; eval " (:eval-id failed))))))
    (testing "an eval that returned does point at res"
      (let [ok (bg-eval "(vec (range 20))" 5000)
            tool (eval-tool/create-eval-tool (atom *client*))
            text (string/join "\n" (:result (tool-system/format-results
                                             tool (assoc ok :context {:env-type :clj}))))]
        (is (string/includes? text (str "the full value is (clj-mcp.repl-tools/res " (:eval-id ok) ")")))))
    (testing "a REPL that keeps nothing says so"
      (is (string/includes? (first (eval-core/partition-and-format-outputs
                                 [[:value "123456"] [:ns "cljs.user"]]
                                 {:env-type :shadow :show-shadow-message? false :not-retained? true}))
                         "not kept by id")))))

(defn- run-tool [inputs]
  (let [tool-fn (:tool-fn (tool-system/registration-map
                           (eval-tool/create-eval-tool (atom *client*))))
        p (promise)]
    (tool-fn nil inputs (fn [result error?] (deliver p {:result result :error? error?})))
    (deref p 30000 :timeout)))

(deftest the-tool-shows-the-id-and-reads-a-running-eval-by-it
  (testing "a result ends with its eval id"
    (let [{:keys [result error?]} (run-tool {"code" "(+ 1 2)"})]
      (is (false? error?))
      (is (re-find #"(?s)^=> 3\n\*=+ user \| clj =+\*\n;; eval \d+$" (string/join "\n" result)))))
  (testing "a long eval is left running, then read and cancelled by eval_id"
    (let [started (run-tool {"code" "(do (Thread/sleep 1000) :tool-done)" "timeout_ms" 100})
          id (some->> (string/join "\n" (:result started)) (re-find #"eval (\d+) still running") second parse-long)]
      (is (false? (:error? started)))
      (is (pos-int? id) (pr-str started))
      (let [done (run-tool {"eval_id" id "timeout_ms" 10000})]
        (is (false? (:error? done)))
        (is (string/includes? (string/join "\n" (:result done)) "=> :tool-done"))
        (is (string/ends-with? (string/join "\n" (:result done)) (str ";; eval " id))))))
  (testing "an id this server did not leave running points at res"
    (let [{:keys [result error?]} (run-tool {"eval_id" 99999999})]
      (is (true? error?))
      (is (string/includes? (string/join "\n" result) "(clj-mcp.repl-tools/res 99999999)")))))

(deftest tool-inputs-take-code-or-an-eval-id
  (let [tool (eval-tool/create-eval-tool (atom *client*))]
    (is (= 5 (:eval_id (tool-system/validate-inputs tool {:eval_id 5}))))
    (is (thrown? clojure.lang.ExceptionInfo (tool-system/validate-inputs tool {})))
    (is (thrown? clojure.lang.ExceptionInfo (tool-system/validate-inputs tool {:code "1" :eval_id 5})))
    (is (thrown? clojure.lang.ExceptionInfo (tool-system/validate-inputs tool {:eval_id "5"})))
    (is (thrown? clojure.lang.ExceptionInfo (tool-system/validate-inputs tool {:code "1" :cancel true})))))
