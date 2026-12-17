# infra/bootstrap

Creates the S3 bucket that holds the Terraform state of every root module of the project, its own included
([ADR-0014](../../docs/adr/0014-serverless-deployment-on-aws.md), decision 8). It is applied **once per AWS account**
and then left alone: everything else (`infra/app`) can be created and destroyed for each demo, this bucket cannot.

## What it creates

| Resource | Why |
|---|---|
| `aws_s3_bucket.state`, named `jar-graph-tfstate-<account id>` | Bucket names are global: the account id makes it unique. One bucket per account, each root module under its own key. `prevent_destroy`, never `force_destroy`. |
| Versioning | Every `apply` stores a new version of the state, so a corrupted or overwritten state can be restored. |
| Lifecycle rule | Versions older than the current one are deleted after 90 days. |
| SSE-S3 encryption | Declared even though S3 encrypts by default, so the intent is visible and drift is detected. |
| Public access block | All four settings on: no ACL or policy can make the state public. |
| Bucket policy | Denies every request not made over TLS (`aws:SecureTransport = false`). A `Deny` wins over any `Allow`. |

Layout of the bucket:

```
s3://jar-graph-tfstate-<account id>/
├── bootstrap/terraform.tfstate   # this module, after the migration below
└── app/terraform.tfstate         # infra/app
```

## Applying it on a new account (once)

The bucket cannot hold the state of the configuration that creates it before it exists, so the first apply keeps the
state locally and then moves it into the bucket.

Prerequisites: Terraform 1.14 or later, AWS credentials for the target account in the environment (`aws login`, then
`$env:AWS_PROFILE = "<profile>"`), region `eu-west-1`.

1. Comment out the `backend "s3"` block in `terraform.tf` (on an account where the bucket already exists, skip to
   "Working on it later").
2. Create the bucket with a local state:

   ```powershell
   terraform init
   terraform plan
   terraform apply
   ```

   The output `bucket_name` is the bucket just created.
3. Restore the `backend "s3"` block, with `bucket` set to that name (a backend cannot use variables: it is read before
   anything else), and move the state into the bucket:

   ```powershell
   terraform init -migrate-state
   ```

   Answer `yes` when Terraform offers to copy the existing state.
4. Check: `terraform plan` answers "No changes", the local `terraform.tfstate` is empty, and the bucket holds
   `bootstrap/terraform.tfstate`. Delete the local `terraform.tfstate.backup`.

## Working on it later

```powershell
terraform init   # connects to the state in the bucket
terraform plan
```

Every `plan` and `apply` takes a lock (`bootstrap/terraform.tfstate.tflock`, `use_lockfile = true`): a second run
waits for it or fails with "Error acquiring the state lock". If a run was killed and the lock was left behind, check
that nobody else is running Terraform, then remove it with `terraform force-unlock <lock id>`.

## Destroying it

Only to close the account down, after every other root module has been destroyed, since their states live here:

1. Move the state back to a local file: remove the `backend "s3"` block and run `terraform init -migrate-state`.
2. Remove `prevent_destroy` from `aws_s3_bucket.state`.
3. Empty the bucket, versions and delete markers included (console: select the bucket, **Empty**): S3 refuses to
   delete a bucket that still holds a version.
4. `terraform destroy`.
