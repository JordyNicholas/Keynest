-- ADR-0023 / #399: records that first-owner bootstrap happened; at most one row, ever.
CREATE TABLE installation_bootstrap (
  id SMALLINT PRIMARY KEY CHECK (id = 1),
  owner_id UUID REFERENCES users(id) ON DELETE SET NULL,
  completed_at TIMESTAMP WITH TIME ZONE NOT NULL
);

-- Installations that already have owners are closed. owner_id stays NULL: no owner is relabelled as bootstrapped.
INSERT INTO installation_bootstrap (id, owner_id, completed_at)
SELECT 1, CAST(NULL AS UUID), CURRENT_TIMESTAMP WHERE EXISTS (SELECT 1 FROM users);
