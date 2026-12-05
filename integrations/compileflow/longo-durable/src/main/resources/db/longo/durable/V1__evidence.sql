-- Current durable schema for a fresh installation.
-- No historical backfill or retained-data conversion. The caller owns the migration transaction.


-- SEQUENCE: cfa_durable_background_accepted_sequence_seq
CREATE SEQUENCE public.cfa_durable_background_accepted_sequence_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;

-- SEQUENCE: cfa_durable_background_delivery_seq
CREATE SEQUENCE public.cfa_durable_background_delivery_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;

-- SEQUENCE: cfa_durable_submission_queue_sequence_seq
CREATE SEQUENCE public.cfa_durable_submission_queue_sequence_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;

-- TABLE: cfa_durable_admission
CREATE TABLE public.cfa_durable_admission (
    scope_id character varying(160) NOT NULL COLLATE pg_catalog."C",
    request_id character varying(160) NOT NULL COLLATE pg_catalog."C",
    run_id uuid NOT NULL,
    canonical_intent bytea NOT NULL,
    session_id character varying(160) COLLATE pg_catalog."C",
    input_position bigint,
    accepted_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL,
    projected_seq bigint DEFAULT 0 NOT NULL,
    settled_final_seq bigint,
    terminal_kind character varying(16) COLLATE pg_catalog."C",
    settled_at timestamp with time zone,
    released_at timestamp with time zone,
    CONSTRAINT cfa_durable_admission_canonical_intent_check CHECK (((octet_length(canonical_intent) >= 1) AND (octet_length(canonical_intent) <= 1048576))),
    CONSTRAINT cfa_durable_admission_check CHECK ((((session_id IS NULL) AND (input_position IS NULL)) OR ((session_id IS NOT NULL) AND (input_position > 0)))),
    CONSTRAINT cfa_durable_admission_check1 CHECK ((((settled_at IS NULL) AND (released_at IS NULL) AND (settled_final_seq IS NULL) AND (terminal_kind IS NULL)) OR ((settled_at IS NOT NULL) AND (released_at IS NOT NULL) AND (settled_final_seq = projected_seq) AND (terminal_kind IN ('SUCCEEDED', 'FAILED', 'CANCELLED'))))),
    CONSTRAINT cfa_durable_admission_projected_seq_check CHECK ((projected_seq >= 0))
);

-- TABLE: cfa_durable_application_domain
CREATE TABLE public.cfa_durable_application_domain (
    singleton boolean DEFAULT true NOT NULL,
    scope_id character varying(160) NOT NULL,
    inbox_key_digest character(64) NOT NULL,
    CONSTRAINT cfa_durable_application_domain_scope_id_check CHECK ((length((scope_id)::text) > 0)),
    CONSTRAINT cfa_durable_application_domain_singleton_check CHECK (singleton)
);

-- TABLE: cfa_durable_background
CREATE TABLE public.cfa_durable_background (
    scope_id character varying(160) NOT NULL,
    job_key character(64) NOT NULL,
    parent_run_id uuid NOT NULL,
    logical_call_id character varying(256) NOT NULL,
    child_run_id uuid NOT NULL,
    target_session_id character varying(160) NOT NULL,
    canonical_intent bytea NOT NULL,
    created_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL,
    accepted_sequence bigint NOT NULL,
    notification_sequence bigint,
    result_identity character(64),
    terminal_kind character varying(32),
    agent_termination character varying(64),
    delivered_at timestamp with time zone,
    acknowledged_at timestamp with time zone,
    CONSTRAINT cfa_durable_background_canonical_intent_check CHECK (((octet_length(canonical_intent) >= 1) AND (octet_length(canonical_intent) <= 1048576))),
    CONSTRAINT cfa_durable_background_check CHECK ((((result_identity IS NULL) AND (terminal_kind IS NULL) AND (agent_termination IS NULL) AND (delivered_at IS NULL) AND (notification_sequence IS NULL)) OR ((result_identity IS NOT NULL) AND (terminal_kind IN ('COMPLETED', 'CANCELLED', 'PROCESS_FAILED')) AND (delivered_at IS NOT NULL) AND (notification_sequence IS NOT NULL)))),
    CONSTRAINT cfa_durable_background_check1 CHECK ((((terminal_kind)::text = 'COMPLETED'::text) = (agent_termination IS NOT NULL))),
    CONSTRAINT cfa_durable_background_check2 CHECK (((acknowledged_at IS NULL) OR (delivered_at IS NOT NULL)))
);

-- TABLE: cfa_durable_content
CREATE TABLE public.cfa_durable_content (
    tenant character varying(160) NOT NULL,
    digest character varying(64) NOT NULL,
    content bytea NOT NULL,
    created_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL,
    storage_format character varying(16) NOT NULL,
    plaintext_schema character varying(256),
    CONSTRAINT cfa_durable_content_content_check CHECK ((octet_length(content) <= 16781312)),
    CONSTRAINT cfa_durable_content_digest_check CHECK (((digest)::text ~ '^[a-f0-9]{64}$'::text)),
    CONSTRAINT cfa_durable_content_storage_shape CHECK (((((storage_format)::text = 'PLAINTEXT'::text) AND (plaintext_schema IS NULL) AND (octet_length(content) <= 16777216)) OR (((storage_format)::text = 'AEAD_V1'::text) AND (plaintext_schema IS NOT NULL) AND (length((plaintext_schema)::text) > 0) AND ((octet_length(content) >= 21) AND (octet_length(content) <= 16781312)))))
);

