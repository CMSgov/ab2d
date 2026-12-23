terraform {
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6"
    }
  }
}

module "data_db_writer_instance" {
  source = "github.com/CMSgov/beneficiary-fhir-data//ops/terraform-modules/general/data-db-writer-instance?ref=2.248.0"

  cluster_identifier = data.aws_rds_cluster.this.cluster_identifier
}

module "platform" {
  source    = "github.com/CMSgov/cdap//terraform/modules/platform?ref=038e36fd89006bb1c9bc45cafcce8b17b392fe7f"
  providers = { aws = aws, aws.secondary = aws.secondary }

  app          = local.app
  env          = local.env
  root_module  = "https://github.com/CMSgov/ab2d/tree/main/ops/services/30-worker"
  service      = local.service
  ssm_root_map = local.ssm_root_map
}

locals {
  default_tags = module.platform.default_tags
  env          = terraform.workspace
  service      = "worker"

  # BCDA bucket for NEWBE beneficiary lists. Only dev and test have one for now.
  # Defining a bucket for an environment also sets AB2D_NEWBE_ENABLED=true there.
  newbe_ids_bucket = lookup({
    dev  = "bcda-dev-shared-export-job-files-c32837fbd210f702147277be17"
    test = "bcda-test-shared-export-job-files-dcaf53fcc3bcdf7624779d889e"
  }, local.env, null)

  ssm_root_map = {
    common    = "/ab2d/${local.env}/common"
    core      = "/ab2d/${local.env}/core"
    contracts = "/ab2d/${local.env}/contracts"
    worker    = "/ab2d/${local.env}/worker"
  }

  bfd_insights = "none"

  #TODO in honor of Ben "Been Jammin'" Hesford
  benv = lookup({
    "dev"     = "ab2d-dev"
    "test"    = "ab2d-east-impl"
    "prod"    = "ab2d-east-prod"
    "sandbox" = "ab2d-sbx-sandbox"
  }, local.parent_env, local.env)

  bfd_url = lookup({
    prod = "https://prod.fhir.bfd.cmscloud.local"
  }, local.parent_env, "https://prod-sbx.fhir.bfd.cmscloud.local")

  bfd_url_v3 = lookup({
    prod = "https://prod.fhirv3.bfd.cmscloud.local"
  }, local.parent_env, "https://sandbox.fhirv3.bfd.cmscloud.local")

  ab2d_efs_mount                = "/mnt/efs"
  aws_region                    = module.platform.primary_region.name
  bfd_keystore_location         = nonsensitive(module.platform.ssm.worker.bfd_keystore_location.value)
  bfd_keystore_password_arn     = nonsensitive(module.platform.ssm.worker.bfd_keystore_password.arn)
  bfd_keystore_base64_arn       = nonsensitive(module.platform.ssm.worker.bfd_keystore_base64.arn)
  bfd_server_public_cert_arn    = nonsensitive(module.platform.ssm.worker.bfd_truststore_cert.arn)
  bfd_v3_server_public_cert_arn = nonsensitive(module.platform.ssm.worker.bfd_v3_truststore_cert.arn)
  vpc_id                        = module.platform.vpc_id
  rds_writer_az                 = module.data_db_writer_instance.writer.availability_zone
  writer_adjacent_subnets       = [for subnet in module.platform.private_subnets : subnet.id if subnet.availability_zone == local.rds_writer_az]

  ecs_task_def_cpu_worker    = module.platform.parent_env == "prod" ? 16384 : 4096
  ecs_task_def_memory_worker = module.platform.parent_env == "prod" ? 32768 : 8192
  max_concurrent_eob_jobs    = "2"
  worker_desired_instances   = 1

  ab2d_db_host             = data.aws_rds_cluster.this.endpoint
  db_name_arn              = nonsensitive(module.platform.ssm.core.database_name.arn)
  db_password_arn          = nonsensitive(module.platform.ssm.core.database_password.arn)
  db_username_arn          = nonsensitive(module.platform.ssm.core.database_user.arn)
  contracts_url            = module.platform.ssm.contracts.url.value
  slack_alert_webhooks_arn = nonsensitive(module.platform.ssm.common.slack_alert_webhooks.arn)
  slack_trace_webhooks_arn = nonsensitive(module.platform.ssm.common.slack_trace_webhooks.arn)

  # Use the provided image tag or get the first, human-readable image tag, favoring a tag with 'latest' in its name if it should exist.
  worker_image_repo = split("@", data.aws_ecr_image.worker.image_uri)[0]
  worker_image_tag  = coalesce(var.worker_service_image_tag, flatten([[for t in data.aws_ecr_image.worker.image_tags : t if strcontains(t, "latest")], data.aws_ecr_image.worker.image_tags])[0])
  worker_image_uri  = "${local.worker_image_repo}:${local.worker_image_tag}"
}

resource "aws_security_group_rule" "egress_worker" {
  type              = "egress"
  description       = "Allow all egress"
  from_port         = "0"
  to_port           = "0"
  protocol          = "-1"
  cidr_blocks       = ["0.0.0.0/0"]
  security_group_id = data.aws_security_group.worker.id
}

resource "aws_security_group_rule" "db_access_worker" {
  type                     = "ingress"
  description              = "${local.service_prefix} worker connections"
  from_port                = 5432
  to_port                  = 5432
  protocol                 = "tcp"
  source_security_group_id = data.aws_security_group.worker.id
  security_group_id        = data.aws_security_group.db.id
}

resource "aws_security_group_rule" "efs_ingress" {
  type                     = "ingress"
  description              = "NFS"
  from_port                = 2049
  to_port                  = 2049
  protocol                 = "tcp"
  source_security_group_id = data.aws_security_group.worker.id
  security_group_id        = coalesce(one(data.aws_security_groups.own_efs.ids), data.aws_security_group.efs.id)
}

