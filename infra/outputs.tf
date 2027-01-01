output "lambda_ingest_function_name" {
  description = "Name of the webhook ingestion Lambda function."
  value       = module.lambda_ingest.function_name
}

output "lambda_ingest_function_url" {
  description = "Public HTTPS Function URL for Telegram webhook ingestion."
  value       = aws_lambda_function_url.lambda_ingest.function_url
}

output "lambda_bot_function_name" {
  description = "Name of the SQS-triggered bot worker Lambda function."
  value       = module.lambda_bot.function_name
}

output "sqs_bot_updates_queue_url" {
  description = "URL of the primary SQS FIFO queue receiving Telegram updates."
  value       = aws_sqs_queue.bot_updates.url
}

output "sqs_bot_updates_dlq_url" {
  description = "URL of the SQS FIFO dead-letter queue."
  value       = aws_sqs_queue.bot_updates_dlq.url
}

output "cloudwatch_dashboard_url" {
  description = "Direct AWS Console URL for the serverless CloudWatch dashboard."
  value       = "https://${var.aws_region}.console.aws.amazon.com/cloudwatch/home?region=${var.aws_region}#dashboards:name=${aws_cloudwatch_dashboard.serverless.dashboard_name}"
}
