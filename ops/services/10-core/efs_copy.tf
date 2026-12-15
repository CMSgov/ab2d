# When enable_efs_copy is enabled, this ec2 instance in the efs-copy-client security group can mount the env's EFS and
# and the parent env's EFS and manually mount + copy from source to destination
# These resources exist in the ephemeral env's state.

locals {
  efs_copy_name = "${local.service_prefix}-efs-copy"
}

data "aws_efs_file_system" "parent" {
  count          = var.enable_efs_copy ? 1 : 0
  creation_token = "ab2d-${local.parent_env}-efs"
}

data "aws_security_group" "parent_efs" {
  count  = var.enable_efs_copy ? 1 : 0
  name   = "ab2d-${local.parent_env}-efs"
  vpc_id = local.vpc_id
}

data "aws_ami" "al2023" {
  count       = var.enable_efs_copy && var.efs_copy_ami_id == null ? 1 : 0
  most_recent = true
  owners      = ["amazon"]

  filter {
    name   = "name"
    values = ["al2023-ami-2023.*-x86_64"]
  }
}

resource "aws_security_group" "efs_copy_client" {
  count = var.enable_efs_copy ? 1 : 0

  name        = "${local.service_prefix}-efs-copy-client"
  description = "EFS copy host"
  vpc_id      = local.vpc_id
  tags        = merge(var.efs_copy_tags, { Name = "${local.service_prefix}-efs-copy-client" })

  egress {
    description = "Default outbound"
    from_port   = 0
    to_port     = 0
    protocol    = "-1"
    cidr_blocks = ["0.0.0.0/0"]
  }

  lifecycle {
    precondition {
      condition     = module.platform.is_ephemeral_env && var.dedicated_efs
      error_message = "enable_efs_copy is only supported in ephemeral environments with dedicated_efs = true."
    }
    precondition {
      condition     = alltrue([for k in ["owner", "ticket", "expiry"] : contains(keys(var.efs_copy_tags), k)])
      error_message = "efs_copy_tags must include owner, ticket and expiry."
    }
  }
}

resource "aws_security_group_rule" "efs_copy_to_own_efs" {
  count = var.enable_efs_copy ? 1 : 0

  type                     = "ingress"
  description              = "NFS from EFS copy host"
  from_port                = 2049
  to_port                  = 2049
  protocol                 = "tcp"
  source_security_group_id = aws_security_group.efs_copy_client[0].id
  security_group_id        = aws_security_group.efs[0].id
}

resource "aws_security_group_rule" "efs_copy_to_parent_efs" {
  count = var.enable_efs_copy ? 1 : 0

  type                     = "ingress"
  description              = "NFS from ${local.service_prefix} EFS copy host"
  from_port                = 2049
  to_port                  = 2049
  protocol                 = "tcp"
  source_security_group_id = aws_security_group.efs_copy_client[0].id
  security_group_id        = data.aws_security_group.parent_efs[0].id
}

resource "aws_iam_role" "efs_copy" {
  count = var.enable_efs_copy ? 1 : 0

  name                 = local.efs_copy_name
  path                 = "/delegatedadmin/developer/"
  permissions_boundary = data.aws_iam_policy.developer_boundary_policy.arn
  tags                 = var.efs_copy_tags

  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Action    = "sts:AssumeRole"
        Effect    = "Allow"
        Principal = { Service = ["ec2.amazonaws.com"] }
      },
    ]
  })
}

data "aws_iam_policy_document" "efs_copy" {
  count = var.enable_efs_copy ? 1 : 0

  statement {
    sid       = "MountSource"
    actions   = ["elasticfilesystem:ClientMount"]
    resources = [aws_efs_file_system.efs[0].arn]
  }

  statement {
    sid = "MountWriteDestination"
    actions = [
      "elasticfilesystem:ClientMount",
      "elasticfilesystem:ClientWrite",
      "elasticfilesystem:ClientRootAccess"
    ]
    resources = [data.aws_efs_file_system.parent[0].arn]
  }

  statement {
    sid = "EnvCMKAccess"
    actions = [
      "kms:Decrypt",
      "kms:GenerateDataKey"
    ]
    resources = [local.env_key_alias.target_key_arn]
  }
}

resource "aws_iam_policy" "efs_copy" {
  count = var.enable_efs_copy ? 1 : 0

  name   = local.efs_copy_name
  path   = "/delegatedadmin/developer/"
  policy = data.aws_iam_policy_document.efs_copy[0].json
}

resource "aws_iam_role_policy_attachment" "efs_copy" {
  for_each = var.enable_efs_copy ? {
    efs = aws_iam_policy.efs_copy[0].arn
    ssm = "arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore"
    cms = data.aws_iam_policy.cms_cloud_ssm_iam.arn
  } : {}

  role       = aws_iam_role.efs_copy[0].name
  policy_arn = each.value
}

resource "aws_iam_instance_profile" "efs_copy" {
  count = var.enable_efs_copy ? 1 : 0

  name = local.efs_copy_name
  path = "/delegatedadmin/developer/"
  role = aws_iam_role.efs_copy[0].name
}

resource "aws_launch_template" "efs_copy" {
  count = var.enable_efs_copy ? 1 : 0

  name                   = local.efs_copy_name
  image_id               = coalesce(var.efs_copy_ami_id, one(data.aws_ami.al2023[*].id))
  instance_type          = var.efs_copy_instance_type
  vpc_security_group_ids = [aws_security_group.efs_copy_client[0].id]
  tags                   = var.efs_copy_tags

  iam_instance_profile {
    arn = aws_iam_instance_profile.efs_copy[0].arn
  }

  metadata_options {
    http_endpoint = "enabled"
    http_tokens   = "required"
  }

  block_device_mappings {
    device_name = "/dev/xvda"
    ebs {
      volume_size = 30
      volume_type = "gp3"
      encrypted   = true
      kms_key_id  = local.env_key_alias.target_key_arn
    }
  }

  user_data = base64encode(<<-EOF
    #!/bin/bash
    dnf install -y nfs-utils rsync amazon-efs-utils tmux
    mkdir -p /mnt/src /mnt/dst
  EOF
  )

  tag_specifications {
    resource_type = "instance"
    tags          = merge(var.efs_copy_tags, { Name = local.efs_copy_name })
  }

  tag_specifications {
    resource_type = "volume"
    tags          = merge(var.efs_copy_tags, { Name = local.efs_copy_name })
  }
}

resource "aws_instance" "efs_copy" {
  count = var.enable_efs_copy ? 1 : 0

  subnet_id                   = sort(tolist(local.private_subnets))[0]
  associate_public_ip_address = false

  launch_template {
    id      = aws_launch_template.efs_copy[0].id
    version = aws_launch_template.efs_copy[0].latest_version
  }
}

output "efs_copy_instance_id" {
  description = "EFS copy host instance ID, for `aws ssm start-session --target`."
  value       = one(aws_instance.efs_copy[*].id)
}

output "efs_copy_source_file_system_id" {
  description = "This environment's EFS (mount read-only at /mnt/src)."
  value       = var.enable_efs_copy ? aws_efs_file_system.efs[0].id : null
}

output "efs_copy_destination_file_system_id" {
  description = "Parent environment's EFS (mount read-write at /mnt/dst)."
  value       = one(data.aws_efs_file_system.parent[*].id)
}
