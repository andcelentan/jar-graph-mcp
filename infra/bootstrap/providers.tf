provider "aws" {
  region = "eu-west-1"
  default_tags {
    tags = {
      Project   = "jar-graph-mcp"
      ManagedBy = "terraform"
    }
  }
}