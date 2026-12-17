output "bucket_name" {
  description = "Bucket generated name."
  value       = aws_s3_bucket.state.bucket
}