-- TABLE: cfa_durable_inbox
CREATE TABLE public.cfa_durable_inbox (
    tenant character varying(160) NOT NULL,
    event_id uuid NOT NULL,
    run_id character varying(160) NOT NULL,
    event_type character varying(64) NOT NULL,
    payload_digest character varying(64) NOT NULL,
    encrypted_payload bytea NOT NULL,
    approval_deadline timestamp with time zone,
    resolved boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL,
    CONSTRAINT cfa_durable_inbox_encrypted_payload_check CHECK ((octet_length(encrypted_payload) <= 262144))
);

-- TABLE: cfa_durable_receipt
CREATE TABLE public.cfa_durable_receipt (
    tenant character varying(160) NOT NULL,
    run_id character varying(160) NOT NULL,
    effect_id character varying(160) NOT NULL,
    operation character varying(160) NOT NULL,
    request_digest character varying(64) NOT NULL,
    result_digest character varying(64) NOT NULL,
    created_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL,
    CONSTRAINT cfa_durable_receipt_request_digest_check CHECK (((request_digest)::text ~ '^[a-f0-9]{64}$'::text))
);

-- TABLE: cfa_durable_session_fact
CREATE TABLE public.cfa_durable_session_fact (
    scope_id character varying(160) NOT NULL COLLATE pg_catalog."C",
    session_id character varying(160) NOT NULL COLLATE pg_catalog."C",
    "position" bigint NOT NULL,
    origin_kind character varying(16) NOT NULL COLLATE pg_catalog."C",
    run_id uuid,
    emission_seq bigint,
    request_id character varying(160) COLLATE pg_catalog."C",
    canonical_intent bytea,
    schema_id character varying(160) NOT NULL COLLATE pg_catalog."C",
    payload bytea NOT NULL,
    digest character(64) NOT NULL COLLATE pg_catalog."C",
    CONSTRAINT cfa_durable_session_fact_check CHECK (((((origin_kind)::text = 'INPUT'::text) AND (run_id IS NOT NULL) AND (emission_seq IS NULL) AND (request_id IS NULL)) OR (((origin_kind)::text = 'EMISSION'::text) AND (run_id IS NOT NULL) AND (emission_seq > 0) AND (request_id IS NULL)) OR (((origin_kind)::text = 'MUTATION'::text) AND (run_id IS NULL) AND (emission_seq IS NULL) AND (request_id IS NOT NULL) AND (canonical_intent IS NOT NULL)))),
    CONSTRAINT cfa_durable_session_fact_digest_check CHECK ((digest ~ '^[0-9a-f]{64}$'::text)),
    CONSTRAINT cfa_durable_session_fact_origin_kind_check CHECK ((origin_kind IN ('INPUT', 'EMISSION', 'MUTATION'))),
    CONSTRAINT cfa_durable_session_fact_payload_check CHECK (((octet_length(payload) >= 5) AND (octet_length(payload) <= 4194304))),
    CONSTRAINT cfa_durable_session_fact_position_check CHECK (("position" > 0))
);

-- TABLE: cfa_durable_session_head
CREATE TABLE public.cfa_durable_session_head (
    scope_id character varying(160) NOT NULL COLLATE pg_catalog."C",
    session_id character varying(160) NOT NULL COLLATE pg_catalog."C",
    head_position bigint DEFAULT 0 NOT NULL,
    CONSTRAINT cfa_durable_session_head_head_position_check CHECK ((head_position >= 0))
);

-- TABLE: cfa_durable_submission
CREATE TABLE public.cfa_durable_submission (
    scope_id character varying(160) NOT NULL COLLATE pg_catalog."C",
    request_id character varying(160) NOT NULL COLLATE pg_catalog."C",
    session_id character varying(160) NOT NULL COLLATE pg_catalog."C",
    queue_sequence bigint NOT NULL,
    canonical_intent bytea NOT NULL,
    definition_id character varying(512) NOT NULL COLLATE pg_catalog."C",
    request_payload bytea NOT NULL,
    fixed_history_head bigint,
    accepted_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    execution_deadline timestamp with time zone NOT NULL,
    state character varying(16) DEFAULT 'PENDING'::character varying NOT NULL COLLATE pg_catalog."C",
    run_id uuid,
    applied_session_head bigint,
    applied_history_head bigint,
    decided_at timestamp with time zone,
    rejection_reason character varying(256),
    CONSTRAINT cfa_durable_submission_canonical_intent_check CHECK (((octet_length(canonical_intent) >= 1) AND (octet_length(canonical_intent) <= 1048576))),
    CONSTRAINT cfa_durable_submission_check CHECK (((expires_at > accepted_at) AND (execution_deadline > accepted_at))),
    CONSTRAINT cfa_durable_submission_check1 CHECK (((((state)::text = 'PENDING'::text) AND (run_id IS NULL) AND (applied_session_head IS NULL) AND (applied_history_head IS NULL) AND (decided_at IS NULL) AND (rejection_reason IS NULL)) OR (((state)::text = 'APPLIED'::text) AND (run_id IS NOT NULL) AND (applied_session_head >= 0) AND (applied_history_head >= 0) AND (applied_history_head <= applied_session_head) AND (decided_at IS NOT NULL) AND (rejection_reason IS NULL)) OR ((state IN ('WITHDRAWN', 'REJECTED', 'EXPIRED')) AND (run_id IS NULL) AND (applied_session_head IS NULL) AND (applied_history_head IS NULL) AND (decided_at IS NOT NULL) AND (rejection_reason IS NOT NULL)))),
    CONSTRAINT cfa_durable_submission_fixed_history_head_check CHECK ((fixed_history_head >= 0)),
    CONSTRAINT cfa_durable_submission_request_payload_check CHECK (((octet_length(request_payload) >= 1) AND (octet_length(request_payload) <= 1048576))),
    CONSTRAINT cfa_durable_submission_state_check CHECK ((state IN ('PENDING', 'APPLIED', 'WITHDRAWN', 'REJECTED', 'EXPIRED')))
);

