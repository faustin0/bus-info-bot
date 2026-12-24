# Migrate Polling-Bot To Serverless

## User

time to migrate the old polling-bot ( but leaving the code where it is, d not delete it)
to the serveless stack, following what we have done in the lambda-ingest.
the new lambda should use the same runtime.
for now as MVP, just create the entrypoint that consujme the sqs message and reply the same message to the sender plus the execution time .
as canoe is abandoned we should not use it, letsfind and alternative on how approch it, keppinmg in mind the simple MVP

## Assistant

Here is the implementation plan for the `lambda-bot` MVP vertical slice. Please review and reply to approve (or let me know any adjustments you want) before I start implementation.

---

# Serverless `lambda-bot` MVP — Implementation Plan

## Goal & Architecture

Add a new serverless Telegram worker Lambda module (`modules/lambda-bot`) on **Scala 3.3 LTS + Scala.js** (`nodejs24.x` / `arm64`, single ES module `index.mjs`), leaving the legacy `modules/polling-bot` completely untouched.

For this MVP, `lambda-bot` consumes Telegram updates from `bot-updates.fifo`, replaces abandoned Canoe with a pure Typelevel **`TelegramClient[F]`** algebra backed by **`http4s-client` + `http4s-circe` + `http4s-dom` (`FetchClientBuilder`)**, and replies to text messages with the sender's message plus end-to-end latency metrics derived from Telegram's `message.date` and SQS's `SentTimestamp`.

```mermaid
flowchart LR
  TG["Telegram User"] -->|"HTTPS Webhook"| ING["lambda-ingest (nodejs24.x)"]
  ING -->|"SendMessage (MessageGroupId = chatId)"| SQS["SQS FIFO (bot-updates.fifo)"]
  SQS -->|"Event Source Mapping (ReportBatchItemFailures)"| BOT["lambda-bot (nodejs24.x + http4s-dom)"]
  BOT -->|"POST /bot.../sendMessage (echo + sqs/e2e ms)"| TGAPI["Telegram Bot API"]
  SQS -.->|"maxReceiveCount = 3"| DLQ["SQS FIFO DLQ"]
```

