variable "function_name" {
  description = "Full AWS Lambda function name (e.g. bus-info-bot-prod-lambda-ingest)."
  type        = string
}

variable "zip_path" {
  description = "Path to the deployment zip containing the Lambda handler."
  type        = string
}

variable "app_version" {
  description = "Deployed application version propagated to APP_VERSION and tags."
  type        = string
}

variable "application_log_level" {
  description = "Lambda JSON application log level (must be <= INFO to preserve CloudWatch EMF lines)."
  type        = string
  default     = "INFO"

  validation {
    condition     = contains(["TRACE", "DEBUG", "INFO"], var.application_log_level)
    error_message = "application_log_level must be TRACE, DEBUG, or INFO so Lambda JSON filtering does not drop CloudWatch EMF metric lines."
  }
}

variable "runtime" {
  description = "AWS Lambda runtime identifier."
  type        = string
  default     = "nodejs24.x"
}

variable "architectures" {
  description = "Instruction set architecture for the Lambda function."
  type        = list(string)
  default     = ["arm64"]
}

variable "handler" {
  description = "Lambda handler entrypoint."
  type        = string
  default     = "index.handler"
}

variable "memory_size" {
  description = "Memory allocated to the Lambda function in MB."
  type        = number
  default     = 256
}

variable "timeout" {
  description = "Execution timeout in seconds."
  type        = number
  default     = 10
}

variable "log_retention_in_days" {
  description = "CloudWatch Logs retention period in days."
  type        = number
  default     = 14
}

variable "environment_variables" {
  description = "Additional environment variables merged with APP_VERSION (may include secrets)."
  type        = map(string)
  default     = {}
  sensitive   = true

  validation {
    condition     = !contains(keys(var.environment_variables), "APP_VERSION")
    error_message = "APP_VERSION is managed by the lambda-service module via var.app_version and must not be set in environment_variables."
  }
}

variable "additional_iam_statements" {
  description = "Extra least-privilege IAM policy statements merged with CloudWatch Logs write permissions."
  type = list(object({
    sid       = string
    effect    = optional(string, "Allow")
    actions   = list(string)
    resources = list(string)
  }))
  default = []
}
