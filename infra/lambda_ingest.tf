# ------------------------------------------------------------------------------
# Webhook Ingestion Lambda + Public Function URL (no VPC, no API Gateway)
# ------------------------------------------------------------------------------

module "lambda_ingest" {
  source = "./modules/lambda-service"

  function_name         = local.services.ingest.function_name
  zip_path              = var.lambda_ingest_zip_path
  app_version           = var.app_version
  application_log_level = var.application_log_level
  timeout               = 10

  environment_variables = {
    SQS_QUEUE_URL                 = aws_sqs_queue.bot_updates.url
    TELEGRAM_WEBHOOK_SECRET_TOKEN = var.telegram_webhook_secret_token
  }

  additional_iam_statements = [
    {
      sid       = "SendToBotUpdatesQueue"
      actions   = ["sqs:SendMessage"]
      resources = [aws_sqs_queue.bot_updates.arn]
    },
  ]
}

resource "aws_lambda_function_url" "lambda_ingest" {
  function_name      = module.lambda_ingest.function_name
  authorization_type = "NONE"
}

resource "aws_lambda_permission" "lambda_ingest_public_url" {
  statement_id           = "AllowPublicFunctionUrlInvokeUrl"
  action                 = "lambda:InvokeFunctionUrl"
  function_name          = module.lambda_ingest.function_name
  principal              = "*"
  function_url_auth_type = "NONE"
}

resource "aws_lambda_permission" "lambda_ingest_public_invoke" {
  statement_id             = "AllowPublicFunctionUrlInvokeFunction"
  action                   = "lambda:InvokeFunction"
  function_name            = module.lambda_ingest.function_name
  principal                = "*"
  invoked_via_function_url = true
}
