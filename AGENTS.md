# AGENTS.md

Guidelines for coding agents working in `bus-info-bot`.

## Repository Layout

- `modules/observability`: Shared Scala 3 cross-platform (`JSPlatform` + `JVMPlatform`) observability module (`log4cats-core` `SelfAwareStructuredLogger`/`LoggerFactory`, `CorrelationKeys`, W3C `traceparent` `TraceContext`, CloudWatch EMF `MetricsEmitter`). Compiled with `TpolecatPlugin` in `CiMode`.
- `modules/lambda-ingest`: Scala 3 + Scala.js serverless webhook ingestion Lambda (Cats Effect 3, Circe, MUnit), depending on `observability.js`. Compiled with `TpolecatPlugin` in `CiMode` (strict warnings treated as errors).
- `modules/lambda-bot`: Scala 3 + Scala.js serverless SQS-triggered Telegram worker Lambda (Cats Effect 3, http4s-client/http4s-dom, Circe, MUnit), depending on `observability.js`. Keeps JS isolated to `edge/LambdaEntrypoint.scala` for easy Feral `IOLambda` migration. Compiled with `TpolecatPlugin` in `CiMode`.
- `serverless` (sbt aggregator): Aggregates all serverless modules (`observabilityJS`, `observabilityJVM`, `lambda-ingest`, `lambda-bot`).
- `modules/polling-bot`: Legacy Telegram bot on Scala 2.13 (JVM, Cats Effect 3, http4s, fs2, Canoe, Circe, ScalaTest).
- `infra/`: Terraform stack for the serverless resources (`lambda-ingest`, SQS FIFO + DLQ, `lambda-bot`, CloudWatch dashboard & Logs Insights queries).

## Coding Style & FP Idioms
The compiler is your best friend, always strive for compile time safety and checks, instead of runtime ones.
Enforce invariants at compile time.

Always prefer high-level, idiomatic functional programming and built-in library combinators over low-level manual plumbing, imperative control flow, or throwaway boilerplate:

- **Circe**:
  - Prefer `Decoder` combinators (`.at`, `.or`, `.ensure`, `.emap`, `.handleError`, `NonEmptyList.reduceLeft(_ or _)`) and Scala 3 derivation (`derives ConfiguredDecoder` / `ConfiguredDecoder.derived` with `Configuration.default.withSnakeCaseMemberNames` or `.withDefaults`) over manual `HCursor`/`ACursor` traversal (`downField` chains) or unnecessary intermediate DTOs.
  - Decode directly into domain models whenever combinators express the extraction cleanly.
  - In tests, prefer `circe-literal` (`json"""..."""`) for compile-time-validated JSON fixtures and assertions over manual `Json.obj` / `Json.from*` trees.
- **Cats & Cats Effect**:
  - Use `cats.syntax.all.*` and standard typeclass combinators (`mapN`, `tupled`, `foldK`, `<+>`, `leftMap`, `as`, `void`, `widen`, `handleError`, `handleErrorWith`) instead of ad-hoc patterns like `.flatten.headOption` or manual `match` boilerplate.
  - Prefer standard Cats Effect capability typeclasses (`Clock[F]` including `Clock[F].timed`, `UUIDGen[F]`, `Env[F]`) over passing ad-hoc effectful functions or calling impure JVM/JS APIs (`UUID.randomUUID()`, `System.currentTimeMillis()`, `System.nanoTime()`).
  - Prefer total data structures and operations (e.g., `NonEmptyList.of(...).reduceLeft(...)` instead of partial `List.reduceLeft`).
- **Keep dependencies lean in `lambda-ingest`**:
  - `lambda-ingest` targets Scala.js on AWS Lambda (`nodejs24.x`). Leverage what `cats-effect` / `cats-core` and `circe-core` already provide before adding new libraries.
  - Note that Scala.js `javalib` does not include `java.time.*` (so `Clock[F].realTimeInstant` is unavailable without `scala-java-time`); use `Clock[F].realTime` with built-in JS `Date` APIs instead of adding `scala-java-time`.
  - **Document lean workarounds inline**: Whenever you use a shortcut, runtime-native API, or lightweight test stub specifically to avoid pulling in an extra dependency or bloating the bundle, add a concise inline comment explaining why.

## Observability & Structured Logging

- Use `modules/observability` in serverless modules:
  - Application services must depend only on Typelevel `log4cats-core` (`LoggerFactory[F]` / `SelfAwareStructuredLogger[F]`), never custom logger interfaces, `Console[F]`, or `console.log`.
  - Structured JSON logs follow AWS Lambda JSON logging + OpenTelemetry semantic fields (`timestamp`, `level`, `message`, `logger`, `service.{name,version}`, `faas.invocation_id`, `trace_id`, `span_id`, `attributes`, `error.{type,message,stack_trace,cause}`), written via `PlatformLogSink.stdout` (`process.stdout.write` on JS) with Scala-side `LogLevel` short-circuit filtering aligned with `AWS_LAMBDA_LOG_LEVEL`. Attach correlation fields (`CorrelationKeys` / `TraceContext#correlationContext`) via `log4cats` `addContext`.
  - Propagate W3C `traceparent` via `TraceContext` (`UUIDGen[F]`) across HTTP/SQS boundaries, and emit custom metrics via CloudWatch EMF (`MetricsEmitter[F]` / `CloudWatchEmfEmitter`) using total, type-safe `MetricDatum` constructors (`count`, `milliseconds`), keeping high-cardinality fields (`trace_id`, `span_id`, `update_id`, `chat_id`) strictly in `properties`, never in `dimensions`. Note that Lambda JSON `application_log_level` must remain `<= INFO` (`TRACE`, `DEBUG`, or `INFO`), since Lambda host filtering drops `INFO`-leveled EMF stdout lines when configured to `WARN` or higher.

