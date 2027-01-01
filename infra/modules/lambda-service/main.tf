data "aws_iam_policy_document" "assume_role" {
  statement {
    effect  = "Allow"
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["lambda.amazonaws.com"]
    }
  }
}

resource "aws_cloudwatch_log_group" "this" {
  name              = "/aws/lambda/${var.function_name}"
  retention_in_days = var.log_retention_in_days
}

resource "aws_iam_role" "this" {
  name               = "tf-${var.function_name}-role"
  assume_role_policy = data.aws_iam_policy_document.assume_role.json
}

data "aws_iam_policy_document" "permissions" {
  statement {
    sid    = "WriteOwnCloudWatchLogs"
    effect = "Allow"
    actions = [
      "logs:CreateLogStream",
      "logs:PutLogEvents",
    ]
    resources = ["${aws_cloudwatch_log_group.this.arn}:*"]
  }

  dynamic "statement" {
    for_each = var.additional_iam_statements
    content {
      sid       = statement.value.sid
      effect    = statement.value.effect
      actions   = statement.value.actions
      resources = statement.value.resources
    }
  }
}

resource "aws_iam_policy" "this" {
  name   = "tf-${var.function_name}-policy"
  policy = data.aws_iam_policy_document.permissions.json
}

resource "aws_iam_role_policy_attachment" "this" {
  role       = aws_iam_role.this.name
  policy_arn = aws_iam_policy.this.arn
}

resource "aws_lambda_function" "this" {
  function_name    = var.function_name
  role             = aws_iam_role.this.arn
  runtime          = var.runtime
  architectures    = var.architectures
  handler          = var.handler
  memory_size      = var.memory_size
  timeout          = var.timeout
  filename         = var.zip_path
  source_code_hash = filebase64sha256(var.zip_path)

  # Must stay <= INFO (enforced by var.application_log_level): with log_format = "JSON",
  # Lambda host filtering drops stdout lines below application_log_level, and CloudWatch
  # EMF metric payloads are emitted at INFO.
  logging_config {
    log_format            = "JSON"
    application_log_level = var.application_log_level
    system_log_level      = "WARN"
    log_group             = aws_cloudwatch_log_group.this.name
  }

  environment {
    variables = merge(
      { APP_VERSION = var.app_version },
      var.environment_variables,
    )
  }

  tags = {
    app_version = var.app_version
  }

  depends_on = [
    aws_cloudwatch_log_group.this,
    aws_iam_role_policy_attachment.this,
  ]
}
