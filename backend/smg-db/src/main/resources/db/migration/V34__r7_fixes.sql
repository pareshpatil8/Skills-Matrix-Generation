-- R7 fixes. #10: launch idempotency (DRD §11.1). A retried POST /assessment-runs with the same requester and
-- Idempotency-Key returns the first run instead of starting another. run_id is NULL while the launch is in flight.
CREATE TABLE run_launch (
  requester       VARCHAR2(100 CHAR) NOT NULL,
  idempotency_key VARCHAR2(100 CHAR) NOT NULL,
  run_id          NUMBER(19),
  created_at      TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_run_launch PRIMARY KEY (requester, idempotency_key),
  CONSTRAINT fk_run_launch_run FOREIGN KEY (run_id) REFERENCES assessment_run (id)
);
CREATE INDEX ix_run_launch_run ON run_launch (run_id);
