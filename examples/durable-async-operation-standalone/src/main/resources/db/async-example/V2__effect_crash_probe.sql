-- Local verification observations only. These rows grant no execution or recovery authority.
CREATE TABLE async_example.effect_crash_probe (
  run_id uuid NOT NULL REFERENCES async_example.scenario(run_id),
  effect_id uuid NOT NULL,
  element_id varchar(16) NOT NULL CHECK (element_id IN ('prepare','adopt')),
  point varchar(32) NOT NULL CHECK (point IN
    ('ACTION_ENTERED','LEDGER_COMMITTED','NATIVE_ACCEPTED','RECOVERY_CLAIM')),
  dispatch_attempt integer NOT NULL CHECK (dispatch_attempt > 0),
  jvm_pid bigint NOT NULL,
  token_fingerprint char(64) NOT NULL,
  value_digest char(64),
  input_digest char(64) NOT NULL,
  result_digest char(64),
  authority_time timestamptz NOT NULL,
  lease_until timestamptz NOT NULL,
  unknown_since timestamptz,
  observed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  PRIMARY KEY (run_id,effect_id,point,dispatch_attempt)
);
