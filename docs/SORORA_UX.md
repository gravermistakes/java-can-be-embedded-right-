# Sorora Mechanica — UX Spec

Companion to `SORORA_MECHANICA.md`. That document specifies the organism; this one
specifies what a person holding the phone actually sees and does at each of the
eight destinations. Written for the implementer of `sorora-app/ui/` — every state
named here should have a corresponding branch in that screen's `UiState`.

Voice throughout the app: precise, a little severe, no exclamation marks, no
"Oops!". The app is not being cute about the fact that it can rewrite itself.

---

## 1. Screen-by-screen spec

Each screen below lists: **primary action** (the one thing the input bar / FAB /
button is for), **zero state** (first launch, before anything has happened), and
the other states that matter — **loading**, **error**, **partial**. Not every
screen needs all four; only the ones that apply are listed.

### Console — the conversation

- **Primary action:** send a message.
- **Zero state:** no transcript. Centered, not top-aligned — this is a phone, and
  an empty scrolling list at the top of the screen reads as broken, not as
  "waiting." A short instruction line, the input bar already focused. No
  onboarding carousel — one line is enough.
- **Loading (streaming):** the agent's turn renders incrementally as an in-progress
  row (see reasoning trace below), with a lightweight streaming indicator — not a
  full-row spinner, which would push the transcript around as it resolves.
- **Error:** a turn fails (model error, tool failure mid-turn). The failed turn
  stays in the transcript rather than vanishing — it's marked failed in place,
  with a retry action and, where relevant, an edit-and-resend on the user's prior
  message.
- **Partial:** a turn is interrupted (navigation away, connection drop) before it
  finishes. Distinct from error: the visible content is real, just incomplete. The
  row carries an "incomplete" marker rather than looking like a normal finished
  reply.
- **Row types:** user, agent, tool-call, witness-event are four *visually*
  distinct row kinds (alignment, accent, and density differ — not just color),
  because a user scanning a long transcript one-handed needs to tell them apart at
  a glance, not by reading.

**Reasoning trace (per agent turn) — the interaction to get right:**

Default state is **collapsed**. When collapsed, what stays visible is a single
summary chip between the streaming indicator and the agent's actual reply — e.g.
"4 steps · read repo, ran tests, drafted patch, re-checked" — never just a bare
"thinking" label with nothing to inspect. The chip is always present when a trace
exists; it never disappears once the turn resolves. Tapping it expands the trace
*inline*, pushing the transcript down (not a modal, not a bottom sheet) — reasoning
is part of the turn's record, not a side panel. Expanded, each step in the trace
renders as its own compact row, and tool-calls inside the trace reuse the same
tool-call row style as the main transcript, so a user learns one visual language
for "the agent did something" and it applies whether they're looking at the top
level or inside a trace. The trace never auto-expands, including on error — an
error surfaces on the collapsed chip itself (a marker, not the full trace forced
open), because forcing a wall of text open at the exact moment something went
wrong is the opposite of helpful.

### Terminal — the shared shell

- **Primary action:** type a command; switch session via the tab strip.
- **Zero state:** no sessions. Tab strip shows just a "new session" affordance, no
  empty terminal chrome underneath it.
- **Loading:** a new PTY is spawning. The new tab shows a spinner-in-place-of-title
  until the first prompt renders — sessions shouldn't be selectable mid-spawn.
- **Error:** the session's process exited. The tab gets a distinct "ended" mark
  (not just greyed out — greyed-out reads as "disconnected, will reconnect," this
  is terminal). Scrollback stays visible and frozen, with a bar at the bottom
  offering restart, not silent auto-restart.
- **Partial — the one specific to this screen:** the agent can write to the same
  PTY the human is looking at. Input that came from the agent needs a distinct,
  low-noise marker (a thin rule in the margin, not a chat bubble) so the human
  never has to wonder "did I just type that, or did the agent." This matters more
  here than anywhere else in the app — it's the one place agent and human actions
  are genuinely interleaved in the same byte stream.

### Forge — module browser and editor

- **Primary action:** compile & hot-load.
- **Zero state:** no modules installed. This is not treated as an empty list —
  it's an explanation of the two tiers (soft/JS, hard/DEX) with a "new module"
  affordance, because a first-time user needs to understand the tiers exist before
  the tier toggle on a module row means anything.
- **Loading:** compiling is multi-stage (source → validate → `d8` for Tier 2 →
  witness → load), and that's shown as a stepper, not a single spinner — a compile
  pipeline that might fail at any of several stages should say which stage it's in
  while it's running, not just "working."
