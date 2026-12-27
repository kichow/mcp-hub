ALTER TABLE hub_audit_log ADD COLUMN request_id varchar(36) NULL COMMENT '请求编号，与通用错误提示里的编号一致';

ALTER TABLE hub_admin_log ADD KEY idx_target (target_type, target_id, id);

ALTER TABLE hub_admin_log MODIFY COLUMN target_type varchar(32) NOT NULL COMMENT '对象类型：DATASOURCE/TOKEN/ADMIN';