### Why `TelegramClient[F]` + `http4s-dom` replaces Canoe cleanly
- Canoe coupled Telegram models to a stateful multi-step `fs2.Stream` matcher (`Scenario[F, A]`) built for long-lived `getUpdates` polling. In an SQS-triggered Lambda, invocations process discrete `Update` records statelessly (and even in [Scenarios.scala](file:///C:/GIT_SANDBOX/bus-info-bot/modules/polling-bot/src/main/scala/dev/faustin0/bus/bot/Scenarios.scala), every command/query was already single-shot).
- `http4s-dom` `0.2.12` (`FetchClientBuilder[IO]`) uses Node 24's built-in WHATWG `fetch` (Undici) with zero `node_modules`, gives an idiomatic `org.http4s.client.Client[F]` testable purely in-memory via `Client.fromHttpApp`, and will be directly reusable when migrating [Http4sBusInfoClient.scala](file:///C:/GIT_SANDBOX/bus-info-bot/modules/polling-bot/src/main/scala/dev/faustin0/bus/bot/infrastructure/Http4sBusInfoClient.scala).

---

## Pre-Deploy Checklist (User Review)

1. **New GitHub Actions Secret `TELEGRAM_BOT_TOKEN`**: [ci-serverless.yml](file:///C:/GIT_SANDBOX/bus-info-bot/.github/workflows/ci-serverless.yml) and [deploy-serverless.yml](file:///C:/GIT_SANDBOX/bus-info-bot/.github/workflows/deploy-serverless.yml) will pass `TF_VAR_telegram_bot_token: ${{ secrets.TELEGRAM_BOT_TOKEN }}`. Add `TELEGRAM_BOT_TOKEN` to repository secrets (and `production` environment secrets if scoped there).
2. **GitHub OIDC IAM Role (`AWS_ROLE_ARN`)**: Terraform will manage a new `aws_lambda_event_source_mapping` resource (plus `tf-*-lambda-bot-role` and `tf-*-lambda-bot-policy`, following the `tf-` naming convention in [main.tf](file:///C:/GIT_SANDBOX/bus-info-bot/infra/main.tf)). Confirm the deployer role allows `lambda:*EventSourceMapping*` actions if not already covered by `lambda:*`.
3. **Cutover note**: Keep legacy `polling-bot` stopped whenever the webhook is active on `lambda-ingest`, since `lambda-bot` will immediately reply to updates arriving on `bot-updates.fifo`.

---

## Proposed Changes

### 1. Build & Formatting

- **[MODIFY]** [Dependencies.scala](file:///C:/GIT_SANDBOX/bus-info-bot/project/Dependencies.scala):
  - Add `val http4sDomVersion = "0.2.12"`.
  - Add `lambdaBotDependencies` (`cats-effect`, `http4s-client`, `http4s-circe`, `http4s-dom`, `circe-core`, `circe-parser`) and `lambdaBotTestDependencies` (`munit-cats-effect`).
- **[MODIFY]** [build.sbt](file:///C:/GIT_SANDBOX/bus-info-bot/build.sbt):
  - Aggregate `lambdaBot` in `root` alongside `pollingBot` and `lambdaIngest` (`pollingBot` remains untouched).
  - Define `lambdaBot` in `modules/lambda-bot` with `ScalaJSPlugin`, `TpolecatPlugin` (`CiMode`), and `scala3JsSettings` (`index.mjs` ES module). No Node module loader stub is needed because `lambda-bot` uses Lambda's SQS Event Source Mapping + built-in Node 24 `fetch` rather than `@aws-sdk/*`.
- **[MODIFY]** [.scalafmt.conf](file:///C:/GIT_SANDBOX/bus-info-bot/.scalafmt.conf):
  - Add `"glob:**/modules/lambda-bot/**" { runner.dialect = scala3 }` under `fileOverride`.

---

### 2. `modules/lambda-bot` — Core Domain, Codecs, Client & Edge Entrypoint

Package `dev.faustin0.bus.bot.serverless` (pure core) and `dev.faustin0.bus.bot.serverless.edge` (Lambda runtime wiring):

- **[NEW]** `modules/lambda-bot/src/main/scala/dev/faustin0/bus/bot/serverless/Models.scala`:
  - **Compile-time validated opaque types**:
    - `ChatId` (`Long`) and `MessageId` (`Long`).
    - `MessageText` (`String`): smart constructor `MessageText.from(raw: String): Either[EmptyMessageText.type, MessageText]` rejecting blank strings at compile time (avoiding Telegram's `400 Bad Request` on empty text), plus `appendFooter(footer: String): MessageText` preserving the non-empty invariant without runtime `.get`.
    - `BotToken` (`String`): smart constructor validating non-empty URL-segment-safe token, `endpointUri(baseUri: Uri, method: String): Uri`, and `scrub(text: String): String` (redacting raw/URL-encoded token and secret part so credentials never leak into logs/exceptions).
  - **SQS & Telegram ADTs**:
    - `SqsRecord(messageId: String, body: String, sentTimestampMillis: Option[Long], messageGroupId: Option[String])` & `SqsEvent(records: List[SqsRecord])`.
    - `BatchItemFailure(itemIdentifier: String)` & `SqsBatchResponse(batchItemFailures: List[BatchItemFailure])`.
    - `IncomingUpdate` enum:
      - `TextMessage(updateId: Long, chatId: ChatId, messageId: MessageId, dateEpochSeconds: Long, text: MessageText)`
      - `Ignored(updateId: Option[Long], reason: String)` (for non-text messages, `callback_query`, `edited_message`, `my_chat_member`, etc.)
    - `UpdateParseError` enum (`InvalidJson`, `MissingUpdateId`).
    - `SendMessageRequest(chatId: ChatId, text: MessageText, replyToMessageId: Option[MessageId] = None)`.
    - `TelegramSendError` enum (`extends Throwable`):
      - `PermanentClientError(statusCode: Int, description: String)` (e.g. `400`, `403` when user blocked bot — logged as `WARN` and acknowledged, avoiding DLQ false alarms)
      - `Unauthorized(description: String)` (`401` — bad token, fails batch item for retry/DLQ)
      - `TransientApiError(statusCode: Int, description: String, retryAfterSeconds: Option[Int])` (`429`, `5xx` — fails batch item for retry/DLQ)
      - `TransportFailure(redactedMessage: String)` (network/timeout with token scrubbed — fails batch item for retry/DLQ)

- **[NEW]** `modules/lambda-bot/src/main/scala/dev/faustin0/bus/bot/serverless/SqsEventCodec.scala`:
  - Circe `Decoder` combinators (`.at`, `.or`, `.emap`, `.ensure`, `.handleError`, `.mapN`) decoding AWS SQS events directly into `SqsEvent` / `SqsRecord`, and Circe `Encoder` for `SqsBatchResponse` (`{"batchItemFailures":[{"itemIdentifier":"..."}]}`).

- **[NEW]** `modules/lambda-bot/src/main/scala/dev/faustin0/bus/bot/serverless/TelegramUpdateDecoder.scala`:
  - Circe `Decoder` combinators (`textMessageDecoder.or(ignoredUpdateDecoder)`) decoding SQS record bodies directly into `Either[UpdateParseError, IncomingUpdate]` with zero `HCursor` plumbing.

- **[NEW]** `modules/lambda-bot/src/main/scala/dev/faustin0/bus/bot/serverless/TelegramClient.scala` & `Http4sTelegramClient.scala`:
  - Tagless `TelegramClient[F[_]]` trait (`def sendMessage(request: SendMessageRequest): F[Unit]`).
  - `Http4sTelegramClient.make[F[_]: Concurrent](client: Client[F], botToken: BotToken, baseUri: Uri)` sending `POST <baseUri>/bot<token>/sendMessage`, decoding Telegram's `{ ok, description, parameters.retry_after }` envelope with Circe combinators, classifying errors into `TelegramSendError`, and scrubbing `botToken` on all failure paths.

- **[NEW]** `modules/lambda-bot/src/main/scala/dev/faustin0/bus/bot/serverless/BotLogger.scala`:
  - Single-line OpenTelemetry JSON logger (`service.name = "lambda-bot"`, `service.version` from `APP_VERSION` with `"dev"` fallback), supporting `info` (`9`), `warn` (`13`), and `error` (`17` + `exception.*`), mirroring [IngestLogger.scala](file:///C:/GIT_SANDBOX/bus-info-bot/modules/lambda-ingest/src/main/scala/dev/faustin0/bus/bot/ingest/IngestLogger.scala) with `Clock[F].realTime` + `js.Date.toISOString()`.

- **[NEW]** `modules/lambda-bot/src/main/scala/dev/faustin0/bus/bot/serverless/SqsUpdateHandler.scala`:
  - Pure orchestrator `SqsUpdateHandler[F[_]: MonadThrow: Clock](telegram: TelegramClient[F], logger: BotLogger[F])`:
    - Computes `e2eMs = math.max(0L, nowMillis - msg.dateEpochSeconds * 1000L)` (from Telegram `message.date`) and `sqsMsOpt = record.sentTimestampMillis.map(sent => math.max(0L, nowMillis - sent))` (from SQS `SentTimestamp`).
    - Replies with `<original text>\n\n⏱ sqs: <sqsMs> ms | e2e: <e2eMs> ms` (or `⏱ e2e: <e2eMs> ms` if `SentTimestamp` is absent).
    - **FIFO-safe partial batch failure handling**: Folds across `event.records` tracking failed `MessageGroupId`s (`Set[String]`). If a record fails with a retriable error, any subsequent record in the same batch sharing that `MessageGroupId` is skipped and also reported in `batchItemFailures` to preserve strict per-chat FIFO ordering, while other chats in the batch continue unaffected.

- **[NEW]** `modules/lambda-bot/src/main/scala/dev/faustin0/bus/bot/serverless/edge/LambdaEntrypoint.scala`:
  - `@JSExportTopLevel("handler")` caching `SqsUpdateHandler[IO]` per warm container in `Ref[IO, Option[SqsUpdateHandler[IO]]]`, reading `TELEGRAM_BOT_TOKEN` and `APP_VERSION` via `Env[IO]`, and building `FetchClientBuilder[IO].withRequestTimeout(10.seconds).withRedirect(RequestRedirect.error).withoutStreamingRequests.create`.

- **[NEW]** MUnit test suites under `modules/lambda-bot/src/test/scala/dev/faustin0/bus/bot/serverless/`:
  - `SqsEventCodecSuite.scala`
  - `TelegramUpdateDecoderSuite.scala`
  - `Http4sTelegramClientSuite.scala` (using `Client.fromHttpApp`, including token-redaction tests)
  - `SqsUpdateHandlerSuite.scala` (deterministic `Clock[IO]`, latency footer verification, FIFO per-group partial batch failure ordering)
  - `BotLoggerSuite.scala` (OTel JSON schema assertions)

---

### 3. Terraform (`infra/`) & CI/CD (`.github/workflows/`)

- **[MODIFY]** [variables.tf](file:///C:/GIT_SANDBOX/bus-info-bot/infra/variables.tf):
  - Add `lambda_bot_zip_path` (`string`) and `telegram_bot_token` (`string`, `sensitive = true`, non-empty validation).
- **[MODIFY]** [main.tf](file:///C:/GIT_SANDBOX/bus-info-bot/infra/main.tf):
  - Bump `aws_sqs_queue.bot_updates.visibility_timeout_seconds` from `60` to `120` (6x the 20s `lambda-bot` timeout, per AWS SQS+Lambda guidance).
  - Add `aws_cloudwatch_log_group.lambda_bot` (14-day retention).
  - Add `aws_iam_role.lambda_bot` (`tf-${local.lambda_bot_function_name}-role`), `aws_iam_policy.lambda_bot` (`tf-${local.lambda_bot_function_name}-policy`), and `aws_iam_role_policy_attachment.lambda_bot` with least-privilege permissions (`logs:CreateLogStream`, `logs:PutLogEvents` on its own log group; `sqs:ReceiveMessage`, `sqs:DeleteMessage`, `sqs:GetQueueAttributes` on `bot-updates.fifo`).
  - Add `aws_lambda_function.bot` (`nodejs24.x`, `arm64`, `index.handler`, `memory_size = 256`, `timeout = 20`, env `APP_VERSION` & `TELEGRAM_BOT_TOKEN`).
  - Add `aws_lambda_event_source_mapping.bot_updates` (`batch_size = 10`, `function_response_types = ["ReportBatchItemFailures"]`, `scaling_config { maximum_concurrency = 2 }`).
- **[MODIFY]** [outputs.tf](file:///C:/GIT_SANDBOX/bus-info-bot/infra/outputs.tf):
  - Export `lambda_bot_function_name`.
- **[MODIFY]** [ci-serverless.yml](file:///C:/GIT_SANDBOX/bus-info-bot/.github/workflows/ci-serverless.yml) & [deploy-serverless.yml](file:///C:/GIT_SANDBOX/bus-info-bot/.github/workflows/deploy-serverless.yml):
  - Add `modules/lambda-bot/**` path triggers; format-check, test, `fullLinkJS`, package, upload/download, and release-attach `dist/lambda-bot.zip` alongside `dist/lambda-ingest.zip`; pass `TF_VAR_lambda_bot_zip_path` and `TF_VAR_telegram_bot_token` to Terraform.
- **[MODIFY]** [AGENTS.md](file:///C:/GIT_SANDBOX/bus-info-bot/AGENTS.md) & [README.md](file:///C:/GIT_SANDBOX/bus-info-bot/README.md):
  - Document `modules/lambda-bot`, verification commands, and `TELEGRAM_BOT_TOKEN`.

---

## Verification Plan

1. **Format, compile, unit test, and link**:
   ```bash
   sbt ";lambda-ingest/scalafmtCheckAll; lambda-bot/scalafmtCheckAll; lambda-ingest/test; lambda-bot/test; lambda-bot/fullLinkJS"
   ```
2. **Legacy regression check**:
   ```bash
   sbt ";polling-bot/scalafmtCheckAll; polling-bot/compile"
   ```
3. **Bundle & Terraform check**:
   - Confirm `lambda-bot-opt/index.mjs` is emitted under `target/out` and imports cleanly in Node.js.
   - Run `terraform -chdir=infra fmt -check -recursive` (and `terraform validate` if initialized locally).
