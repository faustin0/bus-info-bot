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