-- TABLE: cfa_material_storage_namespace
CREATE TABLE public.cfa_material_storage_namespace (
    tenant character varying(160) NOT NULL,
    storage_format character varying(16) NOT NULL,
    authority_id character varying(256),
    tenant_id character varying(256),
    application_id character varying(256),
    CONSTRAINT cfa_material_storage_namespace_check CHECK (((((storage_format)::text = 'PLAINTEXT'::text) AND (authority_id IS NULL) AND (tenant_id IS NULL) AND (application_id IS NULL)) OR (((storage_format)::text = 'AEAD_V1'::text) AND (authority_id IS NOT NULL) AND (tenant_id IS NOT NULL) AND (application_id IS NOT NULL)))),
    CONSTRAINT cfa_material_storage_namespace_storage_format_check CHECK ((storage_format IN ('PLAINTEXT', 'AEAD_V1')))
);

-- TABLE: cfa_model_attempt
CREATE TABLE public.cfa_model_attempt (
    tenant character varying(160) NOT NULL,
    run_id character varying(160) NOT NULL,
    call_id character varying(160) NOT NULL,
    attempt_no integer NOT NULL,
    reservation bytea NOT NULL,
    outcome character varying(32) NOT NULL,
    response bytea,
    decision_cost numeric NOT NULL,
    run_cost_limit numeric NOT NULL,
    response_deadline timestamp with time zone NOT NULL,
    accepted_at timestamp with time zone,
    failure_code character varying(160),
    failure_observed_at timestamp with time zone,
    retry_not_before timestamp with time zone,
    failure_provider_response_id character varying(512),
    failure_usage bytea,
    CONSTRAINT cfa_model_attempt_attempt_no_check CHECK (((attempt_no >= 1) AND (attempt_no <= 16))),
    CONSTRAINT cfa_model_attempt_check CHECK ((((outcome)::text = 'KNOWN_RESPONSE'::text) = (response IS NOT NULL))),
    CONSTRAINT cfa_model_attempt_check1 CHECK ((((outcome)::text = 'KNOWN_RESPONSE'::text) = (accepted_at IS NOT NULL))),
    CONSTRAINT cfa_model_attempt_check2 CHECK ((((outcome)::text = 'KNOWN_FAILURE'::text) = (failure_code IS NOT NULL))),
    CONSTRAINT cfa_model_attempt_check3 CHECK ((((outcome)::text = 'KNOWN_FAILURE'::text) = (failure_observed_at IS NOT NULL))),
    CONSTRAINT cfa_model_attempt_check4 CHECK (((retry_not_before IS NULL) OR ((outcome)::text = 'KNOWN_FAILURE'::text))),
    CONSTRAINT cfa_model_attempt_check5 CHECK (((failure_provider_response_id IS NULL) OR ((outcome)::text = 'KNOWN_FAILURE'::text))),
    CONSTRAINT cfa_model_attempt_check6 CHECK (((failure_usage IS NULL) OR ((outcome)::text = 'KNOWN_FAILURE'::text))),
    CONSTRAINT cfa_model_attempt_decision_cost_check CHECK ((decision_cost >= (0)::numeric)),
    CONSTRAINT cfa_model_attempt_failure_usage_check CHECK ((octet_length(failure_usage) <= 4096)),
    CONSTRAINT cfa_model_attempt_outcome_check CHECK ((outcome IN ('OPEN', 'KNOWN_RESPONSE', 'NO_USABLE_RESPONSE', 'KNOWN_FAILURE', 'UNKNOWN'))),
    CONSTRAINT cfa_model_attempt_reservation_check CHECK ((octet_length(reservation) <= 65536)),
    CONSTRAINT cfa_model_attempt_response_check CHECK ((octet_length(response) <= 16777216)),
    CONSTRAINT cfa_model_attempt_run_cost_limit_check CHECK ((run_cost_limit >= (0)::numeric))
);

