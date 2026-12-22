# The latest CDAP service module keys ALB resources by alb_configuration entry instead of [0].
moved {
  from = module.service.aws_lb_listener_rule.this[0]
  to   = module.service.aws_lb_listener_rule.this["api"]
}

moved {
  from = module.service.aws_lb_target_group.this[0]
  to   = module.service.aws_lb_target_group.this["api"]
}
