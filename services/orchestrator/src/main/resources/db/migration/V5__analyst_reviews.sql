-- V5: analyst feedback (stage 5, human in the loop).
--
-- One review per transaction: the analyst's verdict on whether it really was fraud. The review
-- never changes the intake decision (V4); it is the label that closes the loop and that the
-- model monitor uses to measure alert precision.
CREATE TABLE analyst_reviews (
    transaction_id UUID         PRIMARY KEY REFERENCES transactions (id),
    verdict        VARCHAR(8)   NOT NULL CHECK (verdict IN ('FRAUD', 'LEGIT')),
    note           VARCHAR(500),
    analyst_id     VARCHAR(255) NOT NULL,
    reviewed_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_analyst_reviews_reviewed_at ON analyst_reviews (reviewed_at DESC);
