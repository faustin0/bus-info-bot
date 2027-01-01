# bus-info-bot

Multi-module Scala repository migrating progressively from ECS long polling (`polling-bot`) to an AWS Always Free serverless architecture (`lambda-ingest` -> SQS FIFO -> `lambda-bot`).

## Modules

- `modules/polling-bot` — Legacy Telegram bot on **Scala 2.13 (JVM)** packaged via `sbt-native-packager` and `Dockerfile`.
- `modules/observability` — Cross-platform (**Scala 3.9** JS + JVM) structured logging (`log4cats-core`), W3C `traceparent` propagation, and CloudWatch EMF metrics.
- `modules/lambda-ingest` — Serverless webhook ingestion Lambda on **Scala 3.9 + Scala.js** (Cats Effect 3 + Circe, compiled to a single ES Module `index.mjs` for AWS Lambda `nodejs24.x` / `arm64`, zero `node_modules`).
- `modules/lambda-bot` — Serverless SQS-triggered Telegram worker Lambda on **Scala 3.9 + Scala.js** (Cats Effect 3 + http4s-client/http4s-dom + Circe, compiled to a single ES Module `index.mjs` for AWS Lambda `nodejs24.x` / `arm64`, zero `node_modules`).
- `infra/` — Terraform stack for the serverless resources (`lambda-ingest` + Function URL, SQS FIFO + DLQ, `lambda-bot` + SQS FIFO Event Source Mapping, CloudWatch Logs/dashboard/Logs Insights, least-privilege IAM, optional DLQ alarm). See [infra/README.md](infra/README.md) for layout and naming conventions.

## Local Commands

```bash
# Legacy polling bot (Scala 2.13 JVM)
sbt ";polling-bot/scalafmtCheckAll; polling-bot/test; polling-bot/stage"
docker build .

# Serverless stack (observabilityJS/JVM, lambda-ingest, lambda-bot)
sbt ";serverless/scalafmtCheckAll; serverless/test; lambda-ingest/fullLinkJS; lambda-bot/fullLinkJS"
```

## Webhook CLI

A functional Scala CLI app in `modules/lambda-ingest/scripts/webhook.scala` manages the Telegram webhook (`set`, `info`, `delete`, `generate-secret`). Secrets are prompted with hidden input via `System.console().readPassword` (never accepted as CLI arguments) or read from `TELEGRAM_BOT_TOKEN`, `WEBHOOK_URL`, and `TELEGRAM_WEBHOOK_SECRET_TOKEN`.

```bash
# Interactive wizard (prompts for action and required inputs)
scala-cli run modules/lambda-ingest/scripts/webhook.scala

# Generate a 256-bit URL-safe secret token for GitHub Secrets & Telegram
scala-cli run modules/lambda-ingest/scripts/webhook.scala -- generate-secret

# Preview the redacted request offline without sending network traffic
scala-cli run modules/lambda-ingest/scripts/webhook.scala -- set --url https://<id>.lambda-url.eu-central-1.on.aws/ --dry-run

# Configure, inspect (pretty or pure JSON), or detach the webhook
scala-cli run modules/lambda-ingest/scripts/webhook.scala -- set
scala-cli run modules/lambda-ingest/scripts/webhook.scala -- info
scala-cli run modules/lambda-ingest/scripts/webhook.scala -- info --json
scala-cli run modules/lambda-ingest/scripts/webhook.scala -- delete
scala-cli run modules/lambda-ingest/scripts/webhook.scala -- --help
```

## CI/CD Configuration

Serverless workflows live in `.github/workflows/ci-serverless.yml` and `.github/workflows/deploy-serverless.yml`.

Required GitHub Secrets:
- `AWS_ROLE_ARN` — IAM Role ARN trusted by GitHub OIDC for Terraform.
- `TF_STATE_BUCKET` — S3 bucket name for Terraform remote state (uses native S3 lockfile `use_lockfile = true`).
- `TELEGRAM_WEBHOOK_SECRET_TOKEN` — Secret token configured on the ingest Lambda.
- `TELEGRAM_BOT_TOKEN` — Telegram Bot API token (`@BotFather`) configured on `lambda-bot`.

Optional GitHub Repository Variables:
- `AWS_REGION` (default: `eu-central-1`)
- `ALERT_EMAIL` (optional email for CloudWatch DLQ alarm via SNS)

### Gotchas

- `chat.send` fails on an empty message string with a generic `400 Bad Request`.
