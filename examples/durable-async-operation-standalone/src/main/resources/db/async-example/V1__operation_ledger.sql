CREATE TABLE async_example.operation (
  operation_id varchar(64) PRIMARY KEY,
  run_id uuid NOT NULL UNIQUE,
  prepare_effect_id uuid NOT NULL,
  request_digest varchar(64) NOT NULL,
  tool_call_id varchar(160) NOT NULL,
  tool_name varchar(160) NOT NULL,
  command_input text NOT NULL,
  implementation_digest varchar(64) NOT NULL,
  deadline timestamptz NOT NULL,
  event_id uuid UNIQUE,
  wait_id uuid UNIQUE,
  token_cipher bytea,
  accepted_at timestamptz,
  dispatch_count integer NOT NULL DEFAULT 0 CHECK (dispatch_count BETWEEN 0 AND 1),
  delivery_attempts integer NOT NULL DEFAULT 0,
  receipt_digest varchar(64),
  receipt_result text,
  adopt_effect_id uuid,
  wait_outcome varchar(32),
  adopted_receipt_digest varchar(64),
  adopted_result text,
  revoked boolean NOT NULL DEFAULT false
);
CREATE TABLE async_example.notification (
  event_id uuid PRIMARY KEY, run_id uuid NOT NULL, event_type varchar(64) NOT NULL
);
CREATE TABLE async_example.scenario (
  label varchar(64) PRIMARY KEY, run_id uuid NOT NULL UNIQUE, deadline timestamptz NOT NULL
);
