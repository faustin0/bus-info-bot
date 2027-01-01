# ------------------------------------------------------------------------------
# Bot Worker Lambda + SQS FIFO Trigger (Partial Batch Failures)
# ------------------------------------------------------------------------------

module "lambda_bot" {
  source = "./modules/lambda-service"

  function_name         = local.services.bot.function_name
  zip_path              = var.lambda_bot_zip_path
  app_version           = var.app_version
  application_log_level = var.application_log_level
  timeout               = 30

  environment_variables = {
    TELEGRAM_BOT_TOKEN = var.telegram_bot_token
  }

  additional_iam_statements = [
    {
      sid = "ConsumeBotUpdatesQueue"
      actions = [
        "sqs:ReceiveMessage",
        "sqs:DeleteMessage",
        "sqs:GetQueueAttributes",
      ]
      resources = [aws_sqs_queue.bot_updates.arn]
    },
  ]
}

resource "aws_lambda_event_source_mapping" "lambda_bot_updates" {
  event_source_arn        = aws_sqs_queue.bot_updates.arn
  function_name           = module.lambda_bot.function_arn
  batch_size              = 5
  enabled                 = true
  function_response_types = ["ReportBatchItemFailures"]

  scaling_config {
    maximum_concurrency = 2
  }
}
