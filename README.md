# bus-info-bot

Multi-module Scala repository migrating progressively from ECS long polling (`polling-bot`) to an AWS Always Free serverless architecture (`lambda-ingest` + SQS FIFO).

## Modules

- `modules/polling-bot` — Legacy Telegram bot on **Scala 2.13 (JVM)** packaged via `sbt-native-packager` and `Dockerfile`.
- `modules/lambda-ingest` — Serverless webhook ingestion Lambda on **Scala 3.3 LTS + Scala.js** (Cats Effect 3 + Circe, compiled to a single ES Module `index.mjs` for AWS Lambda `nodejs24.x` / `arm64`, zero `node_modules`).
- `infra/` — Isolated Terraform stack for the serverless ingest resources (Lambda + Function URL, SQS FIFO + DLQ, CloudWatch Logs 14-day retention, least-privilege IAM, optional DLQ alarm).

## Local Commands

```bash
# Legacy polling bot (Scala 2.13 JVM)
sbt ";polling-bot/scalafmtCheckAll; polling-bot/test; polling-bot/stage"
docker build .

# Serverless ingest Lambda (Scala 3 + Scala.js)
sbt ";lambda-ingest/scalafmtCheckAll; lambda-ingest/test; lambda-ingest/fullLinkJS"
```

## Serverless Ingest Smoke Test (without touching production webhook)

> **Important:** Do **not** run Telegram `setWebhook` on the production bot while ECS long polling is still active, otherwise ECS will receive `409 Conflict` errors from Telegram.

After deploying `infra/`, retrieve the outputs (`lambda_function_url` and `sqs_main_queue_url`) and test ingestion directly with `curl`:

### 1. Valid update → expects `200 OK` and message enqueued in SQS FIFO

```bash
FUNCTION_URL="<terraform output -raw lambda_function_url>"
SECRET_TOKEN="<your TELEGRAM_WEBHOOK_SECRET_TOKEN>"

curl -i -X POST "$FUNCTION_URL" \
  -H "Content-Type: application/json" \
  -H "X-Telegram-Bot-Api-Secret-Token: $SECRET_TOKEN" \
  -d '{
    "update_id": 999000001,
    "message": {
      "message_id": 1,
      "date": 1735689600,
      "chat": { "id": 123456789, "type": "private" },
      "from": { "id": 123456789, "is_bot": false, "first_name": "SmokeTest" },
      "text": "303 28"
    }
  }'
```

Verify the message landed in the SQS FIFO queue (with `MessageGroupId = 123456789` and `MessageDeduplicationId = 999000001`):

```bash
SQS_URL="<terraform output -raw sqs_main_queue_url>"

aws sqs receive-message \
  --queue-url "$SQS_URL" \
  --attribute-names All \
  --max-number-of-messages 1 \
  --wait-time-seconds 5
```

### 2. Invalid secret token → expects `403 Forbidden`

```bash
curl -i -X POST "$FUNCTION_URL" \
  -H "Content-Type: application/json" \
  -H "X-Telegram-Bot-Api-Secret-Token: wrong-token" \
  -d '{"update_id": 999000002, "message": {"chat": {"id": 123456789}, "text": "303"}}'
```

## CI/CD Configuration (`.github/workflows/serverless-ingest.yml`)

Required GitHub Secrets:
- `AWS_TERRAFORM_ROLE_ARN` — IAM Role ARN trusted by GitHub OIDC for Terraform.
- `TF_STATE_BUCKET` — S3 bucket name for Terraform remote state (uses native S3 lockfile `use_lockfile = true`).
- `TELEGRAM_WEBHOOK_SECRET_TOKEN` — Secret token configured on the ingest Lambda.

Optional GitHub Repository Variables:
- `AWS_REGION` (default: `eu-central-1`)
- `TF_STATE_KEY` (default: `bus-info-bot/serverless-ingest/terraform.tfstate`)
- `ALERT_EMAIL` (optional email for CloudWatch DLQ alarm via SNS)

### GOTCHAS
* chat.send fail on empty message String with an useless error (400 bad req)
