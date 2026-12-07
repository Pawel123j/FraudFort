-- V3: persist the scoring result taken at intake with the transaction it belongs to.
--
-- The orchestrator scores a transaction once, before it is stored. Until now that result
-- existed only in the 201 response; a later read (or a restart) could not show what the
-- scorer decided. These columns keep the original outcome:
--   scoring_status         SCORED | UNAVAILABLE
--   fraud_score            score in [0, 1] (SCORED only)
--   score_reasons          signals that drove the score (SCORED only; empty array = no signals)
--   scoring_model_version  model / rule-set version reported by the scorer (SCORED only)
--   scored_at              scoring time reported by the scorer (SCORED only, may be absent)
--   scoring_failure        coarse cause when the scorer was unavailable: TIMEOUT,
--                          CONNECTION_FAILED, HTTP_<code>, EMPTY_RESPONSE, INVALID_SCORE,
--                          INVALID_RESPONSE, UNKNOWN (UNAVAILABLE only; never a response body)
--
-- Rows written before V3 were never scored-and-stored: all six columns stay NULL. The API
-- reports them as scoringStatus NOT_RECORDED instead of inventing a score or a reason.
ALTER TABLE transactions
    ADD COLUMN scoring_status        VARCHAR(16),
    ADD COLUMN fraud_score           DOUBLE PRECISION,
    ADD COLUMN score_reasons         TEXT[],
    ADD COLUMN scoring_model_version VARCHAR(128),
    ADD COLUMN scored_at             TIMESTAMPTZ,
    ADD COLUMN scoring_failure       VARCHAR(64);

ALTER TABLE transactions ADD CONSTRAINT ck_transactions_scoring_outcome CHECK (
    (scoring_status IS NULL
        AND fraud_score IS NULL AND score_reasons IS NULL AND scoring_model_version IS NULL
        AND scored_at IS NULL AND scoring_failure IS NULL)
    OR (scoring_status = 'SCORED'
        AND fraud_score IS NOT NULL AND fraud_score >= 0 AND fraud_score <= 1
        AND score_reasons IS NOT NULL AND scoring_failure IS NULL)
    OR (scoring_status = 'UNAVAILABLE'
        AND fraud_score IS NULL AND score_reasons IS NULL AND scoring_model_version IS NULL
        AND scored_at IS NULL AND scoring_failure IS NOT NULL)
);

-- The recorded outcome is the original decision input: once set it cannot be rewritten,
-- and a missing (pre-V3) outcome cannot be back-filled later as if it had been taken at intake.
CREATE FUNCTION transactions_scoring_outcome_immutable() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.scoring_status        IS DISTINCT FROM OLD.scoring_status
    OR NEW.fraud_score           IS DISTINCT FROM OLD.fraud_score
    OR NEW.score_reasons         IS DISTINCT FROM OLD.score_reasons
    OR NEW.scoring_model_version IS DISTINCT FROM OLD.scoring_model_version
    OR NEW.scored_at             IS DISTINCT FROM OLD.scored_at
    OR NEW.scoring_failure       IS DISTINCT FROM OLD.scoring_failure THEN
        RAISE EXCEPTION 'scoring outcome of transaction % is immutable', OLD.id
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_transactions_scoring_outcome_immutable
    BEFORE UPDATE ON transactions
    FOR EACH ROW EXECUTE FUNCTION transactions_scoring_outcome_immutable();