- **Error:** compile failure. The build log pins above the editor pane, not in a
  toast that disappears. The module's *running* version is explicitly unchanged —
  the enabled toggle and version label keep showing the last-good version the
  whole time, so it's never ambiguous whether the broken code is live.
- **Partial:** a module is compiled and witnessed but blocked on a human decision
  — either it's Tier 2 (DEX), or it's requesting a new capability grant. Per the
  gate policy in the architecture doc, this is not optional friction to design
  around; it's a real state. The module shows an "awaiting approval" badge in
  place of the enable toggle, and it does not silently fall back to the old
  version — it's paused, visibly, until Governance answers.

### Vault — secrets, never values

- **Primary action:** revoke a grant.
- **Zero state:** no secrets stored. Framed as a fact, not an error — "nothing to
  leak" is a fine state for this screen to be in.
- **Error:** hardware-backed keystore unavailable or locked. This blocks the
  screen harder than a normal error state would — if the keystore can't be
  reached, no grant on screen can be verified as still valid, so the screen says
  that plainly rather than showing possibly-stale grant rows.
- **Partial — worth calling out at row level, not screen level:** a grant nearing
  its expiry gets a caution mark on that row. Not a separate screen state, but the
  one piece of "partial" information this screen needs to surface without being
  asked.
- **Never:** a secret's value, in any state, including error states and debug
  affordances. This is the one rule on this screen that has no exception.

### Nets — the five integrations

- **Primary action:** connect / reconnect / switch account.
- **Zero state:** all five platforms listed, all showing "not connected," each
  independently actionable. Five rows always render, connected or not — the
  platform list is not itself something that appears only once you've connected
  one.
- **Loading:** a given platform's row shows a connecting state during the
  handshake; the other four rows are unaffected and remain interactive.
- **Error vs. partial, and this screen needs both, distinctly:** *error* is a
  broken connection — auth expired, revoked, or never completed — with a reason
  and a reconnect action. *Partial* is a connected-but-degraded integration (rate
  limited, intermittent health-check failures) — a caution-level mark, not a
  reconnect prompt, because reconnecting a healthy-but-slow connection is the
  wrong fix and shouldn't be the only action offered.

### Bot Lab — Discord developer console

- **Primary action:** deploy the command set.
- **Zero state:** no application selected. The application picker is the only
  active element; the rest of the screen (bot settings, command builder) is
  visibly inert until a choice is made, not just hidden.
- **Loading:** deploy in flight. The command list becomes read-only for the
  duration — editing a command while a previous deploy is still resolving is how
  you get a mismatch between what the builder shows and what's live.
- **Error:** Discord rejects the deploy (bad schema, invalid option, scope
  conflict). The error attaches to the *specific command* that caused it, inline
  in the builder, not as a screen-level toast — the user needs to find the problem
  without re-deriving which of N commands broke.
- **Partial:** local edits that haven't been deployed yet. Every command that
  differs from the live version carries a small "pending deploy" mark, so the
  deploy button's effect is legible before it's pressed — this is the one screen
  in the app where "what will this button actually change" is otherwise opaque.

### Mind — RAG of RAGs

- **Primary action:** run a query.
- **Zero state:** no corpora indexed. The query bar is present but explains why
  it's disabled rather than just being greyed out with no explanation — a corpus
  comes from somewhere (a connected repo, guild, room), so the zero state should
  point at Nets/Forge as the place that changes, not leave the user stuck on this
  screen.
- **Loading:** a query is in flight. Previous results, if any, stay on screen
  (dimmed, not cleared) until new ones arrive — this screen should never flash to
  fully blank between queries.
- **Partial — the important one here:** corpora answer independently and at
  different speeds. Results render per-corpus as they arrive; the screen doesn't
  wait for the slowest index. A corpus still pending shows a small in-place
  spinner in its own results section, not a global loading state.
- **Error:** one corpus fails to respond (index corrupted, embedding backend
  down). That corpus's section shows an inline error chip; the rest of the results
  render normally. One dead index should never blank the whole query.

**The semantic ⇄ isomorphic slider — the interaction to get right:**

This is the one control in the app that encodes a piece of theory (Weisfeiler–
Lehman structural hashing, per the architecture doc) as something a person who has
never heard that term can operate correctly on instinct.

- **Left endpoint — "meaning."** Plain-language label: *finds things that say the
  same thing, even in different words.* This is the intuitive end; most users will
  never move off it, and that's fine.
- **Right endpoint — "shape."** Plain-language label: *finds things built the same
  way, even about a completely different topic.* One concrete example belongs in
  the UI itself, not just this doc — something like *"a bug in one repo shaped
  like a bug in another"* or *"a Discord thread that unfolded the same way a
  GitHub issue did."* Without an example, "shape" is too abstract to act on.