data "aws_sqs_queue" "events" {
  name = "${local.service_prefix}-events"
}

module "cluster" {
  source   = "github.com/CMSgov/cdap//terraform/modules/cluster?ref=8a6527c0689bb46ae0e74bd47e4087ab59cff1b0"
  platform = module.platform
}

module "service" {
  source = "github.com/CMSgov/cdap//terraform/modules/service?ref=038e36fd89006bb1c9bc45cafcce8b17b392fe7f"

  cluster_arn                       = module.cluster.this.arn
  cpu                               = local.ecs_task_def_cpu_worker
  desired_count                     = local.worker_desired_instances
  force_new_deployment              = anytrue([var.force_worker_deployment, var.worker_service_image_tag != null])
  health_check_grace_period_seconds = null
  image                             = local.worker_image_uri
  memory                            = local.ecs_task_def_memory_worker
  platform                          = module.platform
  security_groups                   = [data.aws_security_group.worker.id]
  subnets                           = local.writer_adjacent_subnets
  additional_task_role_policies     = { worker = aws_iam_policy.worker.arn }

  container_environment = concat([
    { name = "AB2D_BFD_INSIGHTS", value = local.bfd_insights }, #FIXME: Is this even used?
    { name = "AB2D_BFD_KEYSTORE_LOCATION", value = local.bfd_keystore_location },
    { name = "AB2D_BFD_URL", value = local.bfd_url },
    { name = "AB2D_BFD_URL_V3", value = local.bfd_url_v3 },
    { name = "AB2D_DB_HOST", value = local.ab2d_db_host },
    { name = "AB2D_DB_PORT", value = "5432" },
    { name = "AB2D_DB_SSL_MODE", value = "require" },
    { name = "AB2D_EFS_MOUNT", value = local.ab2d_efs_mount },
    { name = "AB2D_EXECUTION_ENV", value = local.benv },
    { name = "AB2D_JOB_POOL_CORE_SIZE", value = local.max_concurrent_eob_jobs },
    { name = "AB2D_JOB_POOL_MAX_SIZE", value = local.max_concurrent_eob_jobs },
    { name = "AWS_SQS_FEATURE_FLAG", value = "true" }, #FIXME: Is this even used?
    { name = "AWS_SQS_URL", value = data.aws_sqs_queue.events.url },
    { name = "AWS_SNS_TOPIC_PREFIX", value = "ab2d-${local.parent_env}" },
    { name = "IMAGE_VERSION", value = local.worker_image_tag },
    { name = "MICROSERVICES_URL", value = local.contracts_url },
    { name = "DD_DYNAMIC_INSTRUMENTATION_ENABLED", value = "false" },
    { name = "DD_EXCEPTION_REPLAY_ENABLED", value = "false" },
    { name = "DD_CODE_ORIGIN_FOR_SPANS_ENABLED", value = "false" }
    ],
    local.newbe_ids_bucket == null ? [] : [
      { name = "AB2D_NEWBE_ENABLED", value = "true" },
      { name = "AB2D_NEWBE_IDS_BUCKET", value = local.newbe_ids_bucket }
    ]
  )

  container_secrets = [
    { name = "AB2D_BFD_KEYSTORE_BASE64", valueFrom = local.bfd_keystore_base64_arn },
    { name = "AB2D_BFD_KEYSTORE_PASSWORD", valueFrom = local.bfd_keystore_password_arn },
    { name = "AB2D_BFD_TRUSTSTORE_CERT", valueFrom : local.bfd_server_public_cert_arn },
    { name = "AB2D_BFD_V3_TRUSTSTORE_CERT", valueFrom : local.bfd_v3_server_public_cert_arn },
    { name = "AB2D_DB_DATABASE", valueFrom = local.db_name_arn },
    { name = "AB2D_DB_PASSWORD", valueFrom = local.db_password_arn },
    { name = "AB2D_DB_USER", valueFrom = local.db_username_arn },
    { name = "AB2D_SLACK_ALERT_WEBHOOKS", valueFrom = local.slack_alert_webhooks_arn }, #FIXME: Is this even used?
    { name = "AB2D_SLACK_TRACE_WEBHOOKS", valueFrom = local.slack_trace_webhooks_arn }  #FIXME: Is this even used?
  ]

  mount_points = [
    {
      containerPath = local.ab2d_efs_mount,
      sourceVolume  = "efs"
    },
    {
      "containerPath" = "/tmp",
      "sourceVolume"  = "tmp",
      "readOnly"      = false
    },
    {
      "containerPath" = "/var/log",
      "sourceVolume"  = "var_logs",
      "readOnly"      = false
    }
  ]

  volumes = [
    {
      name = "efs"
      efs_volume_configuration = {
        file_system_id     = data.aws_efs_file_system.this.id
        root_directory     = "/"
        transit_encryption = "ENABLED"
        authorization_config = {
          access_point_id = data.aws_efs_access_point.this.id
        }
      }
    },
    {
      name = "tmp"
    },
    {
      name = "var_logs"
    }
  ]

  # CrowdStrike Falcon (CLDSPT-117168). Set to false and re-apply to roll back.
  # entry_point is only used when Falcon is on; it is the image's CMD from worker/Dockerfile.
  enable_crowdstrike_falcon = true
  entry_point               = ["sh", "-c", "exec java -XX:+UseContainerSupport -XX:InitialRAMPercentage=$${JVM_INITIAL_RAM} -XX:MinRAMPercentage=$${JVM_MIN_RAM} -XX:MaxRAMPercentage=$${JVM_MAX_RAM} -javaagent:/usr/src/ab2d-worker/datadog/dd-java-agent.jar -jar worker.jar"]
}