-- TABLE: cfa_model_logical_result
CREATE TABLE public.cfa_model_logical_result (
    tenant character varying(160) NOT NULL,
    run_id character varying(160) NOT NULL,
    call_id character varying(160) NOT NULL,
    request_binding character varying(64) NOT NULL,
    attempt_no integer NOT NULL,
    response bytea,
    response_digest character varying(64),
    output_characters bigint NOT NULL,
    decision character varying(8) NOT NULL,
    reason_code character varying(160),
    physical_observed_at timestamp with time zone NOT NULL,
    selected_at timestamp with time zone NOT NULL,
    provider_response_id character varying(512),
    usage bytea NOT NULL,
    CONSTRAINT cfa_model_logical_result_attempt_no_check CHECK (((attempt_no >= 1) AND (attempt_no <= 16))),
    CONSTRAINT cfa_model_logical_result_check CHECK (((response IS NULL) = (response_digest IS NULL))),
    CONSTRAINT cfa_model_logical_result_check1 CHECK (((response IS NOT NULL) OR (output_characters = 0))),
    CONSTRAINT cfa_model_logical_result_check2 CHECK ((((decision)::text = 'ALLOW'::text) = (reason_code IS NULL))),
    CONSTRAINT cfa_model_logical_result_check3 CHECK ((((decision)::text <> 'ALLOW'::text) OR (response IS NOT NULL))),
    CONSTRAINT cfa_model_logical_result_decision_check CHECK ((decision IN ('ALLOW', 'REJECT'))),
    CONSTRAINT cfa_model_logical_result_output_characters_check CHECK ((output_characters >= 0)),
    CONSTRAINT cfa_model_logical_result_request_binding_check CHECK (((request_binding)::text ~ '^[0-9a-f]{64}$'::text)),
    CONSTRAINT cfa_model_logical_result_response_check CHECK ((octet_length(response) <= 16777216)),
    CONSTRAINT cfa_model_logical_result_response_digest_check CHECK (((response_digest)::text ~ '^[0-9a-f]{64}$'::text)),
    CONSTRAINT cfa_model_logical_result_usage_check CHECK ((octet_length(usage) <= 4096))
);

-- TABLE: cfa_model_run_budget
CREATE TABLE public.cfa_model_run_budget (
    tenant character varying(160) NOT NULL,
    run_id character varying(160) NOT NULL,
    admission_ref character varying(36) NOT NULL,
    limits bytea NOT NULL,
    limits_digest character varying(64) NOT NULL,
    deadline character varying(40) NOT NULL,
    CONSTRAINT cfa_model_run_budget_limits_check CHECK ((octet_length(limits) <= 65536)),
    CONSTRAINT cfa_model_run_budget_limits_digest_check CHECK (((limits_digest)::text ~ '^[0-9a-f]{64}$'::text))
);

-- TABLE: cfa_model_usage_evidence
CREATE TABLE public.cfa_model_usage_evidence (
    tenant character varying(160) NOT NULL,
    run_id character varying(160) NOT NULL,
    call_id character varying(160) NOT NULL,
    attempt_no integer NOT NULL,
    charge_id character varying(512) NOT NULL,
    digest character varying(64) NOT NULL,
    usage bytea NOT NULL,
    response bytea,
    CONSTRAINT cfa_model_usage_evidence_digest_check CHECK (((digest)::text ~ '^[0-9a-f]{64}$'::text)),
    CONSTRAINT cfa_model_usage_evidence_response_check CHECK ((octet_length(response) <= 16777216)),
    CONSTRAINT cfa_model_usage_evidence_usage_check CHECK ((octet_length(usage) <= 4096))
);



-- FUNCTION: cfa_durable_admission_domain_guard()
CREATE FUNCTION public.cfa_durable_admission_domain_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM cfa_durable_application_domain WHERE scope_id <> NEW.scope_id) THEN
        RAISE EXCEPTION 'admission scope differs from the dedicated application execution domain';
    END IF;
    RETURN NEW;
END;
$$;

-- FUNCTION: cfa_durable_admission_guard()
CREATE FUNCTION public.cfa_durable_admission_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
 IF ROW(NEW.scope_id,NEW.request_id,NEW.run_id,NEW.canonical_intent,NEW.session_id,NEW.input_position,NEW.accepted_at)
 IS DISTINCT FROM ROW(OLD.scope_id,OLD.request_id,OLD.run_id,OLD.canonical_intent,OLD.session_id,OLD.input_position,OLD.accepted_at)
 OR NEW.projected_seq < OLD.projected_seq THEN RAISE EXCEPTION 'Admission facts are immutable'; END IF;
 IF OLD.settled_at IS NOT NULL AND ROW(NEW.projected_seq,NEW.settled_final_seq,NEW.terminal_kind,NEW.settled_at,NEW.released_at)
 IS DISTINCT FROM ROW(OLD.projected_seq,OLD.settled_final_seq,OLD.terminal_kind,OLD.settled_at,OLD.released_at)
 THEN RAISE EXCEPTION 'Settlement is immutable'; END IF;
 RETURN NEW;
END;
$$;

-- FUNCTION: cfa_durable_application_domain_guard()
CREATE FUNCTION public.cfa_durable_application_domain_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    RAISE EXCEPTION 'application execution scope is immutable';
END;
$$;

