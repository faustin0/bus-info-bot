locals {
  name_prefix              = "${var.project_name}-${var.environment}"
  lambda_function_name     = "${local.name_prefix}-lambda-ingest"
  lambda_bot_function_name = "${local.name_prefix}-lambda-bot"
}

# ------------------------------------------------------------------------------
# SQS FIFO + Dead-Letter Queue
# ------------------------------------------------------------------------------

resource "aws_sqs_queue" "bot_updates_dlq" {
  name                      = "${local.name_prefix}-bot-updates-dlq.fifo"
  fifo_queue                = true
  message_retention_seconds = 1209600 # 14 days
  sqs_managed_sse_enabled   = true
}

resource "aws_sqs_queue" "bot_updates" {
  name                        = "${local.name_prefix}-bot-updates.fifo"
  fifo_queue                  = true
  content_based_deduplication = false
  visibility_timeout_seconds  = 180 # 6x lambda-bot timeout (30s) per AWS SQS + Lambda guidance
  sqs_managed_sse_enabled     = true

  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.bot_updates_dlq.arn
    maxReceiveCount     = 3
  })
}

# ------------------------------------------------------------------------------
# CloudWatch Logs (14-day retention)
# ------------------------------------------------------------------------------

resource "aws_cloudwatch_log_group" "lambda_ingest" {
  name              = "/aws/lambda/${local.lambda_function_name}"
  retention_in_days = 14
}

resource "aws_cloudwatch_log_group" "lambda_bot" {
  name              = "/aws/lambda/${local.lambda_bot_function_name}"
  retention_in_days = 14
}

# ------------------------------------------------------------------------------
# IAM (Least Privilege)
# ------------------------------------------------------------------------------

