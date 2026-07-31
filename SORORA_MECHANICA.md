# Sorora Mechanica

An Android agent console grown inside a Termux fork.

The thesis in one line: **an agent that lives in your pocket, owns a real POSIX
userland, pays as little as possible for thinking, and can rewrite itself.**

---

## 1. Why this substrate

This repository is a Termux fork. That is not incidental — it is the whole reason
the design works.

| What Termux already gives us | What Sorora does with it |
|---|---|
| A full Linux userland unpacked into app-private storage | The agent gets real tools: `git`, `curl`, compilers, `sqlite3` |
| `terminal-emulator` + `terminal-view` as standalone libs | The agent and the human share one terminal surface |
| JNI PTY subprocess spawning (`termux.c`) | The agent runs processes and reads their output as a first-class sense |
| An on-device toolchain | **Self-modification without a build server** |

That last row is the load-bearing one. An Android app normally cannot compile new
code for itself. With a bootstrapped userland it can: source → `ecj` → `d8` → DEX →
`DexClassLoader`. The agent extends itself at runtime, on the phone, offline.

## 2. Language policy

Kotlin for everything on the JVM side. C for JNI where a native library is genuinely
required (the existing PTY layer, QuickJS, `sqlite-vec`, `llama.cpp`).

**No Python.** **No Rust.** These are not stylistic preferences — they are
supply-chain and footprint decisions. Python drags an interpreter and a package
manager into a security-sensitive app; Rust's toolchain does not host comfortably on
a phone and buys us little that C plus a memory-safe JVM does not already cover.
Where a component would conventionally be written in either, it is written in Kotlin
or C instead, or it is not written.

## 3. The organism

Sorora is structured as a five-layer cybernetic loop, inherited from ANALGAPES
(`gravermistakes/gapage`). Layers are not packages-by-another-name; they are
*phases of a cycle*, and every transition between them is witnessed.

```
   ┌──────────────► PERCEPTION ──────────────┐
   │              (ingest, retrieve)         │
   │                     │                   │
   │                     ▼                   │
GOVERNANCE          COGNITION            METACOGNITION
(policy, gates,    (route, plan,        (cost accounting,
 capability,        infer)               self-evaluation)
 witness)                │                   ▲
   │                     ▼                   │
   └──────────────    ACTION    ─────────────┘
                  (tools, effects)
```

- **PERCEPTION** — integrations, terminal output, RAG retrieval, sensors.
- **COGNITION** — the inference router and planner. This is where money gets spent,
  so this is where the cost discipline lives.
- **ACTION** — tool invocation and effects on the world.
- **METACOGNITION** — did that work, what did it cost, which module is underperforming.
- **GOVERNANCE** — capability grants, self-modification gates, the witness chain.

### The witness chain

Every layer transition appends one record:

```
h_n = H( h_{n-1} ‖ layer ‖ timestamp ‖ H(payload) )
```

Append-only, tamper-evident, queryable from the Ledger tab. This is KEEL from
ANALGAPES, ported to Kotlin. The digest is pluggable and defaults to SHA-256 for
uniform availability from API 21; SHA3-256 is used where the platform provides it.

The chain is not decoration. It is what makes self-modification safe to allow: every
proposal, every grant, every compile, every load is on the record, and the record
cannot be quietly rewritten.

## 4. Cost discipline: the inference ladder

The expensive thing about an agent is thinking. Sorora treats provider selection as
a routing problem over a cost-ordered ladder, and every request takes the cheapest
rung that can actually do the job.

| Tier | Marginal cost | What it is |
|---|---|---|
| `LOCAL` | zero | On-device GGUF via `llama.cpp` (C++/JNI) |
| `WEB_SESSION` | zero | A `WebView` driving a provider's own chat UI on your logged-in session |
| `FREE_API` | zero until quota | Free-tier API keys |
| `PAID_API` | metered | Frontier models, billed per token |

**Bootstrapping** is the specific move that makes this more than a price table. The
cheap rungs are used to *build the app's own capability*: generating modules,
computing embeddings, indexing corpora, drafting and testing its own code. Paid
frontier inference is reserved for work that demonstrably needs it — and the router
learns which of those two categories a given task shape falls into, because
METACOGNITION records the outcome of every routing decision.

Two multipliers sit in front of the ladder:

- **Exact cache** — identical request, replayed response, zero tokens.
- **Semantic cache** — a request whose embedding is within ε of a previous one is
  served from the previous answer, gated on a similarity floor that METACOGNITION
  tunes against observed regret.

A note on `WEB_SESSION`, stated plainly: it automates a browser session you are
already logged into, on an account you own. Provider terms differ on whether that is
permitted, and some prohibit it. The tier is **off by default and opted into
per-provider**, so the choice is explicit and yours rather than a default the app
made for you.

## 5. RAG of RAGs

Not one index — a federation of indexes with a retriever over the retrievers.

Every source is its own `Corpus`: each git repo, each Discord guild, each Matrix
room, each subreddit, the terminal scrollback, the module source tree, the witness
chain itself. A corpus owns its embeddings *and* its property graph.

Retrieval fuses two independent notions of relatedness.

### Semantic — "means the same"

Standard dense retrieval: cosine over embeddings, stored in SQLite via `sqlite-vec`.

### Isomorphic — "is shaped the same"