-- FUNCTION: cfa_durable_background_guard()
CREATE FUNCTION public.cfa_durable_background_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF ROW(NEW.scope_id, NEW.job_key, NEW.parent_run_id, NEW.logical_call_id, NEW.child_run_id,
        NEW.target_session_id, NEW.canonical_intent, NEW.created_at, NEW.accepted_sequence)
        IS DISTINCT FROM ROW(OLD.scope_id, OLD.job_key, OLD.parent_run_id, OLD.logical_call_id, OLD.child_run_id,
        OLD.target_session_id, OLD.canonical_intent, OLD.created_at, OLD.accepted_sequence)
        OR (OLD.delivered_at IS NOT NULL AND ROW(NEW.result_identity, NEW.terminal_kind, NEW.delivered_at, NEW.notification_sequence, NEW.agent_termination)
            IS DISTINCT FROM ROW(OLD.result_identity, OLD.terminal_kind, OLD.delivered_at, OLD.notification_sequence, OLD.agent_termination))
        OR (OLD.acknowledged_at IS NOT NULL AND NEW.acknowledged_at IS DISTINCT FROM OLD.acknowledged_at) THEN
        RAISE EXCEPTION 'background handoff and delivery facts are immutable';
    END IF;
    RETURN NEW;
END;
$$;

-- FUNCTION: cfa_durable_fact_immutable()
CREATE FUNCTION public.cfa_durable_fact_immutable() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN RAISE EXCEPTION 'Session facts are append-only'; END;
$$;

-- FUNCTION: cfa_durable_submission_guard()
CREATE FUNCTION public.cfa_durable_submission_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
 IF ROW(NEW.scope_id,NEW.request_id,NEW.session_id,NEW.queue_sequence,NEW.canonical_intent,NEW.definition_id,
        NEW.request_payload,NEW.fixed_history_head,NEW.accepted_at,NEW.expires_at,NEW.execution_deadline)
 IS DISTINCT FROM ROW(OLD.scope_id,OLD.request_id,OLD.session_id,OLD.queue_sequence,OLD.canonical_intent,OLD.definition_id,
        OLD.request_payload,OLD.fixed_history_head,OLD.accepted_at,OLD.expires_at,OLD.execution_deadline)
 THEN RAISE EXCEPTION 'Submission acceptance is immutable'; END IF;
 IF OLD.state <> 'PENDING' AND NEW IS DISTINCT FROM OLD
 THEN RAISE EXCEPTION 'Submission decision is immutable'; END IF;
 RETURN NEW;
END;
$$;

-- FUNCTION: cfa_material_format_guard()
CREATE FUNCTION public.cfa_material_format_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE registered_format varchar(16);
BEGIN
 SELECT storage_format INTO registered_format FROM cfa_material_storage_namespace WHERE tenant=NEW.tenant;
 IF registered_format IS NULL OR registered_format<>NEW.storage_format THEN
  RAISE EXCEPTION 'Material namespace format is missing or incompatible';
 END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_material_namespace_immutable()
CREATE FUNCTION public.cfa_material_namespace_immutable() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN RAISE EXCEPTION 'Material namespace identity and storage format are immutable'; END $$;

-- FUNCTION: cfa_model_attempt_guard()
CREATE FUNCTION public.cfa_model_attempt_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN RAISE EXCEPTION 'model attempt evidence cannot be deleted'; END IF;
    IF ROW(NEW.tenant, NEW.run_id, NEW.call_id, NEW.attempt_no, NEW.reservation,
           NEW.run_cost_limit, NEW.response_deadline)
       IS DISTINCT FROM ROW(OLD.tenant, OLD.run_id, OLD.call_id, OLD.attempt_no, OLD.reservation,
           OLD.run_cost_limit, OLD.response_deadline) THEN
        RAISE EXCEPTION 'immutable model attempt binding';
    END IF;
    IF OLD.outcome <> 'OPEN' AND NEW IS DISTINCT FROM OLD THEN
        RAISE EXCEPTION 'immutable model response decision';
    END IF;
    IF NEW.outcome NOT IN ('KNOWN_RESPONSE', 'KNOWN_FAILURE') AND NEW.decision_cost <> OLD.decision_cost THEN
        RAISE EXCEPTION 'unknown model reservation cannot be returned';
    END IF;
    RETURN NEW;
END $$;

-- FUNCTION: cfa_model_usage_guard()
CREATE FUNCTION public.cfa_model_usage_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN RAISE EXCEPTION 'model usage evidence is append-only'; END $$;

-- CONSTRAINT: cfa_durable_admission cfa_durable_admission_pkey
ALTER TABLE ONLY public.cfa_durable_admission
    ADD CONSTRAINT cfa_durable_admission_pkey PRIMARY KEY (scope_id, request_id);

-- CONSTRAINT: cfa_durable_admission cfa_durable_admission_run_id_key
ALTER TABLE ONLY public.cfa_durable_admission
    ADD CONSTRAINT cfa_durable_admission_run_id_key UNIQUE (run_id);

-- CONSTRAINT: cfa_durable_application_domain cfa_durable_application_domain_pkey
ALTER TABLE ONLY public.cfa_durable_application_domain
    ADD CONSTRAINT cfa_durable_application_domain_pkey PRIMARY KEY (singleton);

