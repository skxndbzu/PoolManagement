CREATE TABLE finance_ranking_reward (
    source VARCHAR(150) NOT NULL,
    ranking_date DATE NOT NULL,
    user_id BIGINT NOT NULL,
    position INTEGER NOT NULL,
    awarded_quota BIGINT NOT NULL,
    awarded_at BIGINT NOT NULL,
    PRIMARY KEY (source, ranking_date, user_id)
);
ALTER TABLE finance_wallet ADD COLUMN ranking_quota BIGINT;
ALTER TABLE finance_wallet ADD COLUMN prior_ranking_quota BIGINT;