Two things can be deeply related with near-zero lexical or semantic overlap because
their *structure* corresponds. A bug pattern in one repo and a bug pattern in
another may share no vocabulary but have identical call-graph motifs. A Discord
thread's reply tree and a GitHub issue's discussion tree can have the same
topology, and that topology is often the thing that predicts how the conversation
resolves.

Implementation is Weisfeiler–Lehman structural hashing:

1. Each corpus builds a property graph alongside its vector index.
2. Each node gets a WL hash at depth *k* — an iterative canonical refinement of its
   *k*-hop neighborhood. Nodes whose *k*-hop neighborhoods are isomorphic collide by
   construction.
3. Isomorphic retrieval is then a hash join on WL labels, re-ranked by an
   approximate graph edit distance.

This is cheap enough for a phone: WL hashing is `O(k·|E|)`, and lookup is an indexed
equality join. No subgraph-isomorphism search at query time.

### Fusion

```
score = α · semantic + (1 − α) · isomorphic
```

α is a slider in the Mind tab, not a constant buried in a config file, because the
right blend is task-dependent and the human usually knows which one they meant.

Corpus routing — deciding *which* indexes to even query — uses a per-corpus
descriptor (centroid embedding plus a WL-hash histogram), so a query about graph
topology reaches the corpora that have interesting topology, and a query about
prose reaches the ones that have prose.

## 6. Modules and self-modification

Two tiers, chosen by how much power the module needs.

**Tier 1 — soft modules (QuickJS).** JavaScript, hot-loadable, sandboxed, no compile
step. The interpreter is C via JNI. Capability-gated: a module declares what it
needs in its manifest and receives *only* that. Iteration is instant, which is what
makes self-modification practical rather than theoretical.

**Tier 2 — hard modules (DEX).** Kotlin or Java compiled on-device through the
Termux userland (`ecj` → `d8`) and loaded with `DexClassLoader`. Full JVM power,
full platform access, correspondingly heavier gate.

### The self-modification loop

```
COGNITION proposes  →  GOVERNANCE gates  →  compile  →  witness  →  load  →
METACOGNITION evaluates  →  keep or roll back
```

The gate policy:

- Tier-1 module, no new capabilities → auto-approve, witnessed.
- Any new capability grant → human decision.
- Tier-2 (DEX) → human decision, always.

Rollback is cheap because every module version is content-addressed and the witness
chain records which version was live when.

## 7. Secrets

Keys never live in a field, a log, or a module's address space.

- Hardware-backed AES-GCM via the Android Keystore.
- Access is scoped: `vault.withSecret(key, grant) { bytes -> ... }` — a module gets a
  borrowed buffer inside a closure, never a value it can retain.
- Grants are capability-scoped and expiring; the Vault tab shows which module holds
  which grant and revokes with one tap.
- A `Redactor` sits in front of every log sink and every outbound inference request,
  so a secret cannot leak by being pasted into a prompt.

## 8. Integrations

Five platforms, each an `Integration` that is also a `ToolProvider` — so connecting
an account does not just light up a tab, it extends the agent's tool vocabulary.

| Platform | Surface |
|---|---|
| GitHub | issues, PRs, contents, commits, code search |
| GitLab | issues, MRs, files, pipelines; self-host base URL |
| Discord | bot REST + gateway WebSocket |
| Discord Dev Portal | applications, bot config, slash-command registration |
| Reddit | listings, comment trees, submit, reply, vote |
| Matrix | login, `/sync` loop, messages, room state (E2EE seam left explicit) |

The Discord developer surface gets its own tab (**Bot Lab**) because administering a
bot from a phone — editing slash commands, redeploying, flipping install params — is
a thing you actually want to do from a couch, and no existing app does it well.

## 9. Module layout

```
terminal-emulator   (existing) VT/xterm engine + PTY JNI
terminal-view       (existing) Android View over a TerminalSession
termux-shared       (existing) constants, settings, plugin infrastructure
app                 (existing) the Termux app

sorora-core         organism, layers, witness chain, capabilities, tool contracts
sorora-vault        Keystore-backed secret storage, grants, redaction
sorora-inference    provider ladder, router, caches, cost ledger
sorora-rag          corpora, vectors, property graph, WL hashing, fusion
sorora-modules      QuickJS host, DEX host, self-modification pipeline
sorora-net          the five platform integrations
sorora-app          Compose UI: the eight tabs
```

Dependencies point downward only. `sorora-core` depends on nothing but Kotlin
stdlib and coroutines, which keeps the contracts honest and the layer testable
without an emulator.

## 10. The eight tabs

| Tab | What it is |
|---|---|
| **Console** | The agent conversation. Tool calls and witness events render inline. |
| **Terminal** | The real terminal, via `TerminalView`. Shared with the agent. |
| **Forge** | Module browser and editor. Compile and hot-load. Self-modification lives here. |
| **Vault** | Secrets. Shows grants, never values. |
| **Nets** | The five integrations: connection, health, account switching. |
| **Bot Lab** | Discord application/bot developer console. |
| **Mind** | RAG. Corpus list, query bar, the semantic ⇄ isomorphic slider. |
| **Ledger** | The witness chain, filterable by layer, with an integrity indicator. |

## 11. Status

Scaffold. Contracts and core mechanisms are real and compile; integrations and UI
are structurally complete with stubbed transport in places. Nothing here has been
run on a device yet. See `git log` for what landed when, and the Ledger design for
what the app will say about itself once it runs.
