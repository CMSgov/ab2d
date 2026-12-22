moved {
  from = aws_ecs_task_definition.contracts
  to   = module.contracts_service.aws_ecs_task_definition.this
}

moved {
  from = aws_ecs_service.contracts
  to   = module.contracts_service.aws_ecs_service.this
}

# The latest CDAP service module keys ALB resources by alb_configuration entry instead of [0].
moved {
  from = module.contracts_service.aws_lb_listener_rule.this[0]
  to   = module.contracts_service.aws_lb_listener_rule.this["contracts"]
}

moved {
  from = module.contracts_service.aws_lb_target_group.this[0]
  to   = module.contracts_service.aws_lb_target_group.this["contracts"]
}
