ALTER TABLE hub_admin
  ADD COLUMN session_epoch bigint NOT NULL DEFAULT 0 COMMENT '登录态版本，退出登录、改密码、停用时加一，旧 Cookie 随即失效' AFTER enabled;

ALTER TABLE hub_token
  ADD COLUMN grant_version bigint NOT NULL DEFAULT 1 COMMENT '授权集合的版本号，每次整体替换授权加一' AFTER remark;

CREATE TABLE hub_login_failure (
  id bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  scope varchar(8) NOT NULL COMMENT '计数维度：USER 按登录名，IP 按客户端 IP',
  subject varchar(128) NOT NULL COMMENT '登录名或客户端 IP',
  failures int NOT NULL DEFAULT 0 COMMENT '连续失败次数，登录成功后清零',
  last_failure_at datetime NOT NULL COMMENT '最近一次失败时间（UTC）',
  locked_until datetime NULL COMMENT '锁定截止时间（UTC），为空表示未锁定',
  created_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  updated_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '修改时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_scope_subject (scope, subject),
  KEY idx_last_failure (last_failure_at)
) COMMENT='管理员登录失败计数';

ALTER TABLE hub_audit_log
  ADD KEY idx_user_created (user_name, created_at),
  ADD KEY idx_tool_created (tool, created_at),
  ADD KEY idx_outcome_created (outcome, created_at);
