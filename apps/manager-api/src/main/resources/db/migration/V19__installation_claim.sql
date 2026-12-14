-- ADR-0027 §8: with the keyring on, one API instance holds the installation claim. It renews claim_until every 15
-- seconds for 60; a second keyring-on instance refuses to start while the claim is valid. Each claim taken raises the
-- fence generation, which every vault write checks before its commit, so an instance that lost the claim cannot keep
-- writing. The fence also names the holder, so a generation number that a database restore brought back is never
-- taken for this instance's. The claim and the fence are separate rows so that renewals never wait for vault writes.
-- Times are database time; holder is a random ID made at each process start.
CREATE TABLE installation_claim (
  id SMALLINT PRIMARY KEY CHECK (id = 1),
  holder UUID,
  generation BIGINT NOT NULL,
  claim_until TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE TABLE installation_fence (
  id SMALLINT PRIMARY KEY CHECK (id = 1),
  holder UUID,
  generation BIGINT NOT NULL
);

INSERT INTO installation_claim (id, holder, generation, claim_until)
VALUES (1, NULL, 0, TIMESTAMP WITH TIME ZONE '1970-01-01 00:00:00+00');

INSERT INTO installation_fence (id, holder, generation) VALUES (1, NULL, 0);
