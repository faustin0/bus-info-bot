output "lambda_function_url" {
  description = "Public HTTPS Function URL for Telegram webhook ingestion."
  value       = aws_lambda_function_url.ingest.function_url
}

output "sqs_main_queue_url" {
  description = "URL of the primary SQS FIFO queue receiving Telegram updates."
  value       = aws_sqs_queue.bot_updates.url
}

output "sqs_dlq_url" {
  description = "URL of the SQS FIFO dead-letter queue."
  value       = aws_sqs_queue.bot_updates_dlq.url
}