-- CONSTRAINT: cfa_durable_background cfa_durable_background_accepted_sequence_key
ALTER TABLE ONLY public.cfa_durable_background
    ADD CONSTRAINT cfa_durable_background_accepted_sequence_key UNIQUE (accepted_sequence);

-- CONSTRAINT: cfa_durable_background cfa_durable_background_child_run_id_key
ALTER TABLE ONLY public.cfa_durable_background
    ADD CONSTRAINT cfa_durable_background_child_run_id_key UNIQUE (child_run_id);

-- CONSTRAINT: cfa_durable_background cfa_durable_background_notification_sequence_key
ALTER TABLE ONLY public.cfa_durable_background
    ADD CONSTRAINT cfa_durable_background_notification_sequence_key UNIQUE (notification_sequence);

-- CONSTRAINT: cfa_durable_background cfa_durable_background_pkey
ALTER TABLE ONLY public.cfa_durable_background
    ADD CONSTRAINT cfa_durable_background_pkey PRIMARY KEY (scope_id, job_key);

-- CONSTRAINT: cfa_durable_background cfa_durable_background_scope_id_parent_run_id_logical_call__key
ALTER TABLE ONLY public.cfa_durable_background
    ADD CONSTRAINT cfa_durable_background_scope_id_parent_run_id_logical_call__key UNIQUE (scope_id, parent_run_id, logical_call_id);

-- CONSTRAINT: cfa_durable_content cfa_durable_content_pkey
ALTER TABLE ONLY public.cfa_durable_content
    ADD CONSTRAINT cfa_durable_content_pkey PRIMARY KEY (tenant, digest);

-- CONSTRAINT: cfa_durable_inbox cfa_durable_inbox_pkey
ALTER TABLE ONLY public.cfa_durable_inbox
    ADD CONSTRAINT cfa_durable_inbox_pkey PRIMARY KEY (tenant, event_id);

-- CONSTRAINT: cfa_durable_receipt cfa_durable_receipt_pkey
ALTER TABLE ONLY public.cfa_durable_receipt
    ADD CONSTRAINT cfa_durable_receipt_pkey PRIMARY KEY (tenant, run_id, effect_id, operation);

-- CONSTRAINT: cfa_durable_session_fact cfa_durable_session_fact_pkey
ALTER TABLE ONLY public.cfa_durable_session_fact
    ADD CONSTRAINT cfa_durable_session_fact_pkey PRIMARY KEY (scope_id, session_id, "position");

-- CONSTRAINT: cfa_durable_session_head cfa_durable_session_head_pkey
ALTER TABLE ONLY public.cfa_durable_session_head
    ADD CONSTRAINT cfa_durable_session_head_pkey PRIMARY KEY (scope_id, session_id);

-- CONSTRAINT: cfa_durable_submission cfa_durable_submission_pkey
ALTER TABLE ONLY public.cfa_durable_submission
    ADD CONSTRAINT cfa_durable_submission_pkey PRIMARY KEY (scope_id, request_id);

-- CONSTRAINT: cfa_durable_submission cfa_durable_submission_queue_sequence_key
ALTER TABLE ONLY public.cfa_durable_submission
    ADD CONSTRAINT cfa_durable_submission_queue_sequence_key UNIQUE (queue_sequence);

-- CONSTRAINT: cfa_material_storage_namespace cfa_material_storage_namespace_pkey
ALTER TABLE ONLY public.cfa_material_storage_namespace
    ADD CONSTRAINT cfa_material_storage_namespace_pkey PRIMARY KEY (tenant);

-- CONSTRAINT: cfa_model_attempt cfa_model_attempt_pkey
ALTER TABLE ONLY public.cfa_model_attempt
    ADD CONSTRAINT cfa_model_attempt_pkey PRIMARY KEY (tenant, run_id, call_id, attempt_no);

-- CONSTRAINT: cfa_model_logical_result cfa_model_logical_result_pkey
ALTER TABLE ONLY public.cfa_model_logical_result
    ADD CONSTRAINT cfa_model_logical_result_pkey PRIMARY KEY (tenant, run_id, call_id);

-- CONSTRAINT: cfa_model_run_budget cfa_model_run_budget_pkey
ALTER TABLE ONLY public.cfa_model_run_budget
    ADD CONSTRAINT cfa_model_run_budget_pkey PRIMARY KEY (tenant, run_id);

-- CONSTRAINT: cfa_model_usage_evidence cfa_model_usage_evidence_pkey
ALTER TABLE ONLY public.cfa_model_usage_evidence
    ADD CONSTRAINT cfa_model_usage_evidence_pkey PRIMARY KEY (tenant, run_id, call_id, attempt_no, charge_id, digest);

-- DEFAULT: cfa_durable_background accepted_sequence
ALTER TABLE ONLY public.cfa_durable_background ALTER COLUMN accepted_sequence SET DEFAULT nextval('public.cfa_durable_background_accepted_sequence_seq'::regclass);

-- DEFAULT: cfa_durable_submission queue_sequence
ALTER TABLE ONLY public.cfa_durable_submission ALTER COLUMN queue_sequence SET DEFAULT nextval('public.cfa_durable_submission_queue_sequence_seq'::regclass);