- **What changes as it moves:** results re-rank live as the slider is dragged —
  this should feel closer to a mixing-desk fader than a filter you set and then
  submit. Each result row carries a small tag indicating which side of the blend
  pulled it in ("meaning match" / "shape match" / both), so a user dragging toward
  "shape" can *watch* results with no vocabulary overlap with their query start
  climbing the list, and understand why.
- **Default position:** weighted toward semantic (roughly 70/30), not centered.
  Semantic is the mode people already have intuition for from every search box
  they've ever used; isomorphic is the thing this app does that nothing else does,
  and it's better discovered by dragging than defaulted into, where an
  unexplained fusion of the two would just look like noisy results.

### Ledger — the witness chain

- **Primary action:** filter by layer (PERCEPTION / COGNITION / ACTION /
  METACOGNITION / GOVERNANCE); scroll the chain.
- **Zero state:** nothing has run yet. States that plainly — an empty append-only
  log is not a broken screen, it's a true one.
- **Loading:** append-only and local, so this is closer to "new rows arriving"
  than a spinner state — new events entering at the top (or bottom — pick one and
  keep the newest end fixed at the reachable thumb zone, per the one-handed
  constraint below) with a brief entrance treatment, not a full-list re-render.
- **Error — chain-integrity indicator:** this is the one state on this screen
  that needs to be impossible to miss. If a recomputed hash doesn't match the
  recorded one, the indicator changes from a quiet "verified" state to a loud one,
  and it sits at the top of the screen, persistent, not buried in a per-row
  detail. Nothing else on this screen should visually compete with that indicator
  when it's in the failed state.
- **Row anatomy:** layer, timestamp, short hash, one-line summary — deliberately
  terse, because this is an audit surface, not a second transcript. Tapping a row
  can expand to the full payload; the row itself should stay scannable at a glance
  across a long scroll.

---

## 2. Layer color roles (naming pass)

Five names for the five organism layers, semantic rather than hue-based, since the
same role gets reused across Console (row accents by type) and Ledger (event rows
by layer) — a hue name (`amber`, `violet`) would tell the implementer nothing
about *when* to use it on a screen that has nothing to do with the original layer
table.

| Layer | Role name | Rationale |
|---|---|---|
| PERCEPTION | **Intake** | Everything entering the system from outside itself — integrations, terminal output, retrieved context. "Intake" names the direction (inward), not the content, so it still reads correctly on a Console row that's just a tool result coming back in. |
| COGNITION | **Deliberation** | The layer where the router, planner, and inference actually happen — and per the architecture doc, where money gets spent. "Deliberation" signals *thinking is occurring here*, which is exactly the moment a user most wants to see cost and reasoning-trace affordances attach. |
| ACTION | **Actuation** | Effects on the world — tool calls, side effects, anything that leaves the device or changes state outside it. Deliberately not "Action" itself, which is too close to generic UI language (buttons, actions in a menu) to survive being reused as a semantic role name. |
| METACOGNITION | **Reflection** | The system evaluating its own performance — outcome, cost, drift, whether a module is underperforming. Reads correctly both on a Ledger row *and* as a Console accent for "the agent noticing something about its own prior step." |
| GOVERNANCE | **Verdict** | Capability grants, self-modification gates, the witness chain's authority — the layer with the final, binding say. "Verdict" was chosen over "Policy" or "Gate" because those describe the *mechanism*; "Verdict" describes the *felt weight* of the layer, which is what a color role needs to carry at a glance. |

Recommendation for the implementer: keep these five names as the `ColorScheme`
extension's role names directly (e.g. as the identifiers themselves), not as
comments over hue-named tokens — the whole point is that "Verdict" should be
greppable and mean something on sight in both Console.kt and Ledger.kt.

---

## 3. Strings.kt content

Organized by screen. This is copy, not final key names — transcribe into
`Strings.kt` with whatever naming convention the rest of that file uses. Voice
throughout: precise, a little severe, no exclamation marks, no "Oops!".

### Tab labels

Console · Terminal · Forge · Vault · Nets · Bot Lab · Mind · Ledger

(If the IA recommendation in §4 is taken, the sixth bottom-nav label is **Control**
for the hub tab.)

### Empty / zero-state lines

| Screen | Line |
|---|---|
| Console | "No conversation yet. Say what you need." |
| Terminal | "No sessions running. Start one." |
| Forge | "No modules installed. The agent hasn't extended itself yet." |
| Vault | "No secrets stored. Nothing to leak." |
| Nets | "No integrations connected." |
| Bot Lab | "No application selected. Pick one to configure its commands." |
| Mind | "No corpora indexed. There's nothing to ask yet." |
| Ledger | "The chain is empty. Nothing has run yet." |

