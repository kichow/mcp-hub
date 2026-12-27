ALTER TABLE hub_permission
  ADD COLUMN read_system_schemas tinyint NOT NULL DEFAULT 0 COMMENT '是否可查系统库（mysql、performance_schema、sys），数据源也开启了允许查询系统库才生效，始终只读' AFTER allow_unconditional;
