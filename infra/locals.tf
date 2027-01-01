locals {
  name_prefix       = "${var.project_name}-${var.environment}"
  metrics_namespace = "BusInfoBot"

  # Service registry: keep metrics_service in sync with Configs.scala in each Scala module.
  # Add new serverless Lambdas here to keep naming consistent across resources, dashboards, and queries.
  services = {
    ingest = {
      function_name   = "${local.name_prefix}-lambda-ingest"
      metrics_service = "lambda-ingest"
    }
    bot = {
      function_name   = "${local.name_prefix}-lambda-bot"
      metrics_service = "lambda-bot"
    }
  }
}
