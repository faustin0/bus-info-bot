variable "aws_region" {
  description = "AWS region where the serverless stack is deployed."
  type        = string
  default     = "eu-central-1"
}

variable "project_name" {
  description = "Project prefix used to name AWS resources."
  type        = string
  default     = "bus-info-bot"
}

variable "environment" {
  description = "Deployment environment name (e.g. prod, staging)."
  type        = string
  default     = "prod"
}

variable "lambda_ingest_zip_path" {
  description = "Path to the lambda-ingest.zip deployment package containing index.mjs."
  type        = string
}

variable "lambda_bot_zip_path" {
  description = "Path to the lambda-bot.zip deployment package containing index.mjs."
  type        = string
}

variable "telegram_webhook_secret_token" {
  description = "Expected X-Telegram-Bot-Api-Secret-Token header value for webhook authentication."
  type        = string
  sensitive   = true

  validation {
    condition     = length(trimspace(var.telegram_webhook_secret_token)) > 0
    error_message = "telegram_webhook_secret_token must not be empty."
  }
}

variable "telegram_bot_token" {
  description = "Telegram Bot API token (@BotFather) used by lambda-bot to send replies."
  type        = string
  sensitive   = true

  validation {
    condition     = length(trimspace(var.telegram_bot_token)) > 0
    error_message = "telegram_bot_token must not be empty."
  }
}

variable "alert_email" {
  description = "Optional email address to receive CloudWatch alerts when messages land in the DLQ. Leave empty to disable."
  type        = string
  default     = ""
}

variable "app_version" {
  description = "Deployed application version (Git tag or PR identifier)"
  type        = string
  default     = "dev"
}

variable "application_log_level" {
  description = "Lambda JSON application log level filter (must be <= INFO to preserve CloudWatch EMF metric lines)."
  type        = string
  default     = "INFO"

  validation {
    condition     = contains(["TRACE", "DEBUG", "INFO"], var.application_log_level)
    error_message = "application_log_level must be TRACE, DEBUG, or INFO so Lambda JSON filtering does not drop CloudWatch EMF metric lines."
  }
}
