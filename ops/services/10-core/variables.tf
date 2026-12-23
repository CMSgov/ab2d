variable "aurora_snapshot" {
  default     = null
  description = "Desired aurora snapshot on which the aurora cluser is based. Setting this is only meaningful on instantiation and is otherwise ignored."
  type        = string
}

variable "dedicated_efs" {
  default     = false
  description = "Create a dedicated EFS file system in the parent VPC instead of reusing the parent environment's EFS."
  type        = bool
}

variable "enable_efs_copy" {
  default     = false
  description = "Create the copy host that can mount this environment's EFS and the parent environment's EFS."
  type        = bool

  validation {
    condition     = !var.enable_efs_copy || var.dedicated_efs
    error_message = "enable_efs_copy requires dedicated_efs = true."
  }
}

variable "efs_copy_instance_type" {
  default     = "m6i.xlarge"
  description = "Instance type for the EFS copy host."
  type        = string
}

variable "efs_copy_ami_id" {
  default     = null
  description = "Defaults to the latest Amazon Linux 2023 x86_64 AMI."
  type        = string
}

variable "efs_copy_tags" {
  default     = {}
  description = "Tags for the EFS copy host. Must include values for `owner`, `ticket` and `expiry` when `enable_efs_copy` is set."
  type        = map(string)

  validation {
    condition     = !var.enable_efs_copy || alltrue([for k in ["owner", "ticket", "expiry"] : contains(keys(var.efs_copy_tags), k)])
    error_message = "efs_copy_tags must include owner, ticket and expiry."
  }
}
