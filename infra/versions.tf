terraform {
  required_version = ">= 1.10.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
  }

  # Partial configuration: pass bucket and region via -backend-config at init time.
  # Key kept as serverless-ingest for remote state continuity.
  backend "s3" {
    key          = "bus-info-bot/serverless-ingest/terraform.tfstate"
    use_lockfile = true
    encrypt      = true
  }
}

provider "aws" {
  region = var.aws_region

  default_tags {
    tags = {
      Project     = var.project_name
      Environment = var.environment
      ManagedBy   = "terraform"
      Component   = "serverless"
    }
  }
}
