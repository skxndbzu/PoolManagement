CREATE TABLE quality_observations (
    id VARCHAR(36) PRIMARY KEY,
    scope VARCHAR(16) NOT NULL,
    target VARCHAR(255) NOT NULL,
    model VARCHAR(200) NOT NULL,
    sampled BIGINT NOT NULL,
    summary TEXT NOT NULL,
    evidence TEXT NOT NULL
);
CREATE INDEX quality_recent ON quality_observations(scope, target, model, sampled);
CREATE INDEX quality_time ON quality_observations(sampled);
