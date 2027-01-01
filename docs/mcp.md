# The MCP server

**Covers:** `vaelii.agents.mcp.*` — a Model Context Protocol server over a Vaelii KB:
sessions, forks, the seven verb tools, the two transports, and the audit journal.
**Not here:** the model-provider clients and the generated KB read tools
([llm.md](llm.md)), which a model-calling agent uses instead of, or beside, this server.
**Assumes:** the engine's model ([README](https://github.com/vaelii/vaelii#the-model)).

## What it is

An [MCP](https://modelcontextprotocol.io) server that gives a client — an editor, an
agent runtime, anything that speaks MCP — write access to a Vaelii knowledge base through
seven tools. Six are verbs an authenticated principal calls against its own fork, and the
seventh, `run`, runs a whole program on a KB made for the call. Unlike
`vaelii.agents.tools` (generated read-only tools dispatched through the engine's op
table), this server's verbs write: `assert` and `unassert` change belief state, under a
durable audit journal and a security-authority registry that can revoke a principal
mid-session and have that revocation fence a write already in flight.

| namespace | what it holds |
|-----------|---------------|
| `vaelii.agents.mcp.verbs` | the seven verb tools (`assert`, `unassert`, `unassert_handle`, `query`, `argue`, `matching`, `run`), their MCP tool schemas, and the fail-closed dispatch table |
| `vaelii.agents.mcp.program` | what `run` does: reading the program, its refusals, the KB it runs on, its bounds and its answer |
| `vaelii.agents.mcp.dispatcher` | transport-neutral JSON-RPC dispatch, the audit-sink protocol and its durable `JournalAuditSink`, and effect fencing |
| `vaelii.agents.mcp.session` | the session/fork/authority registry: one atom, commit-before-ack persistence, lease expiry |
| `vaelii.agents.mcp.audit` | pure v1 audit-record construction, validation, normalization and hashing — no I/O ([audit-journal-v1-design.md](audit-journal-v1-design.md)) |
| `vaelii.agents.mcp.config` | the EDN server-config reader: bearer-token fingerprints to principal/fork identity |
| `vaelii.agents.mcp.transport` | the stdio JSON-RPC 2.0 loop |
| `vaelii.agents.mcp.http-transport` | the Streamable HTTP transport (`/mcp`) and a raw-operation route (`/op`) |
| `vaelii.agents.mcp.overlay` | an optional directory of extra `.clj`/`excepts.edn` knowledge loaded into the base KB at server start |
| `vaelii.agents.mcp.server` | the production `-main` entry point: startup ordering, custody checks, and wiring |
| `vaelii.agents.mcp.argue` | a standalone four-valued (`:true`/`:false`/`:unknown`/`:contradiction`) epistemic query over ground assertions, independent of the verb of the same name, which calls `vaelii.core/argue` directly |
| `vaelii.agents.mcp.kb-utils` | small `vaelii.core` helpers the overlay loader needs |

## Running it

```sh
clojure -M -m vaelii.agents.mcp.server --config config.edn --port 3000
```

A minimal `config.edn`:

```clojure
{:state-dir "state"
 :forks-dir "forks"
 :principals
 {"alice" {:token-sha256 "<sha-256 hex of alice's bearer token>"
           :fork-id      "alice"
           :lifecycle    :durable}}}
```

`:state-dir` is always required (durable authority — revocations and fork metadata —
persists there even for an all-leased config); `:forks-dir` is required once any
principal's `:lifecycle` is `:durable`. `VAELII_AUDIT_DIR` (an absolute, symlink-free path
outside `/tmp` and disjoint from `:forks-dir`/`:state-dir`) must name the audit journal's
directory; production refuses to start without it.

Two or more principals may name the same `:fork-id`: they then share one forked KB,
each write server-recorded with its own acting principal
([mcp-shared-fork-proof.md](mcp-shared-fork-proof.md)). The first principal to name a
fork fixes its `:lifecycle`/`:lease-ttl-ms`; a later principal naming the same fork with a
different shape is refused at config-read time.

## The seven verbs