## Domain Modeling & Boundaries

- **Keep domain types truthful**: Represent optionality and absence explicitly in types (e.g., `Option[A]`, sealed ADTs/enums) instead of synthesizing sentinel or placeholder values that violate what a field claims to mean.
- **Avoid leaking infrastructure concerns into domain or parsing logic**: Parsers, codecs, and domain models should reflect only their own boundary's semantics — do not embed downstream transport, routing, storage, or protocol constraints inside them.
- **Push fallback and adaptation policies to the boundary that needs them**: When a downstream integration requires a non-empty key, default value, or specific formatting, perform that adaptation at the orchestration or edge layer that talks to that integration.
- **Do not use booleans to validate** if that make use lose context.

## Testing Guidelines

- **Tests must be refactoring-safe**: High-level / application-module tests should verify business behavior, contracts, and invariants — not brittle implementation details. Changing log wording, log level, or internal formatting must not break business tests.
- **Do not re-test `observability` specs in consumer modules**:
  - JSON log schema (`timestamp`, `level`, `message`, `logger`, `service`, `faas`, `attributes`, `error`) and CloudWatch EMF wire format (`_aws`, `CloudWatchMetrics`, serialization) are tested exclusively in `modules/observability`.
  - In consumer tests (e.g., `lambda-ingest`), never assert on exact log messages, log levels, or full log JSON objects. Only assert invariants that belong to the consumer — such as ensuring secrets/tokens never leak into logs or metrics, and verifying trace propagation (`trace_id`/`span_id`/`traceparent`) without asserting unrelated log fields.
  - For metrics in consumer tests, capture `EmfMetric` values directly via a recording `MetricsEmitter` stub (e.g., `ObservabilityTestFixtures.recordingMetricsEmitter`) instead of serializing and re-parsing EMF JSON.

## Tooling & Verification

- **Metals MCP server (when available)**: Prefer Metals MCP tools during development for fast inner-loop feedback.
- **sbt 2.x**: Use `sbt` for full module verification, Scala.js linking (`fullLinkJS`), and format checks (or when Metals MCP is not available). sbt 2.x runs the native thin client (`sbtn`) by default against a persistent background server, so prefer plain `sbt ...` invocations (run `sbt shutdown` to stop the server, or fall back to `sbt --server ...` if an environment blocks local IPC sockets). When chaining multiple tasks with `sbtn`, quote them as a single `;`-prefixed command string (`sbt ";cmd1; cmd2"`), since space-separated arguments are parsed as a single command line.

Before finishing, verify formatting, tests, and linking for the affected module(s):

```bash
# serverless modules (observabilityJS, observabilityJVM, lambda-ingest, lambda-bot)
sbt ";serverless/scalafmtCheckAll; serverless/test; lambda-ingest/fullLinkJS; lambda-bot/fullLinkJS"

# polling-bot (Scala 2.13 JVM)
sbt ";polling-bot/scalafmtCheckAll; polling-bot/test"
```

## Self-Review

At the end of every development task (before delivering the final answer), run an independent self-review pass:

- **Spawn a fresh, isolated reviewer subagent**: Delegate the review to a separate subagent with a clean context (passing only the diff/changed files and the task goal) to avoid confirmation bias from the implementation session.
- **Prefer a higher-tier model**: When the runtime supports selecting a model for subagents, run the reviewer on a higher-tier model than the implementing agent (falling back to the strongest available model if already on the top tier).
- **Use available MCP tools for verification**: Instruct the reviewer to leverage whatever MCP tools are available in the session to validate both code and documentation, including:
  - **IDE / compiler diagnostics** (e.g., `jetbrains_air_ide` `get_file_problems`, Metals) on all modified files.
  - **Static analysis & quality checks** (e.g., SonarQube tools via `docker-mcp-gateway` such as `analyze_code_snippet`, rules/hotspots) for bugs, smells, and security issues.
  - **Documentation & registry verification** (e.g., `resolve-library-id` / `get-library-docs`, Terraform provider/module docs via `docker-mcp-gateway`) to confirm library APIs, idioms, and infrastructure definitions against up-to-date docs.
- **Review scope**: Verify correctness, edge cases, compile-time safety, adherence to this `AGENTS.md` (FP idioms, domain boundaries, observability, refactoring-safe tests), and absence of regressions.
- **Close the loop**: Address all valid findings raised by the reviewer and re-run the affected verification commands before finishing.
