# AGENTS.md

Guidelines for coding agents working in `bus-info-bot`.

## Repository Layout

- `modules/lambda-ingest`: Scala 3.3 LTS + Scala.js serverless webhook ingestion Lambda (Cats Effect 3, Circe, MUnit). Compiled with `TpolecatPlugin` in `CiMode` (strict warnings treated as errors).
- `modules/polling-bot`: Legacy Telegram bot on Scala 2.13 (JVM, Cats Effect 3, http4s, fs2, Canoe, Circe, ScalaTest).
- `infra/`: Terraform stack for the serverless ingest resources.

## Coding Style & FP Idioms
The compiler is your best friend, always strive for compile time safety and checks, instead of runtime ones.
Enforce invariants at compile time.

Always prefer high-level, idiomatic functional programming and built-in library combinators over low-level manual plumbing, imperative control flow, or throwaway boilerplate:

- **Circe**:
  - Prefer `Decoder` combinators (`.at`, `.or`, `.ensure`, `.emap`, `.handleError`, `NonEmptyList.reduceLeft(_ or _)`) and Scala 3 derivation (`derives ConfiguredDecoder` / `ConfiguredDecoder.derived` with `Configuration.default.withSnakeCaseMemberNames` or `.withDefaults`) over manual `HCursor`/`ACursor` traversal (`downField` chains) or unnecessary intermediate DTOs.
  - Decode directly into domain models whenever combinators express the extraction cleanly.
- **Cats & Cats Effect**:
  - Use `cats.syntax.all.*` and standard typeclass combinators (`mapN`, `tupled`, `foldK`, `<+>`, `leftMap`, `as`, `void`, `widen`, `handleError`, `handleErrorWith`) instead of ad-hoc patterns like `.flatten.headOption` or manual `match` boilerplate.
  - Prefer standard Cats Effect capability typeclasses (`Clock[F]`, `Console[F]`, `Env[F]`) over passing ad-hoc effectful functions (e.g., `nowIso: F[String]`).
  - Prefer total data structures and operations (e.g., `NonEmptyList.of(...).reduceLeft(...)` instead of partial `List.reduceLeft`).
- **Keep dependencies lean in `lambda-ingest`**:
  - `lambda-ingest` targets Scala.js on AWS Lambda (`nodejs24.x`). Leverage what `cats-effect` / `cats-core` and `circe-core` already provide before adding new libraries.
  - Note that Scala.js `javalib` does not include `java.time.*` (so `Clock[F].realTimeInstant` is unavailable without `scala-java-time`); use `Clock[F].realTime` with built-in JS `Date` APIs instead of adding `scala-java-time`.
  - **Document lean workarounds inline**: Whenever you use a shortcut, runtime-native API, or lightweight test stub specifically to avoid pulling in an extra dependency or bloating the bundle, add a concise inline comment explaining why.

## Observability & Structured Logging

- Follow the **OpenTelemetry (OTel) Logs Data Model and Semantic Conventions** for structured JSON logs in serverless modules (`timestamp`, `severity_text`, `severity_number`, `body`, `service.name`, `service.version`, and `exception.type` / `exception.message` / `exception.stacktrace` on errors) rather than inventing custom JSON field names.

## Domain Modeling & Boundaries

- **Keep domain types truthful**: Represent optionality and absence explicitly in types (e.g., `Option[A]`, sealed ADTs/enums) instead of synthesizing sentinel or placeholder values that violate what a field claims to mean.
- **Avoid leaking infrastructure concerns into domain or parsing logic**: Parsers, codecs, and domain models should reflect only their own boundary's semantics — do not embed downstream transport, routing, storage, or protocol constraints inside them.
- **Push fallback and adaptation policies to the boundary that needs them**: When a downstream integration requires a non-empty key, default value, or specific formatting, perform that adaptation at the orchestration or edge layer that talks to that integration.
- **Do not use booleans to validate** if that make use lose context.

## Verification

This repo uses **sbt 2.x**, which runs the native thin client (`sbtn`) by default against a persistent background sbt server. Prefer plain `sbt ...` invocations so repeated compile/format/test cycles reuse the warm server for faster feedback (run `sbt shutdown` if you need to stop the background server, or fall back to `sbt --server ...` to run in the foreground if an environment blocks local IPC sockets). When chaining multiple tasks with `sbtn`, quote them as a single `;`-prefixed command string (`sbt ";cmd1; cmd2"`), since space-separated arguments are parsed as a single command line.

Always format and test the affected module(s) after changes:

```bash
# lambda-ingest (Scala 3 + Scala.js)
sbt ";lambda-ingest/scalafmtCheckAll; lambda-ingest/test"

# polling-bot (Scala 2.13 JVM)
sbt ";polling-bot/scalafmtCheckAll; polling-bot/test"
```
