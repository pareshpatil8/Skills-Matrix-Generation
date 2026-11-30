-- T13: shared-task subscribers and run-level job controls (data-model.md "Task DAG"; PR-F014, PR-F015).
-- run_control is the minimal run reference until assessment_run exists (T23 adds an FK from run_control.run_id).

ALTER TABLE analysis_task ADD manual_retries NUMBER(10) DEFAULT 0 NOT NULL;
ALTER TABLE analysis_task ADD CONSTRAINT ck_task_manual_retries CHECK (manual_retries >= 0);

CREATE TABLE run_control (
  run_id     NUMBER(19) NOT NULL,
  paused     NUMBER(1) DEFAULT 0 NOT NULL,
  created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_run_control PRIMARY KEY (run_id),
  CONSTRAINT ck_run_paused CHECK (paused IN (0, 1))
);

CREATE TABLE task_subscriber (
  task_id       NUMBER(19) NOT NULL,
  run_id        NUMBER(19) NOT NULL,
  status        VARCHAR2(10 CHAR) NOT NULL,
  subscribed_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL,
  CONSTRAINT pk_task_subscriber PRIMARY KEY (task_id, run_id),
  CONSTRAINT fk_tsub_task FOREIGN KEY (task_id) REFERENCES analysis_task (id),
  CONSTRAINT fk_tsub_run FOREIGN KEY (run_id) REFERENCES run_control (run_id),
  CONSTRAINT ck_tsub_status CHECK (status IN ('ACTIVE', 'CANCELLED'))
);
CREATE INDEX ix_tsub_run ON task_subscriber (run_id);