### Destructive-action confirmations

**Revoke a grant (Vault)**
- Title: "Revoke this grant?"
- Body: "{module} loses access to {secret} immediately. This can't be undone from here."
- Confirm: "Revoke" — Cancel: "Keep grant"

**Roll back a module (Forge)**
- Title: "Roll back {module}?"
- Body: "The running version reverts to {version}. The current version stays in history but stops executing."
- Confirm: "Roll back" — Cancel: "Keep current version"

**Disconnect an integration (Nets)** *(same severity class, worth including)*
- Title: "Disconnect {platform}?"
- Body: "Tools and context from {platform} stop working until you reconnect."
- Confirm: "Disconnect" — Cancel: "Stay connected"

### Error messages (mapped to the states in §1)

| Screen / state | Message |
|---|---|
| Console — turn failed | "This turn failed. {reason}" with actions Retry / Edit message |
| Console — turn interrupted | "This response was interrupted before it finished." |
| Terminal — session ended | "Session ended ({exit_code}). Restart it or keep the scrollback." |
| Forge — compile failed | "Compile failed at {stage}. The previous version is still running." |
| Forge — awaiting approval | "This module needs a capability grant before it loads. Waiting on Governance." |
| Vault — keystore unavailable | "Secure storage is unavailable. No grant can be verified until this resolves." |
| Nets — auth expired | "{platform} disconnected. Reconnect to restore this integration." |
| Nets — degraded | "{platform} is responding slowly. Health checks are failing intermittently." |
| Bot Lab — deploy rejected | "Discord rejected {command}: {reason}." |
| Mind — corpus failed | "{corpus} didn't respond. Other results are unaffected." |
| Ledger — integrity check failed | "Chain integrity check failed at {hash}. Stop trusting this record until this is resolved." |

---

## 4. IA sanity check — eight flat destinations is too many

Material 3 bottom navigation tops out around five items before it stops working
for a thumb, and this app is explicitly designed for one-handed phone use, not a
tablet IDE. Eight is a control panel, not a pocket console.

### Recommended: 5 in the bottom bar, 4 behind one hub tab

**Bottom nav (5):** Console, Terminal, Mind, Ledger, **Control**.

`Control` is a fifth destination whose body is a simple card grid to Forge,
Vault, Nets, and Bot Lab — one tap in, not a nested nav stack.

The split isn't arbitrary — it follows a real seam in the architecture doc.
Console, Terminal, Mind, and Ledger are the four screens touched *within* a single
working turn: talk to the agent, watch it work in a shell, ask its memory
something, check what it just did. Forge, Vault, Nets, and Bot Lab are touched
*between* working sessions, to change how the agent is configured — which
modules it's running, what it can access, which accounts it holds. That's a
genuine frequency difference, and the IA should reflect it rather than pretending
all eight get equal daily traffic.

**Tradeoff to watch:** Forge is nominally an "administrative" screen by that
logic, but it's also the self-modification surface — arguably the single
highest-stakes screen in the app. Putting it one tap behind a hub alongside
Vault/Nets/Bot Lab risks under-signaling how load-bearing it is. Mitigation: the
`Control` hub's card for Forge should surface state at a glance (e.g. "module
awaiting approval" as a badge on the card itself), so the extra tap doesn't also
mean extra latency in noticing something needs attention.

### Alternative: true flat 5, by merging concepts instead of hubbing screens

**Bottom nav (5):** Console (absorbs Mind — the semantic/isomorphic query surfaces
as a pull-up sheet invoked from the input bar, since a RAG query is usually made
*in service of* a conversation turn anyway), Terminal, Forge, **Access** (merges
Vault, Nets, and Bot Lab as three top-tabs within one screen — Secrets /
Connections / Bot Lab), Ledger.

This gets to a genuinely flat five with nothing ever two taps deep, which is a
real advantage over the hub approach. The cost is conceptual: Vault (custody),
Nets (connection health), and Bot Lab (a command builder) are not actually the
same *kind* of screen, just adjacent in the vague sense of "account-shaped," and
folding them into one screen with internal top-tabs risks that screen becoming a
junk drawer as each section grows. It also forces Mind's slider — a control this
doc argues should feel like a mixing-desk fader — into a transient sheet, which
cuts against giving it room to be manipulated deliberately.

**Recommendation stands with the hub**, unless the one-tap-everywhere property
turns out to matter more in practice than it looks like it should on paper.
