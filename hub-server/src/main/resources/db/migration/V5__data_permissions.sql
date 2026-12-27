DROP TABLE hub_grant;

CREATE TABLE hub_permission (
  id bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  subject_type varchar(16) NOT NULL COMMENT '主体类型：ADMIN 后台账号，TOKEN 独立令牌',
  subject_id bigint NOT NULL COMMENT '主体 ID：后台账号主键或令牌主键',
  datasource_id bigint NOT NULL COMMENT '数据源 ID',
  statements varchar(128) NULL COMMENT '允许的语句，逗号分隔的大写关键字，如 SELECT,SHOW,DESCRIBE,EXPLAIN,UPDATE；Redis、Nacos 数据源为空',
  read_schemas varchar(1024) NULL COMMENT '可查的库，逗号分隔，为空表示数据源允许的全部库',
  write_schemas varchar(1024) NULL COMMENT '可改的库，逗号分隔；允许写类语句时必须非空，且是可查的库的子集',
  allow_unconditional tinyint NOT NULL DEFAULT 0 COMMENT '是否允许不带 WHERE 的 UPDATE、DELETE',
  created_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  updated_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '修改时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_subject_datasource (subject_type, subject_id, datasource_id),
  KEY idx_datasource (datasource_id)
) COMMENT='数据权限：后台账号或独立令牌在数据源上允许的语句、可查的库和可改的库';

ALTER TABLE hub_token
  ADD COLUMN admin_id bigint NULL COMMENT '关联的后台账号，为空表示独立令牌' AFTER user_name,
  ADD COLUMN permission_version bigint NOT NULL DEFAULT 1 COMMENT '令牌自身权限集合的版本号，整体替换权限或改关联账号时加一' AFTER remark,
  DROP COLUMN grant_version,
  ADD KEY idx_admin (admin_id);

ALTER TABLE hub_admin
  ADD COLUMN permission_version bigint NOT NULL DEFAULT 1 COMMENT '账号权限集合的版本号，整体替换权限时加一';

ALTER TABLE hub_audit_log
  ADD COLUMN statement_kind varchar(16) NULL COMMENT '语句类型',
  ADD COLUMN affected_rows bigint NULL COMMENT '影响行数，只有写操作有值',
  ADD COLUMN admin_id bigint NULL COMMENT '调用时令牌关联的后台账号，独立令牌为空',
  ADD COLUMN admin_name varchar(80) NULL COMMENT '调用时令牌关联账号的显示名，独立令牌为空';
