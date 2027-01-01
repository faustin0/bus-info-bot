locals {
  # Keep in sync with Configs.scala in modules/lambda-ingest and modules/lambda-bot
  metrics_namespace   = "BusInfoBot"
  metrics_service     = "lambda-ingest"
  bot_metrics_service = "lambda-bot"
}

# ------------------------------------------------------------------------------
# CloudWatch Dashboard (Free Tier: up to 3 dashboards / 50 metrics each)
# ------------------------------------------------------------------------------

resource "aws_cloudwatch_dashboard" "ingest" {
  dashboard_name = "${local.name_prefix}-ingest"

  dashboard_body = jsonencode({
    widgets = [
      {
        type   = "metric"
        x      = 0
        y      = 0
        width  = 12
        height = 6
        properties = {
          title   = "Webhook Requests by Outcome"
          view    = "timeSeries"
          stacked = true
          region  = var.aws_region
          stat    = "Sum"
          period  = 300
          yAxis   = { left = { min = 0 } }
          metrics = [
            [local.metrics_namespace, "WebhookRequests", "Service", local.metrics_service, "Outcome", "accepted", { label = "accepted", color = "#2ca02c" }],
            [local.metrics_namespace, "WebhookRequests", "Service", local.metrics_service, "Outcome", "ignored", { label = "ignored", color = "#7f7f7f" }],
            [local.metrics_namespace, "WebhookRequests", "Service", local.metrics_service, "Outcome", "unauthorized", { label = "unauthorized", color = "#ff7f0e" }],
            [local.metrics_namespace, "WebhookRequests", "Service", local.metrics_service, "Outcome", "error", { label = "error", color = "#d62728" }],
          ]
        }
      },
      {
        type   = "metric"
        x      = 12
        y      = 0
        width  = 12
        height = 6
        properties = {
          title   = "Webhook Latency (ms)"
          view    = "timeSeries"
          stacked = false
          region  = var.aws_region
          period  = 300
          yAxis   = { left = { min = 0 } }
          metrics = [
            [local.metrics_namespace, "WebhookLatencyMs", "Service", local.metrics_service, { stat = "Average", label = "Average" }],
            [local.metrics_namespace, "WebhookLatencyMs", "Service", local.metrics_service, { stat = "p95", label = "p95" }],
            [local.metrics_namespace, "WebhookLatencyMs", "Service", local.metrics_service, { stat = "Maximum", label = "Maximum" }],
          ]
        }
      },
      {
        type   = "metric"
        x      = 0
        y      = 6
        width  = 12
        height = 6
        properties = {
          title   = "Lambda Invocations, Errors & Throttles"
          view    = "timeSeries"
          stacked = false
          region  = var.aws_region
          stat    = "Sum"
          period  = 300
          yAxis   = { left = { min = 0 } }
          metrics = [
            ["AWS/Lambda", "Invocations", "FunctionName", aws_lambda_function.ingest.function_name, { label = "Invocations", color = "#1f77b4" }],
            ["AWS/Lambda", "Errors", "FunctionName", aws_lambda_function.ingest.function_name, { label = "Errors", color = "#d62728" }],
            ["AWS/Lambda", "Throttles", "FunctionName", aws_lambda_function.ingest.function_name, { label = "Throttles", color = "#ff7f0e" }],
          ]
        }
      },
      {
        type   = "metric"
        x      = 12
        y      = 6
        width  = 12
        height = 6
        properties = {
          title   = "Lambda Duration (ms)"
          view    = "timeSeries"
          stacked = false
          region  = var.aws_region
          period  = 300
          yAxis   = { left = { min = 0 } }
          metrics = [
            ["AWS/Lambda", "Duration", "FunctionName", aws_lambda_function.ingest.function_name, { stat = "Average", label = "Average" }],
            ["AWS/Lambda", "Duration", "FunctionName", aws_lambda_function.ingest.function_name, { stat = "p95", label = "p95" }],
            ["AWS/Lambda", "Duration", "FunctionName", aws_lambda_function.ingest.function_name, { stat = "Maximum", label = "Maximum" }],
          ]
        }
      },
      {
        type   = "metric"
        x      = 0
        y      = 12
        width  = 12
        height = 6
        properties = {
          title   = "SQS FIFO Queue"
          view    = "timeSeries"
          stacked = false
          region  = var.aws_region
          period  = 300
          yAxis   = { left = { min = 0 } }
          metrics = [
            ["AWS/SQS", "NumberOfMessagesSent", "QueueName", aws_sqs_queue.bot_updates.name, { stat = "Sum", label = "Sent" }],
            ["AWS/SQS", "NumberOfMessagesReceived", "QueueName", aws_sqs_queue.bot_updates.name, { stat = "Sum", label = "Received" }],
            ["AWS/SQS", "ApproximateNumberOfMessagesVisible", "QueueName", aws_sqs_queue.bot_updates.name, { stat = "Maximum", label = "Visible" }],
            ["AWS/SQS", "ApproximateNumberOfMessagesNotVisible", "QueueName", aws_sqs_queue.bot_updates.name, { stat = "Maximum", label = "In-flight" }],
          ]
        }
      },
      {
        type   = "metric"
        x      = 12
        y      = 12
        width  = 12
        height = 6
        properties = {
          title   = "SQS DLQ"
          view    = "timeSeries"
          stacked = false
          region  = var.aws_region
          period  = 300
          yAxis   = { left = { min = 0 } }
          metrics = [
            ["AWS/SQS", "ApproximateNumberOfMessagesVisible", "QueueName", aws_sqs_queue.bot_updates_dlq.name, { stat = "Maximum", label = "Visible", color = "#d62728" }],
            ["AWS/SQS", "NumberOfMessagesSent", "QueueName", aws_sqs_queue.bot_updates_dlq.name, { stat = "Sum", label = "Sent", color = "#ff7f0e" }],
          ]
        }
      },
      {
        type   = "metric"
        x      = 0
        y      = 18
        width  = 12
        height = 6
        properties = {
          title   = "Bot Updates by Outcome"
          view    = "timeSeries"
          stacked = true
          region  = var.aws_region
          stat    = "Sum"
          period  = 300
          yAxis   = { left = { min = 0 } }
          metrics = [
            [local.metrics_namespace, "BotUpdates", "Service", local.bot_metrics_service, "Outcome", "replied", { label = "replied", color = "#2ca02c" }],
            [local.metrics_namespace, "BotUpdates", "Service", local.bot_metrics_service, "Outcome", "ignored", { label = "ignored", color = "#7f7f7f" }],
            [local.metrics_namespace, "BotUpdates", "Service", local.bot_metrics_service, "Outcome", "error", { label = "error", color = "#d62728" }],
          ]
        }
      },
      {
        type   = "metric"
        x      = 12
        y      = 18
        width  = 12
        height = 6
        properties = {
          title   = "Bot Processing Latency (ms)"
          view    = "timeSeries"
          stacked = false
          region  = var.aws_region
          period  = 300
          yAxis   = { left = { min = 0 } }
          metrics = [
            [local.metrics_namespace, "BotLatencyMs", "Service", local.bot_metrics_service, { stat = "Average", label = "Average" }],
            [local.metrics_namespace, "BotLatencyMs", "Service", local.bot_metrics_service, { stat = "p95", label = "p95" }],
            [local.metrics_namespace, "BotLatencyMs", "Service", local.bot_metrics_service, { stat = "Maximum", label = "Maximum" }],
          ]
        }
      },
      {
        type   = "metric"
        x      = 0
        y      = 24
        width  = 12
        height = 6
        properties = {
          title   = "Bot Lambda Invocations, Errors & Throttles"
          view    = "timeSeries"
          stacked = false
          region  = var.aws_region
          stat    = "Sum"
          period  = 300
          yAxis   = { left = { min = 0 } }
          metrics = [
            ["AWS/Lambda", "Invocations", "FunctionName", aws_lambda_function.bot.function_name, { label = "Invocations", color = "#1f77b4" }],
            ["AWS/Lambda", "Errors", "FunctionName", aws_lambda_function.bot.function_name, { label = "Errors", color = "#d62728" }],
            ["AWS/Lambda", "Throttles", "FunctionName", aws_lambda_function.bot.function_name, { label = "Throttles", color = "#ff7f0e" }],
          ]
        }
      },
      {
        type   = "metric"
        x      = 12
        y      = 24
        width  = 12
        height = 6
        properties = {
          title   = "Bot Lambda Duration (ms)"
          view    = "timeSeries"
          stacked = false
          region  = var.aws_region
          period  = 300
          yAxis   = { left = { min = 0 } }
          metrics = [
            ["AWS/Lambda", "Duration", "FunctionName", aws_lambda_function.bot.function_name, { stat = "Average", label = "Average" }],
            ["AWS/Lambda", "Duration", "FunctionName", aws_lambda_function.bot.function_name, { stat = "p95", label = "p95" }],
            ["AWS/Lambda", "Duration", "FunctionName", aws_lambda_function.bot.function_name, { stat = "Maximum", label = "Maximum" }],
          ]
        }
      },
    ]
  })
}

