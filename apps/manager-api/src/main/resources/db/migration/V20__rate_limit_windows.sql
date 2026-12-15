-- ADR-0027 §2: shared fixed-window rate limits, one row per route and client bucket. window_key is a keyed digest
-- (the limits key, ADR-0027 §3) of the route and the client bucket, never the address itself. hits stops one above the
-- limit in force when the request was counted. window_until is database time; a request after it starts a new window.
CREATE TABLE rate_limit_windows (
  window_key BYTEA PRIMARY KEY,
  hits INTEGER NOT NULL,
  window_until TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX rate_limit_windows_until ON rate_limit_windows (window_until);
