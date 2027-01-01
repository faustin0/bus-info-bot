# Serverless Infrastructure (`infra/`)

Terraform stack for the `bus-info-bot` AWS Always Free serverless architecture.

## Layout

```text
infra/
├── versions.tf           # Terraform/provider versions, S3 backend, default tags
├── variables.tf          # Stack inputs
├── locals.tf             # Shared naming prefix, metrics namespace, service registry
├── outputs.tf            # Stack outputs
├── moved.tf              # State moves preserving existing AWS resources across refactors
├── messaging.tf          # SQS FIFO queue, DLQ, and optional DLQ SNS alarm
├── lambda_ingest.tf      # lambda-ingest service + public Function URL
├── lambda_bot.tf         # lambda-bot service + SQS FIFO Event Source Mapping
├── observability.tf      # CloudWatch dashboard and Logs Insights saved queries
└── modules/
    └── lambda-service/   # Reusable module (Lambda + CloudWatch Log Group + least-privilege IAM)
```

## Naming Conventions

All resources derive from `local.name_prefix = "${var.project_name}-${var.environment}"` (e.g. `bus-info-bot-prod`) and the service registry in `locals.tf`:

| Scope | Convention | Example |
|---|---|---|
| Terraform file per Lambda | `lambda_<service>.tf` | `lambda_ingest.tf`, `lambda_bot.tf` |
| Terraform module instance | `module "lambda_<service>"` | `module.lambda_ingest`, `module.lambda_bot` |
| Terraform input zip variable | `lambda_<service>_zip_path` | `lambda_ingest_zip_path`, `lambda_bot_zip_path` |
| Terraform outputs | `<component>_<service>_<attr>` | `lambda_ingest_function_url`, `sqs_bot_updates_queue_url` |
| Service registry key (`locals.tf`) | `local.services.<service>` | `local.services.ingest.metrics_service` (`"lambda-ingest"`) |
| AWS Lambda function | `${name_prefix}-lambda-<service>` | `bus-info-bot-prod-lambda-ingest` |
| AWS CloudWatch Log Group | `/aws/lambda/${function_name}` | `/aws/lambda/bus-info-bot-prod-lambda-ingest` |
| AWS IAM role / policy | `tf-${function_name}-{role,policy}` | `tf-bus-info-bot-prod-lambda-ingest-role` |
| AWS SQS FIFO queue / DLQ | `${name_prefix}-<topic>{,-dlq}.fifo` | `bus-info-bot-prod-bot-updates.fifo` |
| CloudWatch Dashboard | `${name_prefix}-serverless` | `bus-info-bot-prod-serverless` |
| Logs Insights query (shared / per-service) | `${name_prefix}/<purpose>` or `${name_prefix}/<service>-<purpose>` | `bus-info-bot-prod/app-logs`, `bus-info-bot-prod/ingest-outcome-breakdown` |

### Syncing Metrics Names with Scala

`local.metrics_namespace` (`"BusInfoBot"`) and each `local.services.<service>.metrics_service` (`"lambda-<service>"`) **must match** `Configs.MetricsNamespace` and `Configs.ServiceName` in the corresponding `modules/lambda-<service>/` Scala module.

## Adding a New Lambda Service

1. Register the service under `local.services.<service>` in `locals.tf`.
2. Add `lambda_<service>_zip_path` (and any service-specific variables) to `variables.tf`.
3. Create `lambda_<service>.tf` calling `module "lambda_<service>" { source = "./modules/lambda-service" ... }` plus its trigger/integration resources.
4. Add `module.lambda_<service>.log_group_name` to `local.all_lambda_log_groups` and add dashboard widgets/queries in `observability.tf`.
5. Expose relevant outputs in `outputs.tf` and wire `TF_VAR_lambda_<service>_zip_path` (plus any service-specific `TF_VAR_*` inputs) in `.github/workflows/{ci,deploy}-serverless.yml`.

## Remote State Note

The S3 backend key in `versions.tf` remains `bus-info-bot/serverless-ingest/terraform.tfstate` intentionally for state continuity with the initial deployment.