# ------------------------------------------------------------------------------
# Saved CloudWatch Logs Insights Queries (free to store; billed only on run)
# ------------------------------------------------------------------------------

resource "aws_cloudwatch_query_definition" "app_logs" {
  name = "${local.name_prefix}/app-logs"
  log_group_names = [
    aws_cloudwatch_log_group.lambda_ingest.name,
    aws_cloudwatch_log_group.lambda_bot.name,
  ]

  query_string = <<-EOT
    fields
      @timestamp,
      timestamp,
      level,
      message,
      logger,
      service.name,
      service.version,
      faas.invocation_id,
      trace_id,
      span_id,
      attributes.reason,
      attributes.sqs_message_id,
      attributes.update_id,
      attributes.chat_id,
      attributes.e2e_latency_ms,
      error.type,
      error.message,
      error.cause,
      error.stack_trace
    | filter not ispresent(_aws.Timestamp)
    | sort @timestamp desc
    | limit 1000
  EOT
}

resource "aws_cloudwatch_query_definition" "errors_and_warnings" {
  name = "${local.name_prefix}/errors-and-warnings"
  log_group_names = [
    aws_cloudwatch_log_group.lambda_ingest.name,
    aws_cloudwatch_log_group.lambda_bot.name,
  ]

  query_string = <<-EOT
    fields
      @timestamp,
      level,
      service.name,
      message,
      faas.invocation_id,
      trace_id,
      attributes.reason,
      attributes.sqs_message_id,
      attributes.update_id,
      attributes.chat_id,
      attributes.e2e_latency_ms,
      error.type,
      error.message,
      error.cause,
      error.stack_trace
    | filter not ispresent(_aws.Timestamp) and level in ["WARN", "ERROR"]
    | sort @timestamp desc
    | limit 500
  EOT
}

