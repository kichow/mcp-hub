CREATE TABLE hub_datasource (
  id bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  code varchar(64) NOT NULL COMMENT '数据源编码，工具调用时用它指定目标，创建后不可改，不复用',
  name varchar(128) NOT NULL COMMENT '名称',
  type varchar(32) NOT NULL COMMENT '连接器类型，如 mysql、redis',
  env varchar(8) NOT NULL COMMENT '环境：dev/test/pre/prod',
  config json NOT NULL COMMENT '普通连接配置',
  secret_config text NULL COMMENT 'AES-256-GCM 加密后的密文配置',
  guard json NULL COMMENT '护栏覆盖项',
  enabled tinyint NOT NULL DEFAULT 1 COMMENT '是否启用',
  remark varchar(512) NULL COMMENT '备注',
  version bigint NOT NULL DEFAULT 1 COMMENT '版本号，每次修改加一',
  created_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  updated_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '修改时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_code (code)
) COMMENT='数据源';

CREATE TABLE hub_token (
  id bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  user_name varchar(64) NOT NULL COMMENT '使用者姓名',
  token_prefix varchar(16) NOT NULL COMMENT '令牌前 12 位，用于辨认',
  token_hash char(64) NOT NULL COMMENT '令牌 SHA-256 摘要（十六进制）',
  enabled tinyint NOT NULL DEFAULT 1 COMMENT '是否启用',
  expires_at datetime NULL COMMENT '过期时间（UTC），为空表示不过期',
  last_used_at datetime NULL COMMENT '最后使用时间（UTC）',
  remark varchar(512) NULL COMMENT '备注',
  created_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  updated_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '修改时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_token_hash (token_hash)
) COMMENT='访问令牌';

CREATE TABLE hub_grant (
  id bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  token_id bigint NOT NULL COMMENT '令牌 ID',
  datasource_id bigint NOT NULL COMMENT '数据源 ID',
  created_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_token_datasource (token_id, datasource_id),
  KEY idx_datasource (datasource_id)
) COMMENT='令牌与数据源的授权关系';

CREATE TABLE hub_audit_log (
  id bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  token_id bigint NULL COMMENT '令牌 ID',
  user_name varchar(64) NULL COMMENT '使用者姓名（冗余，便于查询）',
  tool varchar(64) NOT NULL COMMENT '工具名',
  datasource_id bigint NULL COMMENT '数据源 ID',
  datasource_code varchar(64) NULL COMMENT '数据源编码',
  env varchar(8) NULL COMMENT '数据源环境',
  statement text NULL COMMENT '语句或命令原文（超过 8000 字符截断）',
  duration_ms int NOT NULL COMMENT '耗时（毫秒）',
  row_count int NULL COMMENT '返回行数',
  outcome varchar(16) NOT NULL COMMENT '结果：SUCCESS/REJECTED/DENIED/ERROR',
  rule varchar(32) NULL COMMENT '被拒绝时触发的规则编码',
  error_message varchar(1024) NULL COMMENT '拒绝原因或错误信息',
  client_ip varchar(64) NULL COMMENT '客户端 IP',
  created_at timestamp(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  PRIMARY KEY (id),
  KEY idx_created (created_at),
  KEY idx_token_created (token_id, created_at),
  KEY idx_datasource_created (datasource_code, created_at)
) COMMENT='工具调用审计';

CREATE TABLE hub_admin (
  id bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  username varchar(64) NOT NULL COMMENT '登录名',
  password_hash varchar(100) NOT NULL COMMENT 'bcrypt 密码摘要',
  enabled tinyint NOT NULL DEFAULT 1 COMMENT '是否启用',
  created_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  updated_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '修改时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_username (username)
) COMMENT='管理员';

CREATE TABLE hub_admin_log (
  id bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  admin_id bigint NOT NULL COMMENT '管理员 ID',
  admin_username varchar(64) NOT NULL COMMENT '管理员登录名',
  action varchar(32) NOT NULL COMMENT '操作，如 DATASOURCE_CREATE、TOKEN_DISABLE、GRANT_REPLACE',
  target_type varchar(32) NOT NULL COMMENT '对象类型：DATASOURCE/TOKEN',
  target_id bigint NULL COMMENT '对象 ID',
  detail json NULL COMMENT '变更内容（不含任何密文）',
  created_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (id),
  KEY idx_created (created_at)
) COMMENT='管理员操作日志';
