# -------------------------------------------------------
# Additional Task Policies —
# -------------------------------------------------------
data "aws_iam_role" "worker" {
  name = "${local.service_prefix}-${local.service}"
}

resource "aws_iam_policy" "worker" {
  name        = "ab2d-${module.platform.env}-worker"
  description = "Additional IAM permissions for the AB2D Worker module beyond the base service and platform modules"
  policy      = data.aws_iam_policy_document.worker.json
}

data "aws_iam_policy_document" "worker" {
  statement {
    sid    = "S3BucketAccess"
    effect = "Allow"
    actions = [
      "s3:ListBucket"
    ]
    resources = [
      "arn:aws:s3:::ab2d-${module.platform.env}-data"
    ]
  }

  statement {
    sid    = "S3ObjectAccess"
    effect = "Allow"
    actions = [
      "s3:PutObject",
      "s3:GetObject",
      "s3:DeleteObject",
      "s3:HeadObject"
    ]
    resources = [
      "arn:aws:s3:::ab2d-${module.platform.env}-data/*"
    ]
  }

  # NEWBE beneficiary lists go to the ab2d/ folder of BCDA's bucket
  dynamic "statement" {
    for_each = local.newbe_ids_bucket == null ? [] : [local.newbe_ids_bucket]
    content {
      sid       = "NewbeBucketList"
      effect    = "Allow"
      actions   = ["s3:ListBucket"]
      resources = ["arn:aws:s3:::${statement.value}"]
      condition {
        test     = "StringLike"
        variable = "s3:prefix"
        values   = ["ab2d/*"]
      }
    }
  }

  dynamic "statement" {
    for_each = local.newbe_ids_bucket == null ? [] : [local.newbe_ids_bucket]
    content {
      sid    = "NewbeObjectAccess"
      effect = "Allow"
      actions = [
        "s3:PutObject",
        "s3:GetObject",
        "s3:DeleteObject",
        "s3:AbortMultipartUpload",
        "s3:ListMultipartUploadParts"
      ]
      resources = ["arn:aws:s3:::${statement.value}/ab2d/*"]
    }
  }

  statement {
    sid    = "SQSAccess"
    effect = "Allow"
    actions = [
      "sqs:SendMessage",
      "sqs:ReceiveMessage",
      "sqs:DeleteMessage",
      "sqs:ChangeMessageVisibility",
      "sqs:GetQueueUrl",
      "sqs:GetQueueAttributes"
    ]
    resources = [
      "arn:aws:sqs:${module.platform.primary_region.name}:${module.platform.aws_caller_identity.account_id}:ab2d-${module.platform.env}-worker",
      "arn:aws:sqs:${module.platform.primary_region.name}:${module.platform.aws_caller_identity.account_id}:ab2d-${module.platform.env}-events"
    ]
  }

  statement {
    sid    = "SNSAccess"
    effect = "Allow"
    actions = [
      "sns:CreateTopic",
      "sns:Publish",
      "sns:Subscribe",
      "sns:Unsubscribe",
      "sns:GetTopicAttributes",
      "sns:SetTopicAttributes",
      "sns:ListTopics",
      "sns:DeleteTopic"
    ]
    resources = [
      "arn:aws:sns:${module.platform.primary_region.name}:${module.platform.aws_caller_identity.account_id}:ab2d-${module.platform.env}-*"
    ]
  }

  statement {
    sid    = "SNSListTopics"
    effect = "Allow"
    actions = [
      "sns:ListTopics"
    ]
    resources = ["*"]
  }

  statement {
    sid    = "CloudWatchMetricsAccess"
    effect = "Allow"
    actions = [
      "cloudwatch:PutMetricData"
    ]
    resources = ["*"]
    condition {
      test     = "StringEquals"
      variable = "cloudwatch:namespace"
      values   = ["ab2d/${module.platform.env}/worker"]
    }
  }
}
