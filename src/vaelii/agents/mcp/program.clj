;; SPDX-License-Identifier: Apache-2.0
;; Copyright © 2026 Vaelii LLC and the Vaelii contributors.
(ns vaelii.agents.mcp.program
  "Runs the text of a run file (`.vae`) on a KB made for that one call, and answers its
  reads.  The MCP verb `run` calls `run-program`.

  A caller sends text, and the server holds the files.  So `#include` is refused before
  any path is opened, a `do/` imperative is refused before anything is stored, and the
  server writes no base dump (docs/mcp.md, \"Running a program\").

  **Isolation.**  Each call forks a base KB this namespace loads once per process and never
  writes to.  The fork's store is private to the call and is closed when the call's work
  ends, whether it answers, refuses or throws.

  **Bounds.**  `limits` holds them.  Storing and the reads share one clock.  A step that
  reads no clock can outlast it, so the work runs on its own thread: the caller is answered
  at `:wait-ms`, and the thread keeps one of the `:concurrent` slots until it ends."
  (:require [clojure.string :as str]
            [vaelii.agents.engine :as eh]
            [vaelii.core :as v]
            [vaelii.starter :as starter])
  (:import [java.io File Reader StringReader]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files OpenOption]
           [java.nio.file.attribute FileAttribute]
           [java.util.concurrent Semaphore TimeoutException]))

(def limits
  "The bounds one program runs under.

    :max-chars      characters of program text
    :run-ms         the clock storing and the reads share
    :form-ms        the part of it that storing one form and its consequences may take
    :wait-ms        how long the caller waits for the base, and then for the work
    :solve-seconds  the largest `:time-limit` a `#solve` map may name
    :depth          rule expansions a `#show` or `#truth` read may take
    :default-sets   answer sets a `#models` read lists when `#solve` names no `:limit`
    :max-sets       the largest `:limit` a `#solve` map may name
    :max-facts      facts listed over all the reads of one result
    :concurrent     programs running at once"
  {:max-chars     200000
   :run-ms        30000
   :form-ms       8000
   :wait-ms       45000
   :solve-seconds 30
   :depth         64
   :default-sets  100
   :max-sets      1000
   :max-facts     5000
   :concurrent    2})

;; ---- refusals --------------------------------------------------------------

(def ^:private max-message-chars
  "The longest refusal message, in characters.  A character is at most three UTF-8 bytes,
  so a message fits the 4096 bytes an audit completion holds."
  1300)

(defn- clip [s n]
  (let [s (str s)]
    (if (> (count s) (long n)) (str (subs s 0 (- (long n) 3)) "...") s)))

(defn- refusal
  "The verbs' error map, with the program line the refusal is about when there is one."
  ([code message] (refusal code nil message))
  ([code line message]
   (cond-> {:mcp-error true
            :code      code
            :error     (clip (if line (str "program, line " line ": " message) message)
                             max-message-chars)}
     line (assoc :line line))))

