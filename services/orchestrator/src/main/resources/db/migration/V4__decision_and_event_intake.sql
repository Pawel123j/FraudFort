-- V4: decision engine outcome and event intake (stages 3 and 4).
--
-- decision                 APPROVED | REVIEW | BLOCKED, taken once at intake from the rules
--                          and the recorded scoring outcome (V3)
-- decision_reasons         rule identifiers that produced the decision (never empty)
-- decision_policy_version  version of the decision policy (rules + thresholds) that was applied
-- intake_channel           API | KAFKA
-- source_event_id          producer-side event id for KAFKA intake; a redelivered event with the
--                          same id is not stored twice (unique per client)
--
-- Rows stored before V4 have no decision: all three decision columns stay NULL and the API
-- reports decision NOT_RECORDED. intake_channel is API for them (it was the only channel).
ALTER TABLE transactions
    ADD COLUMN decision                VARCHAR(16),
    ADD COLUMN decision_reasons        TEXT[],
    ADD COLUMN decision_policy_version VARCHAR(64),
    ADD COLUMN intake_channel          VARCHAR(8),
    ADD COLUMN source_event_id         VARCHAR(64);

UPDATE transactions SET intake_channel = 'API' WHERE intake_channel IS NULL;
ALTER TABLE transactions ALTER COLUMN intake_channel SET NOT NULL;

ALTER TABLE transactions ADD CONSTRAINT ck_transactions_intake_channel CHECK (
    intake_channel IN ('API', 'KAFKA')
    AND (intake_channel = 'KAFKA') = (source_event_id IS NOT NULL)
);

ALTER TABLE transactions ADD CONSTRAINT ck_transactions_decision CHECK (
    (decision IS NULL AND decision_reasons IS NULL AND decision_policy_version IS NULL)
    OR (decision IN ('APPROVED', 'REVIEW', 'BLOCKED')
        AND cardinality(decision_reasons) > 0 AND decision_policy_version IS NOT NULL)
);

CREATE UNIQUE INDEX ux_transactions_client_source_event
    ON transactions (client_id, source_event_id) WHERE source_event_id IS NOT NULL;

-- Analyst alert queue: REVIEW / BLOCKED, newest first.
CREATE INDEX idx_transactions_decision_created
    ON transactions (decision, created_at DESC) WHERE decision IN ('REVIEW', 'BLOCKED');

-- Like the scoring outcome, the decision is the record of what happened at intake.
CREATE FUNCTION transactions_decision_immutable() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.decision                IS DISTINCT FROM OLD.decision
    OR NEW.decision_reasons        IS DISTINCT FROM OLD.decision_reasons
    OR NEW.decision_policy_version IS DISTINCT FROM OLD.decision_policy_version
    OR NEW.intake_channel          IS DISTINCT FROM OLD.intake_channel
    OR NEW.source_event_id         IS DISTINCT FROM OLD.source_event_id THEN
        RAISE EXCEPTION 'decision of transaction % is immutable', OLD.id
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_transactions_decision_immutable
    BEFORE UPDATE ON transactions
    FOR EACH ROW EXECUTE FUNCTION transactions_decision_immutable();
