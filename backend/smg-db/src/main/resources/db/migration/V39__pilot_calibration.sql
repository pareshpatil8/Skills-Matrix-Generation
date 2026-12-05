-- PR-F058: an adjudicated reference per pilot review (reference level, claim validity, attribution, second reviewer and
-- SME adjudication of discrepancies). All optional so the plain agree/disagree review of V31 still works.
ALTER TABLE pilot_review ADD reference_level NUMBER(4,2);
ALTER TABLE pilot_review ADD claim_valid NUMBER(1);
ALTER TABLE pilot_review ADD attribution_correct NUMBER(1);
ALTER TABLE pilot_review ADD second_reviewer NUMBER(19);
ALTER TABLE pilot_review ADD sme_adjudication VARCHAR2(1000 CHAR);
ALTER TABLE pilot_review ADD CONSTRAINT fk_pilot_review_second FOREIGN KEY (second_reviewer) REFERENCES app_user (id);
ALTER TABLE pilot_review ADD CONSTRAINT ck_pilot_review_level CHECK (reference_level IS NULL OR reference_level BETWEEN 0 AND 10);
ALTER TABLE pilot_review ADD CONSTRAINT ck_pilot_review_claim CHECK (claim_valid IS NULL OR claim_valid IN (0, 1));
ALTER TABLE pilot_review ADD CONSTRAINT ck_pilot_review_attr CHECK (attribution_correct IS NULL OR attribution_correct IN (0, 1));
ALTER TABLE pilot_review ADD CONSTRAINT ck_pilot_review_second CHECK (second_reviewer IS NULL OR second_reviewer <> reviewer);
ALTER TABLE pilot_review ADD CONSTRAINT ck_pilot_review_sme CHECK (sme_adjudication IS NULL OR second_reviewer IS NOT NULL);
CREATE INDEX ix_pilot_review_second ON pilot_review (second_reviewer);
