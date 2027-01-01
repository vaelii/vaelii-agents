;; SPDX-License-Identifier: Apache-2.0
;; Copyright © 2026 Vaelii LLC and the Vaelii contributors.
(ns vaelii.agents.mcp.program-test
  "Tests for the MCP verb `run` (`vaelii.agents.mcp.program`): what a program answers, what
  it may not reach, the bounds it runs under, and the isolation of one run from another and
  from the caller's fork.

  A test that needs an answer-set solver runs its body only where one answers (`solver?`).
  A test of what is handed to the solver, or of how its answer is reported, replaces
  `vaelii.core/answer-sets` instead and needs none."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [vaelii.agents.engine :as eh]
            [vaelii.agents.mcp.dispatcher :as dispatcher]
            [vaelii.agents.mcp.program :as program]
            [vaelii.agents.mcp.session :as session]
            [vaelii.agents.mcp.verbs :as verbs]
            [vaelii.agents.test-util :as tu]
            [vaelii.core :as v])
  (:import [java.util.concurrent CountDownLatch TimeUnit]))

(defn- with-loaded-base
  "Load the `core` base before any test, so no test's clock covers the load."
  [f]
  @(program/start-base! 'core)
  (f))

(use-fixtures :once with-loaded-base)
(use-fixtures :each (tu/neutral-fresh tu/fresh))

;; ---- helpers ---------------------------------------------------------------

(defn- lines [& ls] (str/join "\n" ls))

(defn- run
  "The result of the `run` tool over `ls`, called as the dispatcher calls it."
  [& ls]
  (let [fk (v/fork tu/*kb*)]
    (try (binding [verbs/*mcp-kb* fk]
           (verbs/dispatch "run" {"program" (apply lines ls)}))
         (finally (v/close! fk)))))

(defn- refused
  "`[code line]` of a refusal; nil for an answer."
  [r]
  (when (:mcp-error r) [(:code r) (:line r)]))

(def ^:private solver?
  "Does an answer-set solver answer here?"
  (delay (not= "no-backend"
               (-> (run "(item A)" "(set/assumptionRule (implies (item ?x) (pick ?x)))"
                        "#model (pick ?x)")
                   :reads first :status))))

(defn- seen-options
  "The option maps `v/answer-sets` is called with while `ls` runs, each answered `reply`."
  [reply & ls]
  (let [seen (atom [])]
    (with-redefs [v/answer-sets (fn [_ _ opts] (swap! seen conj opts) reply)]
      (let [r (apply run ls)]
        {:seen @seen :result r}))))

(def ^:private choice
  ["(item A)" "(set/assumptionRule (implies (item ?x) (pick ?x)))"])

;; ---- what a program answers ------------------------------------------------

(deftest a-program-answers-each-read-with-its-line
  (let [r (run "#context CxZoo" "(dog Rex)" "(bird Tweety)" "#show (bird ?x)" "#truth (dog Rex)"
               "#truth (dog Tweety)")]
    (is (= [{:line 4 :directive "show" :pattern "(bird ?x)" :context "CxZoo"
             :answers ["(bird Tweety)"] :truncated false :status "complete" :proven true}
            {:line 5 :directive "truth" :pattern "(dog Rex)" :context "CxZoo"
             :verdict "true" :status "complete" :proven true}]
           (vec (take 2 (:reads r)))))
    (is (= ["unknown" false] ((juxt :verdict :proven) (nth (:reads r) 2))))))

(deftest the-example-in-the-tool-description-runs
  (let [example (deref (resolve 'vaelii.agents.mcp.verbs/run-example))
        text    (get (some #(when (= "run" (get % "name")) %) verbs/schemas) "description")]
    (is (str/includes? text example))
    (when @solver?
      (is (= {:status "optimum" :proven true :costs [3]
              :answer_sets [{:facts ["(does Ann Paint)" "(does Bob Mow)"]}]}
             (select-keys (first (:reads (run example)))
                          [:status :proven :costs :answer_sets]))))))

(deftest every-solve-read-answers
  (when @solver?
    (let [r (run "(item A)" "(item B)"
                 "(set/assumptionRule (implies (item ?x) (pick ?x)))"
                 "(asp/atLeast 1 ?x (pick ?x))" "(asp/atMost 1 ?x (pick ?x))"
                 "#models (pick ?x)" "#brave (pick ?x)" "#cautious (pick ?x)"
                 "#solve {:limit 1}" "#models (pick ?x)")
          [all brave cautious one] (:reads r)]
      (is (= #{["(pick A)"] ["(pick B)"]} (set (map :facts (:answer_sets all)))))
      (is (= [true false] ((juxt :proven :truncated) all)))
      (is (= ["(pick A)" "(pick B)"] (:answers brave)))
      (is (= [] (:answers cautious)))
      (is (= [1 true] ((juxt (comp count :answer_sets) :truncated) one))))))

(deftest a-program-with-no-answer-set-is-unsat-and-proven
  (when @solver?
    (is (= {:status "unsat" :proven true :answer_sets []}
           (select-keys (first (:reads (apply run (concat choice
                                                          ["(asp/atLeast 2 ?x (pick ?x))"
                                                           "#model (pick ?x)"]))))
                        [:status :proven :answer_sets])))))

(deftest an-answer-the-limit-stopped-is-not-proven
  (let [stopped (fn [reply directive]
                  (-> (apply seen-options reply (concat choice [(str directive " (pick ?x)")]))
                      :result :reads first))]
    (let [r (stopped {:status :best-effort :costs [7] :answer-sets ['#{(pick A)}]} "#model")]
      (is (= [false [7] [{:facts ["(pick A)"]}]] ((juxt :proven :costs :answer_sets) r)))
      (is (str/includes? (:note r) "not proven best")))
    (testing "a solve stopped before any answer lists none"
      (is (= [false []] ((juxt :proven :answer_sets)
                         (stopped {:status :interrupted :answer-sets [#{}]} "#model")))))
    (testing "a stopped #cautious read does not claim its facts"
      (is (str/includes? (:note (stopped {:status :interrupted :consequences '#{(pick A)}} "#cautious"))
                         "none is proven")))))

(deftest a-server-with-no-solver-says-so
  (let [r (-> (apply seen-options {:status :no-backend} (concat choice ["#model (pick ?x)"]))
              :result :reads first)]
    (is (= ["no-backend" false] ((juxt :status :proven) r)))
    (is (str/includes? (:note r) "No answer-set solver is installed"))))

(deftest a-refused-program-names-its-line
  (doseq [[code line ls] [["invalid_program" 2 ["(dog Rex)" "(Rex dog)" "#show (dog ?x)"]]
                          ["invalid_program" 2 ["(dog Rex)" "(dog Rex" "#show (dog ?x)"]]
                          ["invalid_program" 1 ["#shwo (dog ?x)"]]
                          ["invalid_program" 1 ["#context dog" "#show (dog ?x)"]]
                          ["invalid_program" 1 ["#solve {:limit 0}" "#models (dog ?x)"]]
                          ["no_read" nil ["(dog Rex)"]]]]
    (let [r (apply run ls)]
      (is (= [code line] (refused r)) (pr-str ls))
      (when line (is (str/includes? (:error r) (str "line " line))))
      (is (not (str/includes? (:error r) "vaelii-program")) "no server path in a refusal")))
  (is (= "invalid_program" (:code (binding [verbs/*mcp-kb* tu/*kb*]
                                    (verbs/dispatch "run" {"program" 3}))))))

;; ---- hazard 1: #include ----------------------------------------------------

(deftest an-include-opens-no-file
  (let [marker "MarkerNothingMayEcho"
        f      (java.io.File/createTempFile "vaelii-include-probe" ".vae")]
    (try
      (spit f (str "(dog " marker ")\n"))
      (let [opened (atom [])
            real   eh/read-run-file]
        (with-redefs [eh/read-run-file (fn [p] (swap! opened conj p) (real p))]
          (doseq [ls [["(dog Rex)" (str "#include " (pr-str (str f))) "#show (dog ?x)"]
                      ["(dog Rex)" (str "#include " (pr-str (str (.getParentFile f)))) "#show (dog ?x)"]
                      ["(dog Rex)" "#include \"/no/such/file.vae\"" "#show (dog ?x)"]]]
            (let [r (apply run ls)]
              (is (= ["include_refused" 2] (refused r)))
              (is (not (str/includes? (pr-str r) marker)))
              (is (not (str/includes? (pr-str r) "no/such")))))
          (is (= "invalid_program"
                 (:code (run (str "(dog #include " (pr-str (str f)) ")") "#show (dog ?x)")))
              "an include inside a form is refused as misplaced"))
        (is (empty? @opened) "the reader that follows an include is never reached"))
      (finally (.delete f)))))

(deftest program-text-is-never-opened-as-a-path
  (let [f (java.io.File/createTempFile "vaelii-path-probe" ".vae")]
    (try
      ;; a refusal naming line 3 is about the file, since the program is one line
      (spit f "(dog Rex)\n(dog Fido)\n#nothing (dog ?x)\n")
      (is (= ["invalid_program" 1] (refused (run (str f)))))
      (finally (.delete f)))))

(deftest no-program-text-is-left-on-disk
  (let [left #(count (filter (fn [^java.io.File f] (str/starts-with? (.getName f) "vaelii-program"))
                             (.listFiles (io/file (System/getProperty "java.io.tmpdir")))))
        before (left)]
    (run "(dog Rex)" "#show (dog ?x)")
    (run "#context dog" "#show (dog ?x)")
    (is (= before (left)))))

;; ---- hazard 2: isolation ---------------------------------------------------

(deftest a-run-sees-no-earlier-run
  (is (= ["(dog Rex)"] (-> (run "(dog Rex)" "#show (dog ?x)") :reads first :answers)))
  (is (= [] (-> (run "#show (dog ?x)") :reads first :answers))))

(deftest two-runs-at-once-stay-separate
  ;; each run waits inside its first read until the other has stored its facts
  (let [both (CountDownLatch. 2)
        real v/query-status]
    (with-redefs [v/query-status (fn [& args]
                                   (.countDown both)
                                   (.await both 20 TimeUnit/SECONDS)
                                   (apply real args))]
      (let [kb tu/*kb*
            go (fn [who] (future (binding [tu/*kb* kb]
                                   (run (str "(dog " who ")") "#show (dog ?x)"))))
            [a b] (mapv go ["Rex" "Fido"])]
        (is (= ["(dog Rex)"] (-> @a :reads first :answers)))
        (is (= ["(dog Fido)"] (-> @b :reads first :answers)))
        (is (zero? (.getCount both)) "the two runs overlapped")))))

(deftest a-run-neither-reads-nor-writes-the-callers-fork
  (let [fk (v/fork tu/*kb*)]
    (try
      (v/assert fk '(dog Muffet) 'CxMain)
      (let [before (set (v/handles fk))
            r      (binding [verbs/*mcp-kb* fk]
                     (verbs/dispatch "run" {"program" (lines "(dog Rex)" "#show (dog ?x)")}))]
        (is (= ["(dog Rex)"] (-> r :reads first :answers)) "the fork's own dog is absent")
        (is (= before (set (v/handles fk)))))
      (finally (v/close! fk))))
  (is (= "unauthorized" (:code (verbs/dispatch "run" {"program" "#show (dog ?x)"})))))

(deftest every-run-closes-its-kb-and-leaves-the-base-as-it-was
  (let [base   @(program/start-base! 'core)
        before (v/sentex-count base)
        opened (atom []) closed (atom [])
        fork v/fork, close v/close!]
    (with-redefs [v/fork   (fn [& a] (let [k (apply fork a)] (swap! opened conj k) k))
                  v/close! (fn [k] (swap! closed conj k) (close k))]
      (binding [verbs/*mcp-kb* tu/*kb*]
        (doseq [[ls boom] [[["(dog Rex)" "#show (dog ?x)"] nil]
                           [["(Rex dog)" "#show (dog ?x)"] nil]
                           [["(dog Rex)" "#show (dog ?x)"] (Error. "/secret/path")]]]
          (let [real v/query-status
                r    (with-redefs [v/query-status (fn [& a] (if boom (throw boom) (apply real a)))]
                       (verbs/dispatch "run" {"program" (apply lines ls)}))]
            (when boom
              (is (= "server_error" (:code r)))
              (is (not (str/includes? (:error r) "secret"))
                  "an unexpected throw is named by class, not by message"))))))
    (let [ids (fn [ks] (distinct (map #(System/identityHashCode %) ks)))]
      (is (= 3 (count (ids @opened))))
      (is (= (ids @opened) (ids @closed))))
    (is (= before (v/sentex-count base)))))

(deftest the-shared-base-names-no-caller
  (let [base (binding [v/*creator* "whiskerton"]
               (with-redefs [eh/load-upper-files (fn [kb & _] (v/assert kb '(dog Rex) 'CxMain) kb)]
                 (#'program/load-base 'core)))]
    (try (is (= [nil] (map #(:creator (v/provenance base %)) (v/handles base))))
         (finally (v/clear! base)))))

;; ---- hazard 3: bounds ------------------------------------------------------

(deftest an-oversized-program-is-refused-unread
  (with-redefs [eh/form-spans (fn [& _] (throw (Error. "read")))]
    (is (= "over_limit"
           (:code (run (str/join (repeat (inc (:max-chars program/limits)) " "))))))))

(deftest a-solve-map-may-lower-a-limit-and-never-raise-or-lift-one
  (let [most (:solve-seconds program/limits)]
    (doseq [m [{:time-limit 0} {:time-limit (inc most)} {:solve-limit 0}
               {:solve-limit (inc (eh/asp-solve-limit))} {:limit (inc (:max-sets program/limits))}]]
      (is (= ["over_limit" 2] (refused (run "(item A)" (str "#solve " (pr-str m)) "#models (pick ?x)")))
          (pr-str m)))
    (testing "a smaller limit reaches the solver, and an absent one is the ceiling"
      (is (= [{:reading :one :time-limit 2 :solve-limit 50}]
             (:seen (seen-options {:status :sat :answer-sets [#{}]}
                                  "#solve {:time-limit 2 :solve-limit 50}" "#model (pick ?x)"))))
      (let [n (-> (seen-options {:status :sat :answer-sets [#{}]} "#model (pick ?x)")
                  :seen first :time-limit)]
        (is (<= 1 n most))))
    (testing "an unlimited #models read is given a limit"
      (is (= (inc (:default-sets program/limits))
             (-> (seen-options {:status :sat :answer-sets []} "#models (pick ?x)")
                 :seen first :limit))))))

(deftest one-solve-serves-the-reads-that-share-it
  (is (= 1 (count (:seen (seen-options {:status :sat :answer-sets [#{}]}
                                       "#model (pick ?x)" "#model (drop ?x)"))))))

(def ^:private runaway
  ["(set/forwardRule (implies (and (numb ?n) (evaluate ?m (+ ?n 1))) (numb ?m)))"
   "(numb 1)" "#show (numb ?x)"])

(deftest a-runaway-forward-rule-is-stopped-and-named
  (with-redefs [program/limits (assoc program/limits :form-ms 500)]
    (let [r (apply run runaway)]
      (is (= "timeout" (:code r)))
      (is (str/includes? (:error r) "line 2")))))

(deftest a-solve-too-large-to-ground-is-stopped
  (with-redefs [program/limits (assoc program/limits :run-ms 3000)]
    (let [r (apply run (concat (for [i (range 200)] (str "(item I" i ")"))
                               [(str "(set/assumptionRule (implies (and (item ?a) (item ?b) (item ?c)"
                                     " (item ?d)) (pick ?a ?b ?c ?d)))")
                                "#model (pick ?a ?b ?c ?d)" "#show (item I1)"]))]
      (is (= [["timeout" false] ["not-run" false]]
             (mapv (juxt :status :proven) (:reads r)))))))

(deftest expt-is-refused
  (is (= ["expt_refused" 2]
         (refused (run "(item A)" "(implies (and (item ?a) (evaluate ?m (expt 1 99999999))) (big ?m))"
                       "#show (big ?x)")))))

(deftest a-step-that-reads-no-clock-answers-the-caller-and-keeps-its-slot
  (let [release (CountDownLatch. 1)
        real    v/query-status
        stuck   (fn [& args]
                  ;; a computation reads no interrupt, so this wait ignores one
                  (loop [] (when-not (try (.await release 30 TimeUnit/SECONDS)
                                          (catch InterruptedException _ false))
                             (recur)))
                  (apply real args))]
    (with-redefs [program/limits  (assoc program/limits :wait-ms 1500)
                  v/query-status stuck]
      (try
        (dotimes [_ (:concurrent program/limits)]
          (is (= "timeout" (:code (run "(dog Rex)" "#show (dog ?x)")))))
        (is (= "busy" (:code (run "(dog Rex)" "#show (dog ?x)"))))
        (finally (.countDown release))))
    (testing "a slot comes back when its run ends"
      (is (loop [n 100]
            (cond (not (:mcp-error (run "(dog Rex)" "#show (dog ?x)"))) true
                  (zero? n) false
                  :else (do (Thread/sleep 100) (recur (dec n)))))))))

(deftest a-long-answer-is-cut-and-says-so
  (with-redefs [program/limits (assoc program/limits :max-facts 2)]
    (let [[a b] (:reads (run "(dog Rex)" "(dog Fido)" "(dog Spot)" "#show (dog ?x)" "#show (dog Rex)"))]
      (is (= [["(dog Fido)" "(dog Rex)"] true] ((juxt :answers :truncated) a)))
      (is (= [[] true] ((juxt :answers :truncated) b)) "the limit covers the whole result"))))

;; ---- hazard 4: imperatives -------------------------------------------------

(deftest a-do-form-is-refused-wherever-it-stands
  (doseq [form ["(do/label CxMain CxOut)" "(ist CxOther (do/labeling CxMain))"
                "(do/classify CxOut)" "(set/monotonic (do/label CxMain CxOut :all))"]]
    (with-redefs [v/fork (fn [& _] (throw (Error. "stored")))]
      (is (= ["imperative_refused" 2]
             (refused (binding [verbs/*mcp-kb* tu/*kb*]
                        (verbs/dispatch "run" {"program" (lines "(dog Rex)" form "#show (dog ?x)")}))))
          form))))

;; ---- hazard 5: no dump -----------------------------------------------------

(deftest loading-a-base-writes-nothing-to-disk
  (let [tmp (.toFile (java.nio.file.Files/createTempDirectory
                      "vaelii-base-probe" (make-array java.nio.file.attribute.FileAttribute 0)))
        was (System/getProperty "java.io.tmpdir")]
    (try
      (System/setProperty "java.io.tmpdir" (str tmp))
      (v/clear! (with-redefs [eh/load-upper-files (fn [kb & _] kb)]
                  (#'program/load-base 'core)))
      (is (empty? (.list tmp)))
      (finally
        (System/setProperty "java.io.tmpdir" was)
        (run! #(.delete ^java.io.File %) (reverse (file-seq tmp)))))))

;; ---- through the dispatcher ------------------------------------------------

(deftest run-through-the-dispatcher-is-an-audited-read
  (let [records (atom [])]
    (session/reset-registry!)
    (dispatcher/set-audit-sink! (dispatcher/recording-sink records))
    (try
      (session/provision-fork! (v/open-kb {}) "p" {:lifecycle :durable})
      (let [sess (session/create-session! "p" "p")
            call (fn [text]
                   (reset! records [])
                   (let [resp (dispatcher/dispatch
                               {"jsonrpc" "2.0" "id" 1 "method" "tools/call"
                                "params" {"name" "run" "arguments" {"program" text}}}
                               sess)]
                     [(-> resp (get "result") (get "content") first (get "text") edn/read-string)
                      (get-in @records [0 "input"])
                      (get-in @records [1 "outcome"])]))
            text "(dog Rex)\n#show (dog ?x)"]
        (let [[result input outcome] (call text)]
          (is (= ["(dog Rex)"] (-> result :reads first :answers)))
          (is (= {"tag" "run" "program" text} input))
          (is (= {"tag" "succeeded" "effect" "none"
                  "result_summary" {"tag" "run" "read_count" 1 "proven_count" 1}}
                 outcome)))
        (testing "a refusal is recorded as rejected, and its message fits the journal"
          (let [long-name (str/join (repeat 5000 "é"))
                [result input outcome] (call (str "#context " long-name "\n#show (dog ?x)"))]
            (is (= "invalid_program" (get result "code")))
            (is (string? (get input "program")))
            (is (= "rejected" (get outcome "tag")))))
        (testing "a program over the size limit is recorded as null"
          (let [[_ input outcome] (call (str/join (repeat (inc (:max-chars program/limits)) " ")))]
            (is (= {"tag" "run" "program" nil} input))
            (is (= ["rejected" "over_limit"] ((juxt #(get % "tag") #(get % "code")) outcome))))))
      (finally
        (session/reset-registry!)
        (dispatcher/set-audit-sink! (dispatcher/recording-sink (atom [])))))))