data "aws_iam_policy_document" "lambda_assume_role" {
  statement {
    effect  = "Allow"
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["lambda.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "lambda_ingest" {
  name               = "tf-${local.lambda_function_name}-role"
  assume_role_policy = data.aws_iam_policy_document.lambda_assume_role.json
}

data "aws_iam_policy_document" "lambda_ingest_permissions" {
  statement {
    sid    = "WriteOwnCloudWatchLogs"
    effect = "Allow"
    actions = [
      "logs:CreateLogStream",
      "logs:PutLogEvents",
    ]
    resources = ["${aws_cloudwatch_log_group.lambda_ingest.arn}:*"]
  }

  statement {
    sid       = "SendToBotUpdatesQueue"
    effect    = "Allow"
    actions   = ["sqs:SendMessage"]
    resources = [aws_sqs_queue.bot_updates.arn]
  }
}

resource "aws_iam_policy" "lambda_ingest" {
  name   = "tf-${local.lambda_function_name}-policy"
  policy = data.aws_iam_policy_document.lambda_ingest_permissions.json
}

resource "aws_iam_role_policy_attachment" "lambda_ingest" {
  role       = aws_iam_role.lambda_ingest.name
  policy_arn = aws_iam_policy.lambda_ingest.arn
}

resource "aws_iam_role" "lambda_bot" {
  name               = "tf-${local.lambda_bot_function_name}-role"
  assume_role_policy = data.aws_iam_policy_document.lambda_assume_role.json
}

data "aws_iam_policy_document" "lambda_bot_permissions" {
  statement {
    sid    = "WriteOwnCloudWatchLogs"
    effect = "Allow"
    actions = [
      "logs:CreateLogStream",
      "logs:PutLogEvents",
    ]
    resources = ["${aws_cloudwatch_log_group.lambda_bot.arn}:*"]
  }

  statement {
    sid    = "ConsumeBotUpdatesQueue"
    effect = "Allow"
    actions = [
      "sqs:ReceiveMessage",
      "sqs:DeleteMessage",
      "sqs:GetQueueAttributes",
    ]
    resources = [aws_sqs_queue.bot_updates.arn]
  }
}

resource "aws_iam_policy" "lambda_bot" {
  name   = "tf-${local.lambda_bot_function_name}-policy"
  policy = data.aws_iam_policy_document.lambda_bot_permissions.json
}

resource "aws_iam_role_policy_attachment" "lambda_bot" {
  role       = aws_iam_role.lambda_bot.name
  policy_arn = aws_iam_policy.lambda_bot.arn
}

# ------------------------------------------------------------------------------
# Lambda Function + Public Function URL (no VPC, no API Gateway, ARM64, 256 MB)
# ------------------------------------------------------------------------------

resource "aws_lambda_function" "ingest" {
  function_name    = local.lambda_function_name
  role             = aws_iam_role.lambda_ingest.arn
  runtime          = "nodejs24.x"
  architectures    = ["arm64"]
  handler          = "index.handler"
  memory_size      = 256
  timeout          = 10
  filename         = var.lambda_zip_path
  source_code_hash = filebase64sha256(var.lambda_zip_path)

  # Must stay <= INFO (enforced by var.application_log_level): with log_format = "JSON",
  # Lambda host filtering drops stdout lines below application_log_level, and CloudWatch
  # EMF metric payloads are emitted at INFO.
  logging_config {
    log_format            = "JSON"
    application_log_level = var.application_log_level
    system_log_level      = "WARN"
    log_group             = aws_cloudwatch_log_group.lambda_ingest.name
  }

  environment {
    variables = {
      APP_VERSION                   = var.app_version
      SQS_QUEUE_URL                 = aws_sqs_queue.bot_updates.url
      TELEGRAM_WEBHOOK_SECRET_TOKEN = var.telegram_webhook_secret_token
    }
  }

  tags = {
    app_version = var.app_version
  }

  depends_on = [
    aws_cloudwatch_log_group.lambda_ingest,
    aws_iam_role_policy_attachment.lambda_ingest,
  ]
}

resource "aws_lambda_function_url" "ingest" {
  function_name      = aws_lambda_function.ingest.function_name
  authorization_type = "NONE"
}

resource "aws_lambda_permission" "allow_public_function_url" {
  statement_id           = "AllowPublicFunctionUrlInvokeUrl"
  action                 = "lambda:InvokeFunctionUrl"
  function_name          = aws_lambda_function.ingest.function_name
  principal              = "*"
  function_url_auth_type = "NONE"
}

resource "aws_lambda_permission" "allow_public_function_url_invoke" {
  statement_id             = "AllowPublicFunctionUrlInvokeFunction"
  action                   = "lambda:InvokeFunction"
  function_name            = aws_lambda_function.ingest.function_name
  principal                = "*"
  invoked_via_function_url = true
}

# ------------------------------------------------------------------------------
# Bot Worker Lambda + SQS FIFO Trigger (ARM64, 256 MB, Partial Batch Failures)
# ------------------------------------------------------------------------------

resource "aws_lambda_function" "bot" {
  function_name    = local.lambda_bot_function_name
  role             = aws_iam_role.lambda_bot.arn
  runtime          = "nodejs24.x"
  architectures    = ["arm64"]
  handler          = "index.handler"
  memory_size      = 256
  timeout          = 30
  filename         = var.lambda_bot_zip_path
  source_code_hash = filebase64sha256(var.lambda_bot_zip_path)

  # Must stay <= INFO (enforced by var.application_log_level): with log_format = "JSON",
  # Lambda host filtering drops stdout lines below application_log_level, and CloudWatch
  # EMF metric payloads are emitted at INFO.
  logging_config {
    log_format            = "JSON"
    application_log_level = var.application_log_level
    system_log_level      = "WARN"
    log_group             = aws_cloudwatch_log_group.lambda_bot.name
  }

  environment {
    variables = {
      APP_VERSION        = var.app_version
      TELEGRAM_BOT_TOKEN = var.telegram_bot_token
    }
  }

  tags = {
    app_version = var.app_version
  }

  depends_on = [
    aws_cloudwatch_log_group.lambda_bot,
    aws_iam_role_policy_attachment.lambda_bot,
  ]
}

resource "aws_lambda_event_source_mapping" "bot_updates" {
  event_source_arn        = aws_sqs_queue.bot_updates.arn
  function_name           = aws_lambda_function.bot.arn
  batch_size              = 5
  enabled                 = true
  function_response_types = ["ReportBatchItemFailures"]

  scaling_config {
    maximum_concurrency = 2
  }
}

# ------------------------------------------------------------------------------
# Optional DLQ Alarm (Always Free when alert_email is set)
# ------------------------------------------------------------------------------

resource "aws_sns_topic" "dlq_alerts" {
  count = var.alert_email != "" ? 1 : 0
  name  = "${local.name_prefix}-dlq-alerts"
}

resource "aws_sns_topic_subscription" "dlq_alerts_email" {
  count     = var.alert_email != "" ? 1 : 0
  topic_arn = aws_sns_topic.dlq_alerts[0].arn
  protocol  = "email"
  endpoint  = var.alert_email
}

resource "aws_cloudwatch_metric_alarm" "bot_updates_dlq_not_empty" {
  count               = var.alert_email != "" ? 1 : 0
  alarm_name          = "${local.name_prefix}-bot-updates-dlq-not-empty"
  alarm_description   = "Triggers when at least one message is visible in the bot updates FIFO DLQ."
  namespace           = "AWS/SQS"
  metric_name         = "ApproximateNumberOfMessagesVisible"
  statistic           = "Maximum"
  period              = 300
  evaluation_periods  = 1
  comparison_operator = "GreaterThanThreshold"
  threshold           = 0
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.dlq_alerts[0].arn]

  dimensions = {
    QueueName = aws_sqs_queue.bot_updates_dlq.name
  }
}