-- SEQUENCE OWNED BY: cfa_durable_background_accepted_sequence_seq
ALTER SEQUENCE public.cfa_durable_background_accepted_sequence_seq OWNED BY public.cfa_durable_background.accepted_sequence;

-- SEQUENCE OWNED BY: cfa_durable_submission_queue_sequence_seq
ALTER SEQUENCE public.cfa_durable_submission_queue_sequence_seq OWNED BY public.cfa_durable_submission.queue_sequence;

-- INDEX: cfa_durable_background_notifications
CREATE INDEX cfa_durable_background_notifications ON public.cfa_durable_background USING btree (scope_id, target_session_id, notification_sequence) WHERE (delivered_at IS NOT NULL);

-- INDEX: cfa_durable_background_pending
CREATE INDEX cfa_durable_background_pending ON public.cfa_durable_background USING btree (scope_id, accepted_sequence) WHERE (delivered_at IS NULL);

-- INDEX: cfa_durable_inbox_expiry
CREATE INDEX cfa_durable_inbox_expiry ON public.cfa_durable_inbox USING btree (tenant, approval_deadline, event_id) WHERE ((resolved = false) AND (approval_deadline IS NOT NULL));

-- INDEX: cfa_durable_inbox_run
CREATE INDEX cfa_durable_inbox_run ON public.cfa_durable_inbox USING btree (tenant, run_id, created_at, event_id);

-- INDEX: idx_cfa_durable_emission_origin
CREATE UNIQUE INDEX idx_cfa_durable_emission_origin ON public.cfa_durable_session_fact USING btree (scope_id, run_id, emission_seq) WHERE ((origin_kind)::text = 'EMISSION'::text);

-- INDEX: idx_cfa_durable_mutation_origin
CREATE UNIQUE INDEX idx_cfa_durable_mutation_origin ON public.cfa_durable_session_fact USING btree (scope_id, request_id) WHERE ((origin_kind)::text = 'MUTATION'::text);

-- INDEX: idx_cfa_durable_projection_pending
CREATE INDEX idx_cfa_durable_projection_pending ON public.cfa_durable_admission USING btree (scope_id, accepted_at, run_id) WHERE (settled_at IS NULL);

-- INDEX: idx_cfa_durable_session_gate
CREATE UNIQUE INDEX idx_cfa_durable_session_gate ON public.cfa_durable_admission USING btree (scope_id, session_id) WHERE ((session_id IS NOT NULL) AND (released_at IS NULL));

-- INDEX: idx_cfa_durable_submission_pending
CREATE INDEX idx_cfa_durable_submission_pending ON public.cfa_durable_submission USING btree (scope_id, session_id, queue_sequence) WHERE ((state)::text = 'PENDING'::text);

