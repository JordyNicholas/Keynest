-- ADR-0027 §6: one lease per installation-wide scheduled job, so that only one API instance runs it at a time. A run
-- claims the row with one conditional update, renews it while it works and releases it at the end. The holder is a
-- random ID made at each process start; lease_until is database time.
CREATE TABLE job_leases (
  job_name VARCHAR(64) PRIMARY KEY,
  holder UUID NOT NULL,
  lease_until TIMESTAMP WITH TIME ZONE NOT NULL
);
