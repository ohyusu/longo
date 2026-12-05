-- Current Session generation 2 schema for a fresh installation.
-- Flyway owns the migration transaction; retained data has no upgrade path.
CREATE TABLE compileflow_agent_session_schema (
    singleton BOOLEAN PRIMARY KEY CHECK (singleton),
    generation INTEGER NOT NULL CHECK (generation = 2),
    entry_schema TEXT NOT NULL CHECK (
        entry_schema = 'compileflow-agent-session-entry/5'
    )
);

INSERT INTO compileflow_agent_session_schema (singleton, generation, entry_schema)
    VALUES (TRUE, 2, 'compileflow-agent-session-entry/5');

CREATE TABLE compileflow_agent_session (
    namespace_key BYTEA NOT NULL CHECK (
        octet_length(namespace_key) BETWEEN 2 AND 320
        AND octet_length(namespace_key) % 2 = 0
    ),
    session_key BYTEA NOT NULL CHECK (
        octet_length(session_key) BETWEEN 2 AND 320
        AND octet_length(session_key) % 2 = 0
    ),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version BETWEEN 0 AND 100000),
    payload_bytes BIGINT NOT NULL DEFAULT 0 CHECK (
        payload_bytes BETWEEN 0 AND 67108864
    ),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (namespace_key, session_key)
);

CREATE TABLE compileflow_agent_session_entry (
    namespace_key BYTEA NOT NULL CHECK (
        octet_length(namespace_key) BETWEEN 2 AND 320
        AND octet_length(namespace_key) % 2 = 0
    ),
    session_key BYTEA NOT NULL CHECK (
        octet_length(session_key) BETWEEN 2 AND 320
        AND octet_length(session_key) % 2 = 0
    ),
    sequence BIGINT NOT NULL CHECK (sequence BETWEEN 1 AND 100000),
    message_key BYTEA NOT NULL CHECK (
        octet_length(message_key) BETWEEN 2 AND 320
        AND octet_length(message_key) % 2 = 0
    ),
    entry_schema TEXT NOT NULL CHECK (
        entry_schema = 'compileflow-agent-session-entry/5'
    ),
    entry_payload BYTEA NOT NULL CHECK (
        octet_length(entry_payload) BETWEEN 1 AND 67108863
    ),
    payload_bytes BIGINT GENERATED ALWAYS AS
        (octet_length(entry_payload)::bigint + 1) STORED,
    PRIMARY KEY (namespace_key, session_key, sequence),
    CONSTRAINT compileflow_agent_session_entry_session_fk
        FOREIGN KEY (namespace_key, session_key)
        REFERENCES compileflow_agent_session (namespace_key, session_key)
        ON DELETE CASCADE,
    CONSTRAINT compileflow_agent_session_entry_message_id_uk UNIQUE (
        namespace_key, session_key, message_key
    )
);
