ALTER TABLE hub_audit_log
  ADD KEY idx_request_id (request_id),
  ADD KEY idx_admin_created (admin_id, created_at);
