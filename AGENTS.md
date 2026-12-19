# AGENTS.md

Guidelines for coding agents working in `bus-info-bot`.

## Repository Layout

- `modules/lambda-ingest`: Scala 3.3 LTS + Scala.js serverless webhook ingestion Lambda (Cats Effect 3, Circe, MUnit). Compiled with `TpolecatPlugin` in `CiMode` (strict warnings treated as errors).
- `modules/polling-bot`: Legacy Telegram bot on Scala 2.13 (JVM, Cats Effect 3, http4s, fs2, Canoe, Circe, ScalaTest).
- `infra/`: Terraform stack for the serverless ingest resources.

## Coding Style & FP Idioms

Always prefer high-level, idiomatic functional programming and built-in library combinators over low-level manual plumbing, imperative control flow, or throwaway boilerplate:

- **Circe**:
  - Prefer `Decoder` combinators (`.at`, `.or`, `.ensure`, `.emap`, `.handleError`, `NonEmptyList.reduceLeft(_ or _)`) and Scala 3 derivation (`derives ConfiguredDecoder` / `ConfiguredDecoder.derived` with `Configuration.default.withSnakeCaseMemberNames` or `.withDefaults`) over manual `HCursor`/`ACursor` traversal (`downField` chains) or unnecessary intermediate DTOs.
  - Decode directly into domain models whenever combinators express the extraction cleanly.
- **Cats & Cats Effect**:
  - Use `cats.syntax.all.*` and standard typeclass combinators (`mapN`, `tupled`, `foldK`, `<+>`, `leftMap`, `as`, `void`, `widen`, `handleError`, `handleErrorWith`) instead of ad-hoc patterns like `.flatten.headOption` or manual `match` boilerplate.
  - Prefer total data structures and operations (e.g., `NonEmptyList.of(...).reduceLeft(...)` instead of partial `List.reduceLeft`).
- **Keep dependencies lean in `lambda-ingest`**:
  - `lambda-ingest` targets Scala.js on AWS Lambda (`nodejs24.x`). Leverage what `cats-effect` / `cats-core` and `circe-core` already provide before adding new libraries.

## Domain Modeling & Boundaries

- **Keep domain types truthful**: Represent optionality and absence explicitly in types (e.g., `Option[A]`, sealed ADTs/enums) instead of synthesizing sentinel or placeholder values that violate what a field claims to mean.
- **Avoid leaking infrastructure concerns into domain or parsing logic**: Parsers, codecs, and domain models should reflect only their own boundary's semantics — do not embed downstream transport, routing, storage, or protocol constraints inside them.
- **Push fallback and adaptation policies to the boundary that needs them**: When a downstream integration requires a non-empty key, default value, or specific formatting, perform that adaptation at the orchestration or edge layer that talks to that integration.

## Verification

Always format and test the affected module(s) after changes:

```bash
# lambda-ingest (Scala 3 + Scala.js)
sbt "lambda-ingest/scalafmtCheckAll" "lambda-ingest/test"

# polling-bot (Scala 2.13 JVM)
sbt "polling-bot/scalafmtCheckAll" "polling-bot/test"
```