-- FK CONSTRAINT: cfa_durable_admission cfa_durable_admission_run_id_fkey
ALTER TABLE ONLY public.cfa_durable_admission
    ADD CONSTRAINT cfa_durable_admission_run_id_fkey FOREIGN KEY (run_id) REFERENCES public.cf_durable_run(run_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_admission cfa_durable_admission_scope_id_session_id_fkey
ALTER TABLE ONLY public.cfa_durable_admission
    ADD CONSTRAINT cfa_durable_admission_scope_id_session_id_fkey FOREIGN KEY (scope_id, session_id) REFERENCES public.cfa_durable_session_head(scope_id, session_id);

-- FK CONSTRAINT: cfa_durable_background cfa_durable_background_child_run_id_fkey
ALTER TABLE ONLY public.cfa_durable_background
    ADD CONSTRAINT cfa_durable_background_child_run_id_fkey FOREIGN KEY (child_run_id) REFERENCES public.cf_durable_run(run_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_background cfa_durable_background_parent_run_id_fkey
ALTER TABLE ONLY public.cfa_durable_background
    ADD CONSTRAINT cfa_durable_background_parent_run_id_fkey FOREIGN KEY (parent_run_id) REFERENCES public.cf_durable_run(run_id);

-- FK CONSTRAINT: cfa_durable_receipt cfa_durable_receipt_tenant_result_digest_fkey
ALTER TABLE ONLY public.cfa_durable_receipt
    ADD CONSTRAINT cfa_durable_receipt_tenant_result_digest_fkey FOREIGN KEY (tenant, result_digest) REFERENCES public.cfa_durable_content(tenant, digest);

-- FK CONSTRAINT: cfa_durable_session_fact cfa_durable_session_fact_scope_id_session_id_fkey
ALTER TABLE ONLY public.cfa_durable_session_fact
    ADD CONSTRAINT cfa_durable_session_fact_scope_id_session_id_fkey FOREIGN KEY (scope_id, session_id) REFERENCES public.cfa_durable_session_head(scope_id, session_id);

-- FK CONSTRAINT: cfa_durable_submission cfa_durable_submission_run_id_fkey
ALTER TABLE ONLY public.cfa_durable_submission
    ADD CONSTRAINT cfa_durable_submission_run_id_fkey FOREIGN KEY (run_id) REFERENCES public.cfa_durable_admission(run_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_submission cfa_durable_submission_scope_id_session_id_fkey
ALTER TABLE ONLY public.cfa_durable_submission
    ADD CONSTRAINT cfa_durable_submission_scope_id_session_id_fkey FOREIGN KEY (scope_id, session_id) REFERENCES public.cfa_durable_session_head(scope_id, session_id);

-- FK CONSTRAINT: cfa_model_logical_result cfa_model_logical_result_tenant_run_id_call_id_attempt_no_fkey
ALTER TABLE ONLY public.cfa_model_logical_result
    ADD CONSTRAINT cfa_model_logical_result_tenant_run_id_call_id_attempt_no_fkey FOREIGN KEY (tenant, run_id, call_id, attempt_no) REFERENCES public.cfa_model_attempt(tenant, run_id, call_id, attempt_no);

-- FK CONSTRAINT: cfa_model_logical_result cfa_model_logical_result_tenant_run_id_fkey
ALTER TABLE ONLY public.cfa_model_logical_result
    ADD CONSTRAINT cfa_model_logical_result_tenant_run_id_fkey FOREIGN KEY (tenant, run_id) REFERENCES public.cfa_model_run_budget(tenant, run_id);

-- FK CONSTRAINT: cfa_model_usage_evidence cfa_model_usage_evidence_tenant_run_id_call_id_attempt_no_fkey
ALTER TABLE ONLY public.cfa_model_usage_evidence
    ADD CONSTRAINT cfa_model_usage_evidence_tenant_run_id_call_id_attempt_no_fkey FOREIGN KEY (tenant, run_id, call_id, attempt_no) REFERENCES public.cfa_model_attempt(tenant, run_id, call_id, attempt_no);

-- TRIGGER: cfa_durable_admission cfa_durable_admission_domain
CREATE TRIGGER cfa_durable_admission_domain BEFORE INSERT ON public.cfa_durable_admission FOR EACH ROW EXECUTE FUNCTION public.cfa_durable_admission_domain_guard();

-- TRIGGER: cfa_durable_admission trg_cfa_durable_admission_guard
CREATE TRIGGER trg_cfa_durable_admission_guard BEFORE UPDATE ON public.cfa_durable_admission FOR EACH ROW EXECUTE FUNCTION public.cfa_durable_admission_guard();

-- TRIGGER: cfa_durable_application_domain cfa_durable_application_domain_immutable
CREATE TRIGGER cfa_durable_application_domain_immutable BEFORE DELETE OR UPDATE ON public.cfa_durable_application_domain FOR EACH ROW EXECUTE FUNCTION public.cfa_durable_application_domain_guard();

-- TRIGGER: cfa_durable_background cfa_durable_background_immutable
CREATE TRIGGER cfa_durable_background_immutable BEFORE UPDATE ON public.cfa_durable_background FOR EACH ROW EXECUTE FUNCTION public.cfa_durable_background_guard();

-- TRIGGER: cfa_durable_content cfa_material_format_guard
CREATE TRIGGER cfa_material_format_guard BEFORE INSERT OR UPDATE ON public.cfa_durable_content FOR EACH ROW EXECUTE FUNCTION public.cfa_material_format_guard();

-- TRIGGER: cfa_durable_session_fact trg_cfa_durable_fact_immutable
CREATE TRIGGER trg_cfa_durable_fact_immutable BEFORE UPDATE ON public.cfa_durable_session_fact FOR EACH ROW EXECUTE FUNCTION public.cfa_durable_fact_immutable();

-- TRIGGER: cfa_durable_submission trg_cfa_durable_submission_guard
CREATE TRIGGER trg_cfa_durable_submission_guard BEFORE UPDATE ON public.cfa_durable_submission FOR EACH ROW EXECUTE FUNCTION public.cfa_durable_submission_guard();

-- TRIGGER: cfa_material_storage_namespace cfa_material_namespace_immutable
CREATE TRIGGER cfa_material_namespace_immutable BEFORE DELETE OR UPDATE ON public.cfa_material_storage_namespace FOR EACH ROW EXECUTE FUNCTION public.cfa_material_namespace_immutable();

-- TRIGGER: cfa_model_attempt cfa_model_attempt_write_once
CREATE TRIGGER cfa_model_attempt_write_once BEFORE DELETE OR UPDATE ON public.cfa_model_attempt FOR EACH ROW EXECUTE FUNCTION public.cfa_model_attempt_guard();

-- TRIGGER: cfa_model_logical_result cfa_model_logical_result_immutable
CREATE TRIGGER cfa_model_logical_result_immutable BEFORE DELETE OR UPDATE ON public.cfa_model_logical_result FOR EACH ROW EXECUTE FUNCTION public.cfa_model_usage_guard();

-- TRIGGER: cfa_model_run_budget cfa_model_run_budget_immutable
CREATE TRIGGER cfa_model_run_budget_immutable BEFORE DELETE OR UPDATE ON public.cfa_model_run_budget FOR EACH ROW EXECUTE FUNCTION public.cfa_model_usage_guard();

-- TRIGGER: cfa_model_usage_evidence cfa_model_usage_append_only
CREATE TRIGGER cfa_model_usage_append_only BEFORE DELETE OR UPDATE ON public.cfa_model_usage_evidence FOR EACH ROW EXECUTE FUNCTION public.cfa_model_usage_guard();
