variable "release_version" {
  description = "Release version for common lambdas stored in artifactory"
  type        = string
}

variable "audit_files_ttl_hours" {
  default     = 72
  description = "Hours a file can be on efs before audit lambda deletes it"
  type        = number
}
