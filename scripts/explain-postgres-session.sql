-- Run with psql -X against a populated V1 test schema. Both keys are UTF-16BE hex.
-- Keep the two SELECTs aligned with PostgresSessionStore's aggregate and page queries.
\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '30s';
SET LOCAL lock_timeout = '5s';

-- Fail on an absent or empty fixture instead of measuring an empty page.
SELECT version AS snapshot_version
  FROM compileflow_agent_session
 WHERE namespace_key = decode(:'namespace_hex', 'hex')
   AND session_key = decode(:'session_hex', 'hex')
   AND version > 0
\gset

\echo Session metadata check for version :snapshot_version
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF)
SELECT count(*) AS entry_count, COALESCE(max(sequence), 0) AS last_sequence,
       COALESCE(sum(payload_bytes), 0) AS payload_bytes
  FROM compileflow_agent_session_entry
 WHERE namespace_key = decode(:'namespace_hex', 'hex')
   AND session_key = decode(:'session_hex', 'hex');

\echo First page of 256 messages plus one lookahead row
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF)
SELECT sequence, message_key, entry_schema,
       octet_length(entry_payload) AS entry_length, payload_bytes, entry_payload
  FROM compileflow_agent_session_entry
 WHERE namespace_key = decode(:'namespace_hex', 'hex')
   AND session_key = decode(:'session_hex', 'hex')
   AND sequence >= 1 AND sequence <= :'snapshot_version'::bigint
 ORDER BY sequence
 LIMIT 257;
ROLLBACK;
