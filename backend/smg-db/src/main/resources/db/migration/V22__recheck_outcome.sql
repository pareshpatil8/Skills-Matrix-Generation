-- T40: the primary's verdict on a fallback SKIP/LOW_VALUE triage (PR-F020). Set once by the TRIAGE_RECHECK task;
-- the fallback attempt stays in task_attempt (mode FALLBACK), so both verdicts remain visible.
ALTER TABLE fallback_recheck ADD primary_verdict VARCHAR2(24 CHAR);
ALTER TABLE fallback_recheck ADD rechecked_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE fallback_recheck ADD CONSTRAINT ck_fbr_outcome CHECK (
  (primary_verdict IS NULL AND rechecked_at IS NULL)
  OR (primary_verdict IN ('SKIP', 'LOW_VALUE', 'ANALYSE_WITH_PRIMARY') AND rechecked_at IS NOT NULL));
