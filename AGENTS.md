# AGENTS.md

Guidelines for coding agents working in `bus-info-bot`. See `README.md` for repository layout and local build commands, and `infra/README.md` for Terraform layout and naming conventions.

## Architecture Constraints

- All `serverless` sbt modules (`observabilityJS`, `observabilityJVM`, `lambda-ingest`, `lambda-bot`) compile with `TpolecatPlugin` in `CiMode` (strict warnings as errors).
- `modules/lambda-bot` keeps Scala.js interop isolated to `edge/LambdaEntrypoint.scala` for future Feral `IOLambda` migration.

## Coding Style & FP Idioms

The compiler is your best friend: enforce invariants at compile time rather than runtime. Always prefer high-level, idiomatic functional programming and built-in library combinators over low-level manual plumbing, imperative control flow, or throwaway boilerplate:

- **Circe**:
  - **Let the compiler do the work**: Always prefer Scala 3 derivation (`derives ConfiguredDecoder` / `ConfiguredDecoder.derived` with `Configuration.default.withSnakeCaseMemberNames` or `.withDefaults`) over manual field wiring. Model nested JSON structures as clean nested Scala types (with leaf `Decoder`s for opaque/validated domain types) so the compiler derives readable, single-pass, top-down decoders without manual `HCursor`/`ACursor` traversal (`downField` chains) or inside-out `.at("inner").at("outer")` chains.
  - Use `Decoder` combinators (`.emap`, `.ensure`, `.or`, `.handleError`, `NonEmptyList.reduceLeft(_ or _)`) for leaf validation and alternatives, and use `.at` (or a top-down `atPath` helper) only sparingly for small, flat extractions or tests.
  - Preserve Circe `ParsingFailure` and `DecodingFailure` context (`io.circe.parser.parse` + `decodeAccumulating`, using Circe's built-in `Show` and `Throwable` cause chain) in parse error ADTs instead of collapsing errors into context-free flags.
  - In tests, prefer `circe-literal` (`json"""..."""`) for compile-time-validated JSON fixtures and assertions over manual `Json.obj` / `Json.from*` trees.
- **Cats & Cats Effect**:
  - Use `cats.syntax.all.*` and standard typeclass combinators (`mapN`, `tupled`, `foldK`, `<+>`, `leftMap`, `as`, `void`, `widen`, `handleError`, `handleErrorWith`) instead of ad-hoc patterns like `.flatten.headOption` or manual `match` boilerplate.
  - Prefer standard Cats Effect capability typeclasses (`Clock[F]` including `Clock[F].timed`, `UUIDGen[F]`, `Env[F]`) over passing ad-hoc effectful functions or calling impure JVM/JS APIs (`UUID.randomUUID()`, `System.currentTimeMillis()`, `System.nanoTime()`).
  - Prefer total data structures and operations (e.g., `NonEmptyList.of(...).reduceLeft(...)` instead of partial `List.reduceLeft`).
- **Keep dependencies lean in Scala.js Lambdas**:
  - `lambda-ingest` and `lambda-bot` target Scala.js on AWS Lambda (`nodejs24.x`). Leverage what `cats-effect` / `cats-core` and `circe-core` already provide before adding new libraries.
  - Scala.js `javalib` does not include `java.time.*` (`Clock[F].realTimeInstant` is unavailable without `scala-java-time`); use `Clock[F].realTime` with built-in JS `Date` APIs instead.
  - **Document lean workarounds inline**: Whenever you use a shortcut, runtime-native API, or lightweight test stub specifically to avoid pulling in an extra dependency or bloating the bundle, add a concise inline comment explaining why.

## Observability & Structured Logging

- Use `modules/observability` in serverless modules:
  - Application services must depend only on Typelevel `log4cats-core` (`LoggerFactory[F]` / `SelfAwareStructuredLogger[F]`), never custom logger interfaces, `Console[F]`, or `console.log`.
  - Structured JSON logs follow AWS Lambda JSON logging + OpenTelemetry semantic fields, written via `PlatformLogSink.stdout` (`process.stdout.write` on JS) with Scala-side `LogLevel` short-circuit filtering aligned with `AWS_LAMBDA_LOG_LEVEL`. Attach correlation fields (`CorrelationKeys` / `TraceContext#correlationContext`) via `log4cats` `addContext`.
  - **Never lose stack traces when handling or mapping errors**: Always propagate and log the original `Throwable` cause chain and stack trace (scrubbing secrets from error messages when wrapping exceptions that may contain tokens/URLs) so `error.stack_trace` preserves full root-cause diagnostics.
  - Propagate W3C `traceparent` via `TraceContext` (`UUIDGen[F]`) across HTTP/SQS boundaries, and emit custom metrics via CloudWatch EMF (`MetricsEmitter[F]` / `CloudWatchEmfEmitter`) using total, type-safe `MetricDatum` constructors (`count`, `milliseconds`), keeping high-cardinality fields (`trace_id`, `span_id`, `update_id`, `chat_id`) strictly in `properties`, never in `dimensions`.
  - Lambda JSON `application_log_level` must remain `<= INFO` (`TRACE`, `DEBUG`, or `INFO`), since Lambda host filtering drops `INFO`-leveled EMF stdout lines when set to `WARN` or higher.

## Domain Modeling & Boundaries

- **Keep domain types truthful**: Represent optionality and absence explicitly in types (e.g., `Option[A]`, sealed ADTs/enums) instead of synthesizing sentinel or placeholder values that violate what a field claims to mean.
- **Avoid leaking infrastructure concerns into domain or parsing logic**: Parsers, codecs, and domain models should reflect only their own boundary's semantics — do not embed downstream transport, routing, storage, or protocol constraints inside them.
- **Push fallback and adaptation policies to the boundary that needs them**: When a downstream integration requires a non-empty key, default value, or specific formatting, perform that adaptation at the orchestration or edge layer that talks to that integration.
- **Do not use booleans to validate** if that makes you lose context.

## Testing Guidelines & Principles (Behavior-Driven TDD)

- **Tests must be refactoring-safe**: High-level / application-module tests should verify business behavior, contracts, and invariants — not brittle implementation details. Changing log wording, log level, or internal formatting must not break business tests.
- **Test behaviors, not implementation details:** Trigger new tests only from observable requirements against the module's public API / Port boundary, never 1:1 for internal classes or helper methods.
- **No new tests during Refactor:** Extracting internal helpers/types must not add new unit tests; existing behavioral tests must remain green untouched.
- **Preserve encapsulation:** Never widen visibility (`private`/`internal` → `public`) solely to test internals.
- **Isolate tests, not classes:** Avoid mocking internal collaborators or asserting internal call sequences; use test doubles only at external I/O boundaries for speed and test isolation.
- **Delete exploratory tests:** If you write low-level probing tests to figure out a complex internal detail, remove them once the public behavioral tests pass.
- **Do not re-test `observability` specs in consumer modules**:
  - JSON log schema and CloudWatch EMF wire format are tested exclusively in `modules/observability`.
  - In consumer tests (e.g., `lambda-ingest`, `lambda-bot`), never assert on exact log messages, log levels, or full log JSON objects. Only assert consumer invariants (secrets/tokens never leak; trace propagation works).
  - For metrics in consumer tests, capture `EmfMetric` values directly via a recording `MetricsEmitter` stub (e.g., `ObservabilityTestFixtures.recordingMetricsEmitter`) instead of serializing and re-parsing EMF JSON.

## Infrastructure (Terraform)

- Follow the layout, module pattern (`infra/modules/lambda-service`), and naming conventions in `infra/README.md`.
- Keep `local.metrics_namespace` and `local.services.<service>.metrics_service` in `infra/locals.tf` in sync with `Configs.scala` in each Lambda module.
- Use `moved` blocks in `infra/moved.tf` whenever refactoring existing resource addresses so live AWS resources are not recreated.

## Tooling & Verification

- **Metals MCP server (when available)**: Prefer Metals MCP tools during development for fast inner-loop feedback.
- **sbt 2.x**:
  - Prefer plain `sbt ";<cmd1>; <cmd2>"` (native `sbtn` thin client) so it reuses the warm sbt server — including IntelliJ's sbt shell — and quote chained tasks as a single `;`-prefixed command string.
  - Note on sandboxed terminals: `project/target/active.json` points to a local Unix socket under `%LOCALAPPDATA%\sbt\2\server\...` (outside the workspace). If `sbtn` prints `SocketException: Permission denied: connect` and tries to boot a second server (hanging), do **not** let it hang — run `sbt` with host IPC access (outside the sandbox) so `sbtn` connects to the warm server, or fall back to `sbt --server -Dsbt.server.autostart=false` only if host IPC is unavailable.
- Before finishing, run the affected verification commands from `README.md` and, for `infra/` changes, `terraform -chdir=infra fmt -check -recursive` and `terraform -chdir=infra validate` (after `terraform -chdir=infra init -backend=false` if `infra/.terraform/` is absent).

## Self-Review

At the end of every development task (before delivering the final answer), run an independent self-review pass:

- **Spawn a fresh, isolated reviewer subagent**: Delegate the review to a separate subagent with a clean context (passing only the diff/changed files and the task goal) to avoid confirmation bias.
- **Prefer a higher-tier model**: When the runtime supports selecting a model for subagents, run the reviewer on a higher-tier model than the implementing agent (falling back to the strongest available model if already on the top tier).
- **Verify with local tooling first**: Prefer local CLI checks (`sbt`, `terraform validate`) and IDE diagnostics; only invoke external MCP tools (e.g., library/provider docs or SonarQube) when validating external APIs/infrastructure or when explicitly requested.
- **Review scope**: Verify correctness, edge cases, compile-time safety, adherence to `AGENTS.md` and `infra/README.md`, and absence of regressions.
- **Close the loop**: Address all valid findings raised by the reviewer and re-run the affected verification commands before finishing.
