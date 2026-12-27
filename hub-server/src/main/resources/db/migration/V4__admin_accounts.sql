ALTER TABLE hub_admin
  ADD COLUMN role varchar(16) NOT NULL DEFAULT 'MEMBER' COMMENT '角色：ADMIN 管理员，MEMBER 成员',
  ADD COLUMN status varchar(16) NOT NULL DEFAULT 'PENDING' COMMENT '状态：PENDING 待审批，ACTIVE 已通过，REJECTED 已拒绝，DISABLED 已停用',
  ADD COLUMN feishu_union_id varchar(64) NULL COMMENT '绑定的飞书 union_id',
  ADD COLUMN feishu_name varchar(64) NULL COMMENT '飞书姓名，每次飞书登录时刷新',
  ADD COLUMN feishu_avatar varchar(512) NULL COMMENT '飞书头像地址，每次飞书登录时刷新',
  ADD COLUMN applied_at datetime NULL COMMENT '飞书申请时间（UTC），只有飞书申请建的账号有值',
  MODIFY COLUMN password_hash varchar(100) NULL COMMENT 'bcrypt 密码摘要，飞书申请建的账号为空',
  ADD UNIQUE KEY uk_feishu_union_id (feishu_union_id);
UPDATE hub_admin SET role = 'ADMIN', status = IF(enabled = 1, 'ACTIVE', 'DISABLED');
ALTER TABLE hub_admin DROP COLUMN enabled;
ALTER TABLE hub_login_failure MODIFY COLUMN scope varchar(8) NOT NULL COMMENT '计数维度：USER 按登录名，IP 按客户端 IP，USER_IP 按登录名加 IP，FEISHU 按飞书扫码的客户端 IP';
ALTER TABLE hub_admin_log MODIFY COLUMN admin_username varchar(64) NOT NULL COMMENT '操作人显示名：有飞书姓名时为飞书姓名，否则为登录名';
