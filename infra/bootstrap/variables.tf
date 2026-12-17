locals {
  name_prefix = "jar-graph"
  bucket_name = "${local.name_prefix}-tfstate-${data.aws_caller_identity.current.account_id}"
}