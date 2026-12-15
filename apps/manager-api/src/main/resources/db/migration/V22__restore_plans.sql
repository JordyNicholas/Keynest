-- ADR-0027 §4: restore plans shared by every API instance.
-- Each plan is stored under the SHA-256 of its ticket and sealed with AES-256-GCM under a key derived from the ticket,
-- so a database reader sees only ciphertext and the server opens a plan only when a request presents the ticket.
-- owner_id and binding_digest let one DELETE use a plan once, for its owner and its session and credential binding.
-- Times come from the database.
CREATE TABLE restore_plans (
  ticket_hash BYTEA PRIMARY KEY,
  owner_id UUID NOT NULL,
  binding_digest BYTEA NOT NULL,
  expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
  sealed BYTEA NOT NULL
);
CREATE INDEX restore_plans_expires_at ON restore_plans (expires_at);

-- One row. Issuing a plan locks it, so the limit of open plans holds exactly across instances.
CREATE TABLE restore_plan_guard (
  id SMALLINT PRIMARY KEY
);
INSERT INTO restore_plan_guard (id) VALUES (1);
