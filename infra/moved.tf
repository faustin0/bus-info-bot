# State moves for refactoring existing lambda-ingest resources into module.lambda_ingest
# without recreating live AWS resources. Safe to remove once applied to all active environments.

moved {
  from = aws_cloudwatch_log_group.lambda_ingest
  to   = module.lambda_ingest.aws_cloudwatch_log_group.this
}

moved {
  from = aws_iam_role.lambda_ingest
  to   = module.lambda_ingest.aws_iam_role.this
}

moved {
  from = aws_iam_policy.lambda_ingest
  to   = module.lambda_ingest.aws_iam_policy.this
}

moved {
  from = aws_iam_role_policy_attachment.lambda_ingest
  to   = module.lambda_ingest.aws_iam_role_policy_attachment.this
}

moved {
  from = aws_lambda_function.ingest
  to   = module.lambda_ingest.aws_lambda_function.this
}

moved {
  from = aws_lambda_function_url.ingest
  to   = aws_lambda_function_url.lambda_ingest
}

moved {
  from = aws_lambda_permission.allow_public_function_url
  to   = aws_lambda_permission.lambda_ingest_public_url
}

moved {
  from = aws_lambda_permission.allow_public_function_url_invoke
  to   = aws_lambda_permission.lambda_ingest_public_invoke
}
