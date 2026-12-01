-- T18: CPU fallback (CR-02 / D-02; DRD §7.4, §43; PR-F019, PR-F020).
-- fallback_qualification: a benchmark-qualified model id. smg.ai.fallback.authority=SEMANTIC_QUALIFIED refuses to start
-- without a row for the configured model. The row is entered deliberately (DBA/admin), never by the benchmark itself.
CREATE TABLE fallback_qualification (
  model_identifier VARCHAR2(128 CHAR) NOT NULL,
  sample_size      NUMBER(10) NOT NULL,
  agreement        NUMBER(5,4) NOT NULL,
  qualified_by     VARCHAR2(128 CHAR) NOT NULL,
  qualified_at     TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_fallback_qualification PRIMARY KEY (model_identifier),
  CONSTRAINT ck_fbq_numbers CHECK (sample_size > 0 AND agreement >= 0 AND agreement <= 1)
);

-- A triage verdict that dropped work (SKIP, LOW_VALUE) made by the fallback; re-queued to the primary on recovery.
-- The fallback attempt stays in task_attempt (mode FALLBACK); the re-check task gets PRIMARY attempts: both provenances.
CREATE TABLE fallback_recheck (
  task_id             NUMBER(19) NOT NULL,
  verdict             VARCHAR2(24 CHAR) NOT NULL,
  fallback_attempt_id NUMBER(19) NOT NULL,
  flagged_at          TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL,
  recheck_task_id     NUMBER(19),
  requeued_at         TIMESTAMP WITH TIME ZONE,
  CONSTRAINT pk_fallback_recheck PRIMARY KEY (task_id),
  CONSTRAINT fk_fbr_task FOREIGN KEY (task_id) REFERENCES analysis_task (id),
  CONSTRAINT fk_fbr_attempt FOREIGN KEY (fallback_attempt_id) REFERENCES task_attempt (id),
  CONSTRAINT fk_fbr_recheck_task FOREIGN KEY (recheck_task_id) REFERENCES analysis_task (id),
  CONSTRAINT ck_fbr_verdict CHECK (verdict IN ('SKIP', 'LOW_VALUE')),
  CONSTRAINT ck_fbr_requeued CHECK ((recheck_task_id IS NULL AND requeued_at IS NULL)
    OR (recheck_task_id IS NOT NULL AND requeued_at IS NOT NULL))
);
CREATE INDEX ix_fbr_pending ON fallback_recheck (requeued_at);
CREATE INDEX ix_fbr_attempt ON fallback_recheck (fallback_attempt_id);
CREATE INDEX ix_fbr_recheck_task ON fallback_recheck (recheck_task_id);