resource "aws_cloudwatch_query_definition" "trace_lookup" {
  name = "${local.name_prefix}/trace-lookup"
  log_group_names = [
    aws_cloudwatch_log_group.lambda_ingest.name,
    aws_cloudwatch_log_group.lambda_bot.name,
  ]

  query_string = <<-EOT
    fields
      @timestamp,
      level,
      service.name,
      message,
      trace_id,
      span_id,
      faas.invocation_id,
      attributes.reason,
      attributes.sqs_message_id,
      attributes.update_id,
      attributes.chat_id,
      attributes.e2e_latency_ms,
      Outcome,
      WebhookLatencyMs,
      BotLatencyMs,
      e2e_latency_ms,
      error.type,
      error.message
    | filter ispresent(trace_id)
    # | filter trace_id = "<replace-with-trace-id>"
    | sort @timestamp asc
    | limit 200
  EOT
}

resource "aws_cloudwatch_query_definition" "outcome_breakdown" {
  name            = "${local.name_prefix}/outcome-breakdown"
  log_group_names = [aws_cloudwatch_log_group.lambda_ingest.name]

  query_string = <<-EOT
    filter ispresent(_aws.Timestamp)
    | stats
        sum(WebhookRequests) as requests,
        avg(WebhookLatencyMs) as avg_ms,
        pct(WebhookLatencyMs, 95) as p95_ms
      by Outcome, bin(5m)
  EOT
}

resource "aws_cloudwatch_query_definition" "bot_outcome_breakdown" {
  name            = "${local.name_prefix}/bot-outcome-breakdown"
  log_group_names = [aws_cloudwatch_log_group.lambda_bot.name]

  query_string = <<-EOT
    filter ispresent(_aws.Timestamp)
    | stats
        sum(BotUpdates) as updates,
        avg(BotLatencyMs) as avg_ms,
        pct(BotLatencyMs, 95) as p95_ms
      by Outcome, bin(5m)
  EOT
}
