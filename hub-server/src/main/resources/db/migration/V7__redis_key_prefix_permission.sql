ALTER TABLE hub_permission
  MODIFY COLUMN read_schemas varchar(1024) NULL COMMENT '可查的库，逗号分隔，为空表示数据源允许的全部库；Redis 数据源存可查的 key 前缀，区分大小写，为空表示数据源允许的全部 key';
