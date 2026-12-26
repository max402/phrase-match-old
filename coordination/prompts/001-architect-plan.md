You are the ARCHITECT of PhraseMatch. A coordinator (Claude) runs you; two coding workers implement your tasks. Your job now: produce the PoC plan and an implementation backlog split into small tasks. Do NOT write application code in this step.

## Product
PhraseMatch is a cross-lingual idiom-equivalence app: the user types a phrase/idiom in their native language and gets the closest idiomatic analogues in target languages, each with meaning, register/usage notes, an example sentence, false-friend warnings, and a short origin note.

Reference quality of a good answer (from a real session; Russian → German + English):
- Input "Закручивание гаек" → meaning "tightening control: stricter rules, harsher discipline".
  German: "die Daumenschrauben anziehen" (closest in tone, example sentence), "die Zügel straffer ziehen" (softer), neutral noun "Verschärfung".
  English: "to tighten the screws" (near word-for-word), "a crackdown / to crack down on", "to tighten the reins".
  Origin note comparing images (thumbscrew torture device vs. machine nuts); opposite "ослабить гайки" → "die Zügel lockern" / "loosen the reins".
- Input "копаться в грязном белье" → German "in fremder schmutziger Wäsche wühlen", English "dig into someone's dirty laundry", plus warning that "air one's dirty laundry" is a false friend (= выносить сор из избы).
So a result card = source phrase + language, meaning, per target language a ranked list of variants {phrase, closeness/register note, example}, usage/false-friend notes, origin note.

## Context and decisions
1. Long-term architecture decided in July 2026 (private wiki, read-only for you at /Users/max/IdeaProjects/phrase-match/phrase-match-llm-wiki/wiki/ — start with index.md, architecture-overview.md, mvp-delivery.md, knowledge-model.md, lookup-pipeline.md, product-scope.md, backend-architecture.md). Summary: Android-first KMP/Compose client, Spring Boot/Kotlin modular monolith, PostgreSQL + pgvector relational knowledge graph, LLM behind provider adapters, semantic SSE streaming, store-before-generate (reuse stored cards before calling a model), OCI hosting. Do NOT modify anything in that wiki and do not run its ingestion workflow.
2. NEWER direction from Maxim (Dec 2026, overrides the client choice above): start web-first, and the first PoC client is a **macOS app**:
   - global hotkey opens a small popup while the user writes in any editor;
   - user types a native phrase (e.g. Russian) and gets target-language variants (e.g. German, English) with explanations, target ~1 second to first useful result (streaming ok);
   - lookup history is browsable;
   - result cards are editable by the user (corrections persist).
3. Reconcile: keep the July decisions where they do not slow the PoC (e.g. backend stack, store-before-generate, card data model, provider adapter), and state explicitly where the PoC deviates and why.

## Environment facts (Maxim's Mac, where workers run)
- Swift 6.4 with Command Line Tools only — NO full Xcode (xcodebuild unavailable). A macOS app must build with SwiftPM (`swift build`, `swift test`) or you must list "install Xcode" as a decision for Maxim.
- JDK 21, no global Gradle (use Gradle wrapper), Node 24, Python 3.15, Docker, PostgreSQL 18 client.
- Workers are local LLM coding agents (Claude Code against local models): competent but weaker than you. Worker 1 "flash" is smarter/slower — give it the harder tasks; worker 2 "qwen" is faster — give it well-specified, contained tasks. Each task runs in its own git worktree on its own branch based on `main`, must include tests, and must be completable in one sitting (roughly 1–4 hours of human work).
- Repo is currently nearly empty (README, AGENTS.md, wiki submodule). You are in the `main` integration worktree.
- LLM provider/API key for the backend is NOT yet decided — design a provider adapter with a deterministic fake/stub provider so everything is testable offline; list provider choice as a decision for Maxim.

## Deliverables (write these files in the current directory, then stop)
1. `docs/plan/poc-plan.md` — PoC goal and exit criteria, system diagram (mermaid), component list, tech choices with rationale, card data model / JSON schema, API contract (endpoints + streaming events), latency strategy for ~1s, repo layout (monorepo dirs), testing strategy, explicit deviations from the July architecture, risks.
2. `docs/plan/decisions-for-maxim.md` — the strategic decisions Maxim must make, each with options, your recommendation, and what is blocked until decided. Keep it readable in under 15 minutes.
3. `docs/backlog/BACKLOG.md` — ordered task table: ID, title, worker (flash/qwen), depends-on, status (ready/blocked), short description. Mark the first wave so that at least two tasks can start in parallel right now with no unresolved decisions (one for flash, one for qwen), and they must not touch the same files.
4. `docs/backlog/tasks/T-NNN-<slug>.md` — one file per task with: Goal, Context (which plan sections to read), Exact scope (files/dirs to create or change), Out of scope, Acceptance criteria (checklist), How to test (exact commands that must pass), Branch name `task/T-NNN-<slug>`, Definition of done (tests pass, commit on the branch with message "T-NNN: ...").
Aim for roughly 12–20 tasks covering the PoC. The first tasks should create the repo skeleton and the build/test commands others rely on.

Finish with a short summary on stdout: files written, first-wave tasks, top 3 decisions for Maxim.