(defn- thrown-refusal
  "The refusal for `e`, thrown while the program was read.  The engine's message already
  names the file and the line; `path`, when given, is the file's name there."
  [^Throwable e path]
  (let [{:keys [line directive mismatch]} (ex-data e)]
    (if (and (= 'include directive) (= :unknown-key mismatch))
      (refusal "include_refused" line
               (str "#include names a file on the server, and a program reads no file. "
                    "Put the included text in the program."))
      (cond-> (refusal "invalid_program"
                       (cond-> (str (ex-message e)) path (str/replace path "program")))
        line (assoc :line line)))))

;; ---- reading the text ------------------------------------------------------

(def ^:private directive-names
  "The directives a program may hold: a run file's, without `#include`.  The reader refuses
  a tag outside this set and opens nothing."
  (disj (set (keys eh/run-directives)) 'include))

(defn- text-reader
  "A reader over `text` that prints as `program`, the name the engine's reader puts in a
  refusal.  `form-spans` given the string itself would open it as a path."
  ^Reader [^String text]
  (proxy [StringReader] [text] (toString [] "program")))

(defn- solve-ceilings
  "The largest `:time-limit` (seconds) and `:solve-limit` (conflicts) a program may name:
  this server's configured limits, with the time held under `:solve-seconds`.  A configured
  0 sets no limit, so `:solve-limit` then has no ceiling (nil)."
  []
  (let [t (long (eh/asp-time-limit))
        c (long (eh/asp-solve-limit))]
    {:time-limit  (if (pos? t) (min t (long (:solve-seconds limits))) (:solve-seconds limits))
     :solve-limit (when (pos? c) c)
     :limit       (:max-sets limits)}))

(defn- over-ceiling
  "The refusal for a `#solve` map naming a larger bound than `solve-ceilings`, or 0, which
  the solver reads as no bound."
  [{:keys [arg start]}]
  (some (fn [[k ceiling]]
          (let [n (get arg k)]
            (when (and n (or (zero? (long n)) (and ceiling (> (long n) (long ceiling)))))
              (refusal "over_limit" start
                       (str "#solve " k " " n " is refused; name a number from 1"
                            (when ceiling (str " to " ceiling)))))))
        (solve-ceilings)))

(defn- imperative?
  "Is `x` a `do/` symbol?  `assert` runs a `do/` form instead of storing it, at the top
  level and inside `ist`."
  [x]
  (and (symbol? x) (= "do" (namespace x))))

(defn- refused-symbol
  "The refusal for a form or directive argument holding, anywhere, a `do/` symbol or `expt`,
  whose whole-number exponent is a count of multiplications nothing interrupts."
  [{:keys [form arg start]}]
  (some (fn [x]
          (cond
            (imperative? x)
            (refusal "imperative_refused" start
                     (str "a do/ form is an instruction, and a program holds facts, rules and"
                          " reads. Use #model or #models to solve."))
            (= 'expt x)
            (refusal "expt_refused" start
                     "expt is refused, since a large exponent cannot be stopped. Write a product with *.")))
        (tree-seq coll? seq [form arg])))

(defn- read-through-file
  "`vaelii.host.run/read-run-file` over `text`.  It takes a path, so the text goes to a
  temporary file of a fresh name that only this user can read, deleted before this
  returns.  Called after `#include` is refused, so that file is the only one opened."
  [^String text]
  (let [path (Files/createTempFile "vaelii-program" ".vae" (make-array FileAttribute 0))]
    (try
      (Files/write path (.getBytes text StandardCharsets/UTF_8)
                   ^"[Ljava.nio.file.OpenOption;" (make-array OpenOption 0))
      (try (eh/read-run-file (str path))
           (catch clojure.lang.ExceptionInfo e (thrown-refusal e (str path))))
      (finally (.delete ^File (.toFile path))))))

(defn- read-program
  "`text` as `read-run-file`'s `{:base :entries :reads}`, or a refusal.  The text is read
  once with no file opened, and everything refused on sight is refused there."
  [text]
  (let [spans (try (eh/form-spans (text-reader text) {:directives directive-names})
                   (catch clojure.lang.ExceptionInfo e (thrown-refusal e nil)))]
    (if (:mcp-error spans)
      spans
      (or (some refused-symbol spans)
          (let [program (read-through-file text)]
            (cond
              (:mcp-error program) program
              (empty? (:reads program))
              (refusal "no_read"
                       (str "the program holds no read; end it with #model, #models, #brave,"
                            " #cautious, #show or #truth"))
              :else (or (some #(when (= 'solve (:directive %)) (over-ceiling %)) spans)
                        program)))))))

;; ---- the base KBs ----------------------------------------------------------

(defonce ^{:private true
           :doc "`{base-name future-of-a-KB}`: each base a program has named, loaded once per process.
  No run writes to one."}
  base-kbs
  (atom {}))

(defn- load-base [base]
  (let [kb (v/open-kb {:backend :memory :space [::base base (random-uuid)]})]
    (try
      ;; the base outlives the call, so its records do not name the caller
      (binding [v/*creator* nil]
        (case base
          core    (eh/load-upper-files kb ["core.txt" "interface-rules.txt"])
          upper   (eh/load-upper-files kb)
          starter (starter/load-into kb)))
      kb
      (catch Throwable t
        (v/clear! kb)
        (swap! base-kbs dissoc base)
        (throw t)))))

(defn start-base!
  "The future of the base KB `base` (`core`, `upper` or `starter`), started if no call has.
  A failed load is forgotten, so the next call loads again."
  [base]
  (locking base-kbs
    (or (get @base-kbs base)
        (let [loaded (promise)
              f      (future @loaded (load-base base))]
          ;; held until the future is filed, so a failing load removes the entry it has
          (swap! base-kbs assoc base f)
          (deliver loaded true)
          f))))

;; ---- the clock -------------------------------------------------------------

(defn- remaining-ms ^long [^long deadline]
  (quot (- deadline (System/nanoTime)) 1000000))

(defn- add-clock!
  "Register on `kb` a prover that answers nothing and throws `TimeoutException` once
  `deadline` is a second past, or the heap is nearly full.  Every goal a join proves asks
  each registered prover whether it applies, so the joins that take no `:max-ms` (the
  grounding of a solve among them) stop here.  The second lets a read that does take one
  report its own stop first."
  [kb deadline]
  (v/add-prover kb (v/prover {:applicable? (fn [_ _ _]
                                             (when (< (remaining-ms deadline) -1000)
                                               (throw (TimeoutException. "the program's clock ran out")))
                                             (when (eh/heap-critical?)
                                               (throw (TimeoutException. "the server's memory is nearly full")))
                                             false)
                              :solve       (fn [_ _ _] [])})))

;; ---- storing ---------------------------------------------------------------

(defn- line-of
  "The line of the entry holding the very form `sentence`, or nil."
  [entries sentence]
  (some (fn [[form :as entry]]
          (when (some #(identical? sentence %) (tree-seq coll? seq form))
            (:line (meta entry))))
        entries))

(defn- store!
  "Assert `entries` into `kb` as `vaelii.host.run/run-in` does, each assert under what is
  left of the clock.  Returns nil, or a refusal naming the first refused forms."
  [kb entries deadline]
  (let [refused (volatile! [])
        ;; not an ExceptionInfo: the loader catches those and tries the form again
        stop!   (fn [sentence]
                  (throw (TimeoutException.
                          (str (when-let [n (line-of entries sentence)]
                                 (str "program, line " n ": "))
                               "storing was stopped: one form and what it derives may take "
                               (:form-ms limits) " ms, and the whole program " (:run-ms limits)
                               " ms. A forward rule that keeps deriving new terms does this;"
                               " so does a rule joining many facts."))))
        bounded (fn [f]
                  (fn [sentence context & more]
                    (when-not (pos? (remaining-ms deadline)) (stop! sentence))
                    (try (f sentence context (first more))
                         (catch clojure.lang.ExceptionInfo e
                           (if (= :interrupted (:type (ex-data e))) (stop! sentence) (throw e))))))]
    (eh/load-entries! (bounded (fn [s c o]
                                 (v/assert kb s c (assoc o :max-ms (-> (remaining-ms deadline) (min (long (:form-ms limits))) (max 1))))))
                      (bounded (fn [s c _] (v/assert-inert kb s c)))
                      entries
                      (fn [entry e] (vswap! refused conj [(:line (meta entry)) (ex-message e)]))
                      nil)
    (when-let [[[line message] & more] (seq @refused)]
      (refusal "invalid_program" line
               (str (clip message 400)
                    (str/join (for [[n m] (take 4 more)] (str "\nline " n ": " (clip m 150))))
                    (when (> (count more) 4) (str "\nand " (- (count more) 4) " more")))))))

;; ---- answering -------------------------------------------------------------

(def ^:private solve-readings
  '{model :one, models :all, brave :brave, cautious :cautious})

(def ^:private proven-statuses
  "The statuses of a read that ran to its end."
  #{:complete :optimum :sat :unsat})

(defn- note
  "What a status other than a proven one means for the answer beside it, or nil."
  [directive status]
  (case status
    :best-effort  "Good, not proven best: the solver stopped at its limit."
    :interrupted  (if (= 'cautious directive)
                    "The solver stopped at its limit: these facts are not ruled out, and none is proven."
                    "The solver stopped at its limit, so this answer is not proven complete or best.")
    :unknown      "The solver gave no verdict."
    :no-backend   "No answer-set solver is installed on this server, so nothing was solved. An operator installs clasp or clingo."
    :no-choices   "Nothing to solve: no set/assumptionRule fires in this context, so the program offers no choice."
    :truncated    "A rule chain reached the depth bound, so answers may be missing."
    :incomplete   "A transitive predicate was not enumerated with both arguments open; bind one."
    :timeout      "The program's clock ran out, or the server's memory, during this read. Join fewer facts in one rule."
    :not-run      "The program's clock ran out before this read."
    nil))

(defn- solve-options
  "The `v/answer-sets` options of `read`: those of its `#solve` map its reading takes, with
  `:limit` one past the sets to list, so a longer list is told from an exact fit."
  [{:keys [directive arg solve]}]
  (let [reading (solve-readings directive)]
    (cond-> (assoc (select-keys solve [:among :opt-strategy :solve-limit :time-limit])
                   :reading reading)
      (= :all reading)
      (assoc :limit (inc (long (:limit solve (:default-sets limits)))))
      (and (= :all reading) (:project solve))
      (assoc :project (if (true? (:project solve)) arg (:project solve))))))

(defn- solve!
  "`v/answer-sets` under the smallest of the read's own time limit, the ceiling and what is
  left of the clock, in whole seconds."
  [kb context opts deadline]
  (let [left (max 1 (quot (+ (remaining-ms deadline) 999) 1000))
        most (long (:time-limit opts (:time-limit (solve-ceilings))))]
    (v/answer-sets kb context (assoc opts :time-limit (min left most)))))

(defn- instances
  "The facts of `atoms` that `pattern` matches, printed, in order."
  [pattern atoms]
  (vec (sort (map pr-str (filter #(eh/unify pattern % {}) atoms)))))

(defn- listed
  "`{k facts}` holding at most `room` of `facts`, with `:truncated`."
  [k facts room]
  {k (vec (take room facts)) :truncated (> (count facts) (long room))})

(defn- listed-sets
  "`:answer_sets` holding the `pairs` of facts and cost that fit in `limit` sets and `room`
  facts.  A set is listed whole or left out."
  [pairs limit room]
  (let [kept (loop [out [], room (long room), ps (take limit pairs)]
               (let [[facts cost] (first ps)
                     n (count facts)]
                 (if (or (empty? ps) (> n room))
                   out
                   (recur (conj out (cond-> {:facts facts} cost (assoc :cost (vec cost))))
                          (- room n) (rest ps)))))]
    {:answer_sets kept :truncated (< (count kept) (count pairs))}))

(defn- answer
  "The answer of `read`: `:status`, a keyword, beside what it found, listing at most `room`
  facts.  `solve` answers `[context opts]` as `v/answer-sets` does."
  [kb solve deadline room {:keys [directive arg context] :as read}]
  (let [clock {:max-depth (:depth limits) :max-ms (max 1 (remaining-ms deadline))}]
    (case directive
      show
      (let [{:keys [answers status]} (v/query-status kb arg context clock)]
        (assoc (listed :answers (sort (distinct (map #(pr-str (eh/substitute arg %)) answers))) room)
               :status status))

      truth
      (let [verdict (:verdict (v/argue kb arg context clock))]
        ;; `argue` reports neither a depth cut nor a clock stop, so an unknown is not proven
        {:verdict (name verdict)
         :status  (cond (not (pos? (remaining-ms deadline))) :timeout
                        (= :unknown verdict)                 :unknown
                        :else                                :complete)})

      (model models)
      (let [opts (solve-options read)
            {:keys [status costs answer-sets answer-set-costs]} (solve context opts)
            ;; a stopped one-set solve that found no set answers one empty set
            sets (when-not (and (= 'model directive) (#{:interrupted :unknown} status)) answer-sets)]
        (assoc (listed-sets (sort-by first (map vector (map #(instances arg %) sets)
                                                (concat answer-set-costs (repeat nil))))
                            (if (= 'models directive) (dec (long (:limit opts))) 1)
                            room)
               :status status :costs costs))

      (brave cautious)
      (let [{:keys [status costs consequences]} (solve context (solve-options read))]
        (assoc (listed :answers (instances arg consequences) room)
               :status status :costs costs)))))

(defn- read->wire
  "One entry of the result.  `:proven` is true when the read ran to its end."
  [{:keys [line directive arg context]} {:keys [status costs] :as found}]
  (let [why (if (and (= 'truth directive) (= :unknown status))
              "Neither the sentence nor its negation was derived."
              (note directive status))]
    (cond-> (merge {:line      line
                    :directive (name directive)
                    :pattern   (pr-str arg)
                    :context   (str context)}
                   (dissoc found :costs)
                   {:status (name status)
                    :proven (contains? proven-statuses status)})
      (seq costs)        (assoc :costs (vec costs))
      why                (assoc :note why)
      (:truncated found) (assoc :omitted "The list is cut; narrow the pattern or ask for fewer."))))

(defn- fact-count ^long [{:keys [answers answer_sets]}]
  (long (reduce + (count answers) (map (comp count :facts) answer_sets))))

(defn- answer-reads
  "Every read answered in order, or the refusal of the first the engine refuses."
  [kb reads deadline]
  (let [solve (memoize (fn [context opts] (solve! kb context opts deadline)))]
    (loop [out [], room (long (:max-facts limits)), rs (seq reads)]
      (if-not rs
        {:reads out}
        (let [read  (first rs)
              found (if (pos? (remaining-ms deadline))
                      (try (answer kb solve deadline room read)
                           (catch TimeoutException _ {:status :timeout})
                           (catch clojure.lang.ExceptionInfo e
                             (case (:type (ex-data e))
                               :budget-exhausted {:status :timeout}
                               (:solver-failed :solver-unavailable)
                               (refusal "solver_failed" (:line read)
                                        "the solver ended without an answer")
                               (refusal "invalid_program" (:line read)
                                        (str "#" (:directive read) ": " (ex-message e))))))
                      {:status :not-run})]
          (if (:mcp-error found)
            found
            (recur (conj out (read->wire read found))
                   (- room (fact-count found))
                   (next rs))))))))

;; ---- running ---------------------------------------------------------------

(defonce ^:private ^Semaphore slots (Semaphore. (int (:concurrent limits))))

(defn- run-on-fork
  "Store and answer `program` on a fork of `base-kb`, closed before this returns."
  [base-kb {:keys [entries reads]}]
  (let [kb (v/fork base-kb)]
    (try
      (let [deadline (+ (System/nanoTime) (* 1000000 (long (:run-ms limits))))]
        (add-clock! kb deadline)
        (or (store! kb entries deadline)
            (answer-reads kb reads deadline)))
      (catch TimeoutException e (refusal "timeout" (ex-message e)))
      (finally (v/close! kb)))))

(defn- unexpected
  "The refusal for a throw no step expects.  It names the class and not the message, which
  can hold a path or a command line of this server."
  [^Throwable t]
  (refusal "server_error" (str "the run ended with " (.getName (class t)))))

(defn- run-in-slot
  "`run-on-fork` on a thread of its own, holding one of `slots` until that thread ends."
  [base-kb program]
  (if-not (.tryAcquire slots)
    (refusal "busy" (str (:concurrent limits) " programs are running; send this one again later"))
    (let [work (try (future (try (run-on-fork base-kb program)
                                 (catch Throwable t (unexpected t))
                                 (finally (.release slots))))
                    (catch Throwable t (.release slots) (throw t)))
          r    (deref work (:wait-ms limits) ::late)]
      (if (= ::late r)
        (do
          ;; an interrupt ends a wait on the solver process, which kills that process; a
          ;; computation reads no interrupt and runs to its end
          (future-cancel work)
          (refusal "timeout" (str "the program did not finish inside " (:wait-ms limits)
                                  " ms. A constraint joining several choices over many"
                                  " facts does this.")))
        r))))

(defn run-program
  "Run the run-file text `text` and answer `{:reads [read …]}`, or a refusal map
  (`:mcp-error`).  Never throws.  Nothing the program states outlives the call."
  [text]
  (try
    (cond
      (not (string? text))
      (refusal "invalid_program" "program must be a string holding the text of a run file")

      (> (count text) (long (:max-chars limits)))
      (refusal "over_limit" (str "program is " (count text) " characters, over the limit of "
                                 (:max-chars limits)))

      :else
      (let [program (read-program text)]
        (if (:mcp-error program)
          program
          (let [base (or (:base program) 'core)
                kb   (deref (start-base! base) (:wait-ms limits) ::loading)]
            (if (= ::loading kb)
              (refusal "base_loading" (str "#base " base " is still loading on this server; send the program again"))
              (run-in-slot kb program))))))
    (catch Throwable t (unexpected t))))