| tool | reads or writes | what it does |
|------|------------------|--------------|
| `assert` | write | store a sentence in a context, capped at `:default` strength |
| `unassert` | write | except every visible sentex matching a sentence from a context |
| `unassert_handle` | write | except one sentex by its handle |
| `query` | read | answer a goal (a sentence, or a vector for a conjunctive query), optionally with its inference justification |
| `argue` | read | the four-valued epistemic verdict for a ground (closed) goal |
| `matching` | read | stored, believed sentexes matching a single literal pattern — no inference, no subtype expansion |
| `run` | neither, on the fork | run a program on a KB of its own and answer its reads ([Running a program](#running-a-program)) |

A sentence, goal, context or pattern argument is a JSON string holding an **EDN**
s-expression (`"(dog ?x)"`), read with `clojure.edn/read-string` — never `read-string` —
so a client's output cannot execute code. A write verb additionally re-derives, ahead of
the write, every predicate the sentence would actually store under (rule surfaces, `ist`
nesting, `exceptWhen` peeling, `forall` desugaring) and refuses an undeclared one before
anything is stored; see the "Reaching into the engine" note below.

A result's wire shape is a JSON object serialized from the verb's result map; an error is
`{"isError": true, "content": [{"type": "text", "text": "{:code ... :error ...}"}]}`.
Every stored-claim node in a justification tree carries a server-recorded `:provenance`
(`{:creator :asserted_at}`), read from the fork, never trusted from the caller.

## Running a program

`run` takes one argument, `program`: the text of a **run file** (`.vae`), the format
`lein cli run` reads (the engine's
[operations.md](https://github.com/vaelii/vaelii/blob/main/docs/operations.md#run-files)).
The server stores the program's forms in a KB made for the call, answers the program's
reads, and drops the KB. The caller's fork is neither read nor written, so a program states
every fact it needs. The audit journal records a `run` as a read, with effect `none`.

```clojure
#context CxJobs
(worker Ann) (worker Bob) (job Paint) (job Mow)
(costOf Ann Paint 1) (costOf Ann Mow 3) (costOf Bob Paint 2) (costOf Bob Mow 2)
(set/assumptionRule (implies (and (worker ?p) (job ?t)) (does ?p ?t)))
(asp/atLeast 1 ?p (does ?p ?t))
(asp/atMost 1 ?t (does ?p ?t))
(asp/minimize 1 ?w (and (does ?p ?t) (costOf ?p ?t ?w)))
#model (does ?p ?t)
```

```clojure
{:reads [{:line 8 :directive "model" :pattern "(does ?p ?t)" :context "CxJobs"
          :answer_sets [{:facts ["(does Ann Paint)" "(does Bob Mow)"]}]
          :costs [3] :status "optimum" :proven true :truncated false}]}
```

The engine's [solving.md](https://github.com/vaelii/vaelii/blob/main/docs/solving.md)
documents the choice, constraint and objective forms.

### The answer

`:reads` holds one entry per read directive, in program order.

| key | holds |
|---|---|
| `:line`, `:directive`, `:pattern`, `:context` | the read, as the program wrote it |
| `:answers` | the facts a `#show`, `#brave` or `#cautious` read found |
| `:answer_sets` | the answer sets of a `#model` or `#models` read, each `{:facts [...]}`, with `:cost` when the solver gives one per set |
| `:verdict` | a `#truth` read's `true`, `false`, `unknown` or `contradiction` |
| `:costs` | the cost per objective level, highest level first, when the solve has one |
| `:status` | the engine's word for how the read ended |
| `:proven` | true when the read ran to its end: the `:status` is `complete`, `optimum`, `sat` or `unsat` |
| `:truncated` | true when the list is cut at a size limit, which `:proven` says nothing about |
| `:note` | what a `:proven` of false means for this read |

A solve the limit stopped has the status `best-effort` and holds the best answer found.
**That answer satisfies every constraint and is not proven best.** A `#truth` read that
answers `unknown` has `:proven` false, since `argue` does not report whether a rule chain
was cut at the depth bound. On a server with no solver, a solve read has the status
`no-backend` and its `:note` says so; `#show` and `#truth` still answer. An operator
installs clasp, or names a clingo executable with `VAELII_CLASP_BIN`.

### Writing a program the solver can prove

A solver proves an optimum by ruling out every cheaper answer, so the same problem can be
provable in one formulation and not in another. These are four formulations of one
12-city round trip, with the same prices and the default limits. The best trip costs 941.

| formulation | best found | proven |
|---|---|---|
| each city is given a stop number | 1,106 | no |
| the legs are chosen directly, and a rule derives which cities the trip reaches | 1,100 | no |
| the mirror-image trip is also ruled out | 1,044 | no |
| the cost every trip must pay is also subtracted, and only the rest is minimized | 941 | yes, in about 0.1 s of solving |

- **Choose the thing that has the cost.** A leg has a price, so a choice of legs puts each
  price on one choice. A stop number puts it on a pair of choices.
- **Rule out answers that are the same answer.** A round trip read backwards costs the
  same. A constraint that orders the first and last city forbids one of the two.
- **Subtract what every answer pays.** Every trip leaves each city once, so take the
  cheapest departure off all of a city's departures, then the cheapest arrival off all of
  its arrivals. State the remainders as the facts `asp/minimize` reads. The cost the read
  reports is then the remainder: here 232, and 709 was subtracted. Add the two for the total.

### What a program may not do

A refusal is the verbs' error map, and its message names the program's line when the
refusal is about one.

| code | the program |
|---|---|
| `include_refused` | holds an `#include`, which names a file on the server. It is refused before any file is opened, and the path is not repeated |
| `imperative_refused` | holds a `do/` form. `assert` runs one rather than storing it, and its solves take no limit from the program |
| `expt_refused` | holds `expt`. A whole-number exponent is a count of multiplications, and nothing interrupts them |
| `over_limit` | is over the size limit, or names a `#solve` bound that is over its ceiling or 0 |
| `no_read` | holds no read |
| `invalid_program` | does not read, or holds a form or a read the engine refuses |
| `timeout` | did not finish storing, or did not finish at all |
| `solver_failed` | reached a solver that ended without an answer |
| `busy`, `base_loading` | is well-formed, and may be sent again |

The program's text is EDN, so reading it runs no code. At engine 0.35.0 no asserted form
reaches the host: `evaluate` computes over a fixed table of arithmetic operators, a
`defnIff` condition expands into rules, and a solve starts the operator's solver with
arguments the program sets only through the checked `#solve` options.

### Bounds

`vaelii.agents.mcp.program/limits` holds the numbers.

| bound | value |
|---|---|
| program text | 200,000 characters |
| storing and every read, together | 30 s |
| storing one form and what it derives | 8 s, within the 30 |
| one solve | `VAELII_ASP_TIME_LIMIT` or 30 s, the smaller, and `VAELII_ASP_SOLVE_LIMIT` conflicts |
| rule depth of a `#show` or `#truth` | 64 |
| answer sets listed | 100, or the `#solve` map's `:limit` up to 1,000 |
| facts listed over the whole result | 5,000 |
| programs running at once | 2 |
| the caller's wait for a running program | 45 s |

A `#solve` map may name a smaller `:time-limit` or `:solve-limit`. It is refused for a
larger one, and for 0, which lifts the limit.

**Two parts of a run read no clock.** The first is the last step of grounding a solve,
which joins choices to each other: a constraint over three choices of 150 facts builds
about 3.4 million combinations. The second is the rollback of a form that was stopped.
Neither can be interrupted, and the memory of the first is not bounded either. The caller
is answered `timeout` at 45 s, and the run keeps one of the two slots until it ends. Two
such runs make `run` answer `busy`; the other verbs are not held. Joins over facts do stop
at the clock, and when the heap is nearly full.

### The KB a program runs on

`#base` names `core` (the default), `upper` or `starter`. The server loads each base once,
in memory, and each run takes a fork of it with a store of its own. A fork of `core` was
made in about 1 s where loading `core` took 29 s, on a box at load 32. The server starts
loading `core` when it starts. The first program to name another base starts that load, and
is answered `base_loading` if the load takes over 45 s.

The server writes no base to disk, and does not call `vaelii.host.run/base-kb`, which
keeps a dump of each base under `<java.io.tmpdir>/vaelii-run-dump`. That path is fixed and
its parent is often writable by every local user, so another user could put a dump there
for the server to import. At engine 0.35.0 a process running the engine from its jar also
writes no dump, so each `base-kb` call there loads the base again. One load per process
serves every run.

The program's text is written to a file only its owner can read, at a fresh name, because
the engine's reader takes a path. The file is deleted before the program runs.

## Transports

**Stdio** (`vaelii.agents.mcp.transport/start-stdio!`): newline-delimited JSON-RPC on
stdin/stdout, authentication by `VAELII_TOKEN` or the `initialize` call's `_meta.token`.

**Streamable HTTP** (`vaelii.agents.mcp.http-transport`): `POST`/`DELETE`/`GET` on `/mcp`
(MCP Streamable HTTP), bearer-token authentication against `config.edn`, an `Origin`
allowlist, and a bounded request body. `POST /op` is a narrower raw-operation route for a
client that only needs to add facts: `{:op :edit :args [{:add [[sentence context] ...]}]}`
goes through the same `assert` verb, on an ephemeral session, so audit, write-fencing and
provenance recording apply exactly as on `/mcp`.

## Audit and authority

Every call — successful, refused, or denied before authentication — leaves a durable
`Attempt` and `Completion` record in an append-only, fsync'd, process-locked JSONL
journal (`vaelii.agents.mcp.dispatcher/JournalAuditSink`); see
[audit-journal-v1-design.md](audit-journal-v1-design.md) for the full schema. Audit
unavailability fails closed: no verb runs without a durable `Attempt` first.

The session registry (`vaelii.agents.mcp.session`) holds one atom for sessions, revoked
principals, fork handles and metadata, and a monotonic generation counter. A write
acquires a generation permit at admission and checks it again at the mutation boundary,
under the same authority lock a revocation takes — so a principal revoked mid-request
either fences the write before it commits, or loses the race and its write commits
with a receipt that states exactly what happened, never a response that claims
both outcomes at once.

## Engine reach

`vaelii.agents.mcp.*` calls 32 engine functions, and reads one engine table, outside
`vaelii.core`: 27 are in `vaelii.impl.*` across eight namespaces, and six are in
`vaelii.host.*` across three. None is
required directly from `vaelii.agents.mcp.*`. Every call goes through one re-exporting
var in `vaelii.agents.engine`, so an engine change is repaired in one namespace (README,
"Reaching into the engine"). By owning namespace, with the caller:

| engine namespace | vars | called from, for |
|------------------|------|------------------|
| `vaelii.host.guard` | `require-token!`, `api-token`, `public-bind?` | `server`: the browser-bind token check, run before any fork store opens |
| `vaelii.host.run` | `run-directives` (the table), `read-run-file` | `program`: the directives a program may hold, and the reader of a run file |
| `vaelii.host.core-context` | `load-upper-files` | `program`: the `core` and `upper` bases |
| `vaelii.impl.caches` | `heap-critical?` | `program`: stops a run over a nearly full heap |
| `vaelii.impl.config` | `asp-time-limit`, `asp-solve-limit` | `program`: the ceilings a `#solve` map is held to |
| `vaelii.impl.io.text` | `form-spans`, `load-entries!` | `program`: the read that opens no file, and the loader |
| `vaelii.impl.resolution` | `substitute`, `unify` | `program`: a read's instances |
| `vaelii.impl.caches` | `register-cache` | `server`: registers the MCP request body limit with the daemon's bounded-state census |
| `vaelii.impl.io.text` | `read-forms`, `load-entries!` | `overlay`: the text-KB reader and loader, reused for overlay files |
| `vaelii.impl.naming` | `context?`, `literals` | `overlay` and `verbs`: context-argument checks; the predicate walk |
| `vaelii.impl.assert-entry` | `ist-parts`, `storage-context` | `verbs`: the predicate walk |
| `vaelii.impl.rules` | `soft-priority-surface?`, `cardinality-surface?`, `minimize-surface?`, `split-exceptWhen`, `inner-rule`, `expand-rule` | `verbs`: the predicate walk |
| `vaelii.impl.sentex` | `conjunction?`, `peel-exception-strength`, `forall?`, `desugar-forall-literal`, `defn-sentence?`, `rule-functor` | `verbs`: the predicate walk |
| `vaelii.impl.sentex` | `free-vars`, `sentex-handle` | `verbs`: ground-goal checks in `query`/`argue`; the `except` term `unassert` writes |
| `vaelii.impl.resolution` | `substitute`, `unify` | `verbs`: grounding a conjunctive answer's justification tree |

**The predicate walk.** Before `assert` stores a sentence, `verbs/asserted-predicate-uses`
lists every predicate the sentence would store under, and the context each one stores
in. It handles rule surfaces, `ist` nesting, `except`/`exceptWhen` peeling, `forall`
desugaring, and a decontextualized predicate's storage context. An undeclared predicate
is refused before anything is stored. 15 of the 33 vars exist only for this walk, and
the walk duplicates decisions the engine's own assert path already makes.

**Proposed `vaelii.core` entry point.**

```clojure
(vaelii.core/predicate-uses kb sentence context)
;; => a distinct seq of [predicate storage-context] pairs: every predicate
;;    (assert kb sentence context) would store under, and where.
;;    Reads only; stores nothing.
```

The engine's assert path computes these pairs itself, so this entry point would answer
from that code rather than from a copy. With it, `asserted-predicate-uses` becomes one
call, and the 15 walk vars leave `vaelii.agents.engine`. The other 18 are narrower:
`sentex-handle` already has a `vaelii.core` counterpart (`kb-utils` calls
`vaelii.core/sentex-handle`) and can move to it, and `free-vars`, `substitute` and `unify`
are general term operations a `vaelii.core` read could expose. The `guard`, `caches` and
`io.text` reaches serve a server process, not a verb, and can stay component-local. The
`run` reaches would leave with a `vaelii.core` call that reads a run file from text and runs
it under a clock.
