-- Current session schema for a fresh installation.
-- No historical backfill or retained-data conversion. The caller owns the migration transaction.
DO $$ BEGIN
 IF EXISTS(SELECT 1 FROM cfa_durable_session_head) OR EXISTS(SELECT 1 FROM cfa_durable_admission)
 OR EXISTS(SELECT 1 FROM cfa_durable_submission) OR EXISTS(SELECT 1 FROM cfa_durable_application_domain)
 OR EXISTS(SELECT 1 FROM cf_durable_run) THEN
  RAISE EXCEPTION 'Session contract requires a fresh dedicated execution database';
 END IF;
END $$;
ALTER TABLE public."cfa_durable_admission" DROP CONSTRAINT "cfa_durable_admission_check1";
ALTER TABLE public."cfa_durable_submission" DROP CONSTRAINT "cfa_durable_submission_canonical_intent_check";
ALTER TABLE public."cfa_durable_submission" DROP CONSTRAINT "cfa_durable_submission_check";
ALTER TABLE public."cfa_durable_submission" DROP CONSTRAINT "cfa_durable_submission_check1";
ALTER TABLE public."cfa_durable_submission" DROP CONSTRAINT "cfa_durable_submission_fixed_history_head_check";
ALTER TABLE public."cfa_durable_submission" DROP CONSTRAINT "cfa_durable_submission_queue_sequence_key";
ALTER TABLE public."cfa_durable_submission" DROP CONSTRAINT "cfa_durable_submission_request_payload_check";
ALTER TABLE public."cfa_durable_submission" DROP CONSTRAINT "cfa_durable_submission_state_check";
DROP INDEX public."idx_cfa_durable_session_gate";
DROP TRIGGER "trg_cfa_durable_submission_guard" ON public."cfa_durable_submission";

-- DOMAIN: cfa_digest
CREATE DOMAIN public.cfa_digest AS character(64) COLLATE pg_catalog."C"
	CONSTRAINT cfa_digest_check CHECK (((length(VALUE) = 64) AND (VALUE !~ '[^0-9a-f]'::text)));

-- DOMAIN: cfa_opaque
CREATE DOMAIN public.cfa_opaque AS character varying(256) COLLATE pg_catalog."C"
	CONSTRAINT cfa_opaque_check CHECK (((octet_length(VALUE) BETWEEN 1 AND 256) AND ((VALUE)::text !~ '[^A-Za-z0-9._~-]'::text)));

-- SEQUENCE: cfa_durable_submission_discovery_sequence_seq
CREATE SEQUENCE public.cfa_durable_submission_discovery_sequence_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;

-- TABLE: cfa_durable_child_link
CREATE TABLE public.cfa_durable_child_link (
    scope_id character varying(160) NOT NULL,
    session_id character varying(160) NOT NULL,
    link_command_id public.cfa_opaque NOT NULL,
    target_id public.cfa_opaque NOT NULL,
    target_binding_ref public.cfa_digest NOT NULL,
    target_parent_scope public.cfa_opaque NOT NULL,
    create_key public.cfa_opaque NOT NULL,
    configuration_key public.cfa_opaque NOT NULL,
    latest_goal_revision bigint NOT NULL,
    child_session_id character varying(160),
    child_command_scope public.cfa_opaque,
    creation_command_id public.cfa_opaque,
    configuration_command_id public.cfa_opaque,
    configuration_ref public.cfa_digest,
    configuration_revision bigint,
    CONSTRAINT cfa_durable_child_link_check CHECK ((((child_session_id IS NULL) AND (child_command_scope IS NULL) AND (creation_command_id IS NULL) AND (configuration_command_id IS NULL) AND (configuration_ref IS NULL) AND (configuration_revision IS NULL)) OR ((child_session_id IS NOT NULL) AND (child_command_scope IS NOT NULL) AND (creation_command_id IS NOT NULL) AND (configuration_command_id IS NOT NULL) AND (configuration_ref IS NOT NULL) AND (configuration_revision = 1)))),
    CONSTRAINT cfa_durable_child_link_latest_goal_revision_check CHECK (((latest_goal_revision >= 1) AND (latest_goal_revision <= 1024)))
);

-- TABLE: cfa_durable_child_work
CREATE TABLE public.cfa_durable_child_work (
    scope_id character varying(160) NOT NULL,
    session_id character varying(160) NOT NULL,
    work_command_id public.cfa_opaque NOT NULL,
    parent_turn_id public.cfa_opaque NOT NULL,
    link_command_id public.cfa_opaque NOT NULL,
    goal_revision bigint NOT NULL,
    request_ref public.cfa_digest NOT NULL,
    submit_key public.cfa_opaque NOT NULL,
    deadline timestamp(6) with time zone NOT NULL,
    admitted_revision bigint NOT NULL,
    state character varying(16) DEFAULT 'ACCEPTED'::character varying NOT NULL,
    child_submit_command_id public.cfa_opaque,
    dispatch_effect_id character varying(160),
    dispatch_evidence_ref public.cfa_digest,
    dispatched_at timestamp(6) with time zone,
    failure_code character varying(256),
    delivery_ref public.cfa_digest,
    delivery_effect_id character varying(160),
    settlement_ref public.cfa_digest,
    adoption_ref public.cfa_digest,
    cancel_cause_command_id public.cfa_opaque,
    cancel_command_id public.cfa_opaque,
    cancel_evidence_ref public.cfa_digest,
    cancel_requested_at timestamp(6) with time zone,
    closure_ref public.cfa_digest,
    CONSTRAINT cfa_child_cancel_shape CHECK ((((cancel_cause_command_id IS NULL) AND (cancel_command_id IS NULL) AND (cancel_evidence_ref IS NULL) AND (cancel_requested_at IS NULL)) OR ((cancel_cause_command_id IS NOT NULL) AND (cancel_evidence_ref IS NOT NULL) AND (cancel_requested_at IS NOT NULL) AND (child_submit_command_id IS NOT NULL) AND (dispatch_evidence_ref IS NOT NULL) AND (closure_ref IS NULL)))),
    CONSTRAINT cfa_child_closure_shape CHECK (((closure_ref IS NULL) OR (((state)::text = 'CLOSED'::text) AND (failure_code IN ('PARENT_CANCELLED_BEFORE_DISPATCH', 'DEADLINE_BEFORE_DISPATCH')) AND (failure_code IS NOT NULL) AND (cancel_evidence_ref IS NULL)))),
    CONSTRAINT cfa_child_dispatch_or_closure CHECK (((((state)::text = 'ACCEPTED'::text) AND (child_submit_command_id IS NULL) AND (dispatch_effect_id IS NULL) AND (dispatch_evidence_ref IS NULL) AND (dispatched_at IS NULL) AND (closure_ref IS NULL) AND (delivery_ref IS NULL) AND (adoption_ref IS NULL) AND (settlement_ref IS NULL)) OR ((state IN ('DISPATCHED', 'CLOSED')) AND (dispatch_evidence_ref IS NOT NULL) AND (dispatched_at IS NOT NULL) AND (closure_ref IS NULL)) OR (((state)::text = 'CLOSED'::text) AND ((closure_ref IS NOT NULL) OR (settlement_ref IS NOT NULL)) AND (child_submit_command_id IS NULL) AND (dispatch_effect_id IS NULL) AND (dispatch_evidence_ref IS NULL) AND (dispatched_at IS NULL) AND (delivery_ref IS NULL) AND (adoption_ref IS NULL) AND (cancel_evidence_ref IS NULL)))),
    CONSTRAINT cfa_durable_child_work_admitted_revision_check CHECK ((admitted_revision > 0)),
    CONSTRAINT cfa_durable_child_work_check1 CHECK (((delivery_ref IS NULL) = (delivery_effect_id IS NULL))),
    CONSTRAINT cfa_durable_child_work_check2 CHECK (((child_submit_command_id IS NULL) OR (dispatch_effect_id IS NOT NULL))),
    CONSTRAINT cfa_durable_child_work_check3 CHECK (((adoption_ref IS NULL) OR ((delivery_ref IS NOT NULL) AND (settlement_ref IS NULL)))),
    CONSTRAINT cfa_durable_child_work_goal_revision_check CHECK (((goal_revision >= 1) AND (goal_revision <= 1024))),
    CONSTRAINT cfa_durable_child_work_state_check CHECK ((state IN ('ACCEPTED', 'DISPATCHED', 'CLOSED')))
);

-- TABLE: cfa_durable_command
CREATE TABLE public.cfa_durable_command (
    command_id public.cfa_opaque NOT NULL,
    scope_id character varying(160) NOT NULL,
    scope_ref public.cfa_opaque NOT NULL,
    scope_kind character varying(8) NOT NULL,
    command_key public.cfa_opaque NOT NULL,
    kind character varying(24) NOT NULL,
    owner_session_id character varying(160),
    created_session_id character varying(160),
    target_turn_id public.cfa_opaque,
    target_interaction_id public.cfa_opaque,
    expected_interaction_revision bigint,
    decision_ref public.cfa_digest,
    intent_schema character varying(64) NOT NULL,
    intent_bytes bytea NOT NULL,
    intent_digest public.cfa_digest NOT NULL,
    trusted_context_ref public.cfa_digest NOT NULL,
    receipt_schema character varying(64) NOT NULL,
    receipt_bytes bytea NOT NULL,
    receipt_digest public.cfa_digest NOT NULL,
    profile_ref public.cfa_digest NOT NULL,
    accepted_at timestamp(6) with time zone NOT NULL,
    admitted_revision bigint NOT NULL,
    application character varying(16),
    disposition_code character varying(96),
    disposition_revision bigint,
    claim_closed boolean DEFAULT true NOT NULL,
    claim_closed_at timestamp(6) with time zone,
    claim_close_code character varying(96),
    delivery_run_id uuid,
    delivery_seq bigint DEFAULT 0 NOT NULL,
    current_claim_owner uuid,
    current_claimed_at timestamp(6) with time zone,
    current_lease_until timestamp(6) with time zone,
    next_delivery_at timestamp(6) with time zone,
    unknown_ever boolean DEFAULT false NOT NULL,
    first_unknown_delivery_no bigint,
    ack_basis character varying(32),
    ack_delivery_no bigint,
    ack_evidence_ref public.cfa_digest,
    integrity_conflict_ref public.cfa_digest,
    accepted_visibility_revision bigint DEFAULT 0 NOT NULL,
    configuration_ref public.cfa_digest,
    pause_cause_command_id public.cfa_opaque,
    pause_origin_ref public.cfa_digest,
    pause_release_command_id public.cfa_opaque,
    queued_pause_active boolean DEFAULT false NOT NULL,
    target_context_command_id public.cfa_opaque,
    CONSTRAINT cfa_context_command_target_shape CHECK ((((((kind)::text = 'PREPARE_CONTEXT'::text) AND ((target_context_command_id)::text = (command_id)::text)) OR (((kind)::text = 'CANCEL_CONTEXT_WORK'::text) AND (target_context_command_id IS NOT NULL) AND ((target_context_command_id)::text <> (command_id)::text)) OR ((kind NOT IN ('PREPARE_CONTEXT', 'CANCEL_CONTEXT_WORK')) AND (target_context_command_id IS NULL))) IS TRUE)),
    CONSTRAINT cfa_control_delivery_kind CHECK ((claim_closed OR ((kind IN ('CANCEL_TURN', 'RESPOND', 'PAUSE_TURN', 'RESUME_TURN')) AND (application IN ('PENDING', 'UNKNOWN')) AND (delivery_run_id IS NOT NULL)))),
    CONSTRAINT cfa_durable_command_accepted_visibility_revision_check CHECK ((accepted_visibility_revision >= 0)),
    CONSTRAINT cfa_durable_command_admitted_revision_check CHECK ((admitted_revision >= 1)),
    CONSTRAINT cfa_durable_command_application_check CHECK ((application IN ('PENDING', 'UNKNOWN', 'APPLIED', 'NOT_APPLIED'))),
    CONSTRAINT cfa_durable_command_check1 CHECK ((((kind)::text = 'RESPOND'::text) = ((target_interaction_id IS NOT NULL) AND (expected_interaction_revision IS NOT NULL) AND (decision_ref IS NOT NULL)))),
    CONSTRAINT cfa_durable_command_check3 CHECK ((((application IS NULL) AND (disposition_code IS NULL) AND (disposition_revision IS NULL)) OR ((application IS NOT NULL) AND (disposition_code IS NOT NULL) AND (disposition_revision >= admitted_revision)))),
    CONSTRAINT cfa_durable_command_check4 CHECK ((claim_closed = ((claim_closed_at IS NOT NULL) AND (claim_close_code IS NOT NULL)))),
    CONSTRAINT cfa_durable_command_check5 CHECK ((((delivery_seq = 0) AND (current_claim_owner IS NULL) AND (current_claimed_at IS NULL) AND (current_lease_until IS NULL)) OR ((delivery_seq > 0) AND (delivery_run_id IS NOT NULL) AND (current_claim_owner IS NOT NULL) AND (current_claimed_at IS NOT NULL) AND (current_lease_until >= current_claimed_at)))),
    CONSTRAINT cfa_durable_command_check6 CHECK (((application NOT IN ('APPLIED', 'NOT_APPLIED')) OR claim_closed)),
    CONSTRAINT cfa_durable_command_check8 CHECK (((first_unknown_delivery_no IS NULL) OR ((first_unknown_delivery_no >= 1) AND (first_unknown_delivery_no <= delivery_seq)))),
    CONSTRAINT cfa_durable_command_check9 CHECK (((ack_delivery_no IS NULL) OR ((ack_delivery_no >= 1) AND (ack_delivery_no <= delivery_seq)))),
    CONSTRAINT cfa_durable_command_delivery_seq_check CHECK (((delivery_seq >= 0) AND (delivery_seq <= 8))),
    CONSTRAINT cfa_durable_command_expected_interaction_revision_check CHECK (((expected_interaction_revision IS NULL) OR (expected_interaction_revision > 0))),
    CONSTRAINT cfa_durable_command_intent_bytes_check CHECK (((octet_length(intent_bytes) >= 1) AND (octet_length(intent_bytes) <= 1048576))),
    CONSTRAINT cfa_durable_command_receipt_bytes_check CHECK (((octet_length(receipt_bytes) >= 1) AND (octet_length(receipt_bytes) <= 2097152))),
    CONSTRAINT cfa_pause_command_shape CHECK ((((((kind)::text = 'PAUSE_TURN'::text) AND ((pause_cause_command_id)::text = (command_id)::text) AND (pause_origin_ref IS NOT NULL)) OR (((kind)::text = 'RESUME_TURN'::text) AND ((pause_cause_command_id)::text <> (command_id)::text) AND (pause_origin_ref IS NOT NULL) AND (pause_release_command_id IS NULL) AND (NOT queued_pause_active)) OR ((kind NOT IN ('PAUSE_TURN', 'RESUME_TURN')) AND (pause_cause_command_id IS NULL) AND (pause_origin_ref IS NULL) AND (pause_release_command_id IS NULL) AND (NOT queued_pause_active))) IS TRUE)),
    CONSTRAINT cfa_pause_queued_shape CHECK (((NOT queued_pause_active) OR (((kind)::text = 'PAUSE_TURN'::text) AND (delivery_run_id IS NULL) AND ((application)::text = 'APPLIED'::text) AND claim_closed AND (delivery_seq = 0)))),
    CONSTRAINT cfa_session_command_configuration_shape CHECK (((((kind)::text = 'UPDATE_SESSION'::text) AND (configuration_ref IS NOT NULL)) OR (kind IN ('CREATE_SESSION', 'FORK_SESSION', 'SUBMIT')) OR ((kind NOT IN ('CREATE_SESSION', 'FORK_SESSION', 'SUBMIT', 'UPDATE_SESSION')) AND (configuration_ref IS NULL)))),
    CONSTRAINT cfa_session_command_kind CHECK ((kind IN ('CREATE_SESSION', 'FORK_SESSION', 'SUBMIT', 'UPDATE_SESSION', 'CANCEL_TURN', 'RESPOND', 'CLOSE_NEW_WORK', 'SEAL_COMMANDS', 'PAUSE_TURN', 'RESUME_TURN', 'PREPARE_CONTEXT', 'CANCEL_CONTEXT_WORK', 'CONTRIBUTE_MEMORY', 'REVOKE_MEMORY_SOURCE', 'SUBMIT_CHILD', 'SETTLE_CHILD_WORK'))),
    CONSTRAINT cfa_session_command_no_delivery CHECK (((kind IN ('CREATE_SESSION', 'FORK_SESSION', 'SUBMIT', 'UPDATE_SESSION', 'PREPARE_CONTEXT', 'CANCEL_CONTEXT_WORK', 'CONTRIBUTE_MEMORY', 'REVOKE_MEMORY_SOURCE', 'SUBMIT_CHILD', 'SETTLE_CHILD_WORK')) = (application IS NULL))),
    CONSTRAINT cfa_session_command_shape CHECK ((((kind IN ('CREATE_SESSION', 'FORK_SESSION')) AND ((scope_kind)::text = 'PARENT'::text) AND (owner_session_id IS NULL) AND (created_session_id IS NOT NULL) AND (target_turn_id IS NULL)) OR ((kind IN ('SUBMIT', 'CANCEL_TURN', 'RESPOND', 'PAUSE_TURN', 'RESUME_TURN', 'PREPARE_CONTEXT', 'SUBMIT_CHILD', 'SETTLE_CHILD_WORK')) AND ((scope_kind)::text = 'SESSION'::text) AND (owner_session_id IS NOT NULL) AND (created_session_id IS NULL) AND (target_turn_id IS NOT NULL)) OR ((kind IN ('UPDATE_SESSION', 'CLOSE_NEW_WORK', 'SEAL_COMMANDS', 'CANCEL_CONTEXT_WORK', 'CONTRIBUTE_MEMORY', 'REVOKE_MEMORY_SOURCE')) AND ((scope_kind)::text = 'SESSION'::text) AND (owner_session_id IS NOT NULL) AND (created_session_id IS NULL) AND (target_turn_id IS NULL))))
);

-- TABLE: cfa_durable_context_adoption
CREATE TABLE public.cfa_durable_context_adoption (
    scope_id character varying(160) NOT NULL,
    session_id character varying(160) NOT NULL,
    turn_id public.cfa_opaque NOT NULL,
    run_id uuid NOT NULL,
    prepare_command_id public.cfa_opaque NOT NULL,
    candidate_ref public.cfa_digest NOT NULL,
    source_manifest_ref public.cfa_digest NOT NULL,
    context_revision bigint NOT NULL,
    adopted_at timestamp(6) with time zone NOT NULL,
    step_ref public.cfa_digest NOT NULL,
    provider_turn_id public.cfa_opaque NOT NULL,
    tenant character varying(160) NOT NULL,
    effect_id character varying(160) NOT NULL,
    input_frame_ref public.cfa_digest NOT NULL,
    observation_ref public.cfa_digest NOT NULL,
    result_ref public.cfa_digest NOT NULL,
    proof_ref public.cfa_digest NOT NULL,
    CONSTRAINT cfa_durable_context_adoption_context_revision_check CHECK ((context_revision > 0))
);

-- TABLE: cfa_durable_context_work
CREATE TABLE public.cfa_durable_context_work (
    scope_id character varying(160) NOT NULL,
    session_id character varying(160) NOT NULL,
    prepare_command_id public.cfa_opaque NOT NULL,
    work_id public.cfa_opaque NOT NULL,
    origin_turn_id public.cfa_opaque NOT NULL,
    origin_run_id uuid NOT NULL,
    request_ref public.cfa_digest NOT NULL,
    source_manifest_ref public.cfa_digest NOT NULL,
    policy_id public.cfa_opaque NOT NULL,
    policy_generation public.cfa_opaque NOT NULL,
    deadline timestamp(6) with time zone NOT NULL,
    candidate_expires_at timestamp(6) with time zone NOT NULL,
    expected_context_revision bigint NOT NULL,
    expected_history_head bigint NOT NULL,
    execution character varying(16) NOT NULL,
    revision bigint NOT NULL,
    accepted_at timestamp(6) with time zone NOT NULL,
    retained_bytes bigint NOT NULL,
    cancel_command_id public.cfa_opaque,
    cancelled_at timestamp(6) with time zone,
    load_effect_id uuid,
    read_effect_id uuid,
    record_effect_id uuid,
    observation_ref public.cfa_digest,
    candidate_ref public.cfa_digest,
    candidate_source_manifest_ref public.cfa_digest,
    failure_code public.cfa_opaque,
    recorded_at timestamp(6) with time zone,
    kind character varying(16) DEFAULT 'RETRIEVAL'::character varying NOT NULL,
    logical_call_id public.cfa_opaque,
    CONSTRAINT cfa_context_work_call CHECK ((((kind)::text = 'SUMMARY'::text) = (logical_call_id IS NOT NULL))),
    CONSTRAINT cfa_context_work_kind CHECK ((kind IN ('RETRIEVAL', 'SUMMARY'))),
    CONSTRAINT cfa_durable_context_work_check CHECK (((deadline > accepted_at) AND (candidate_expires_at >= deadline))),
    CONSTRAINT cfa_durable_context_work_check1 CHECK (((cancel_command_id IS NULL) = (cancelled_at IS NULL))),
    CONSTRAINT cfa_durable_context_work_check2 CHECK ((((observation_ref IS NULL) AND (record_effect_id IS NULL) AND (recorded_at IS NULL)) OR ((observation_ref IS NOT NULL) AND (record_effect_id IS NOT NULL) AND (recorded_at IS NOT NULL) AND (read_effect_id IS NOT NULL)))),
    CONSTRAINT cfa_durable_context_work_check3 CHECK (((candidate_ref IS NULL) = (candidate_source_manifest_ref IS NULL))),
    CONSTRAINT cfa_durable_context_work_check4 CHECK (((candidate_ref IS NULL) OR (observation_ref IS NOT NULL))),
    CONSTRAINT cfa_durable_context_work_check5 CHECK (((execution IN ('FAILED', 'CANCELLED')) = (failure_code IS NOT NULL))),
    CONSTRAINT cfa_durable_context_work_check6 CHECK ((((execution)::text <> 'SUCCEEDED'::text) OR ((candidate_ref IS NOT NULL) AND (observation_ref IS NOT NULL)))),
    CONSTRAINT cfa_durable_context_work_check7 CHECK ((((execution)::text <> 'RUNNING'::text) OR (load_effect_id IS NOT NULL))),
    CONSTRAINT cfa_durable_context_work_check8 CHECK (((read_effect_id IS NULL) OR (load_effect_id IS NOT NULL))),
    CONSTRAINT cfa_durable_context_work_check9 CHECK ((((execution)::text <> 'CANCELLED'::text) OR (cancel_command_id IS NOT NULL))),
    CONSTRAINT cfa_durable_context_work_execution_check CHECK ((execution IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED'))),
    CONSTRAINT cfa_durable_context_work_expected_context_revision_check CHECK ((expected_context_revision >= 0)),
    CONSTRAINT cfa_durable_context_work_expected_history_head_check CHECK ((expected_history_head >= 0)),
    CONSTRAINT cfa_durable_context_work_retained_bytes_check CHECK ((retained_bytes > 0)),
    CONSTRAINT cfa_durable_context_work_revision_check CHECK ((revision > 0))
);

-- TABLE: cfa_durable_fork_source_dependency
CREATE TABLE public.cfa_durable_fork_source_dependency (
    scope_id character varying(160) NOT NULL,
    session_id character varying(160) NOT NULL,
    source_scope_ref public.cfa_opaque NOT NULL,
    source_session_id character varying(160) NOT NULL,
    source_release_ref public.cfa_digest NOT NULL
);

-- TABLE: cfa_durable_material_root
CREATE TABLE public.cfa_durable_material_root (
    scope_ref public.cfa_opaque NOT NULL,
    owner_kind character varying(24) NOT NULL,
    owner_id public.cfa_opaque NOT NULL,
    tenant character varying(160) NOT NULL,
    digest character varying(64) NOT NULL,
    schema_id character varying(160) NOT NULL
);

-- TABLE: cfa_durable_memory_claim
CREATE TABLE public.cfa_durable_memory_claim (
    memory_scope_ref public.cfa_opaque NOT NULL,
    claim_key public.cfa_digest NOT NULL,
    claim_revision bigint NOT NULL,
    material_ref public.cfa_digest NOT NULL,
    memory_revision bigint NOT NULL,
    command_id public.cfa_opaque NOT NULL,
    CONSTRAINT cfa_durable_memory_claim_claim_revision_check CHECK (((claim_revision >= 1) AND (claim_revision <= 128)))
);

-- TABLE: cfa_durable_memory_claim_head
CREATE TABLE public.cfa_durable_memory_claim_head (
    memory_scope_ref public.cfa_opaque NOT NULL,
    claim_key public.cfa_digest NOT NULL,
    claim_revision bigint NOT NULL,
    material_ref public.cfa_digest NOT NULL
);

-- TABLE: cfa_durable_memory_event
CREATE TABLE public.cfa_durable_memory_event (
    memory_scope_ref public.cfa_opaque NOT NULL,
    memory_revision bigint NOT NULL,
    scope_id character varying(160) NOT NULL,
    session_id character varying(160) NOT NULL,
    command_scope_ref public.cfa_opaque NOT NULL,
    command_id public.cfa_opaque NOT NULL,
    source_evidence_ref public.cfa_digest NOT NULL,
    CONSTRAINT cfa_durable_memory_event_memory_revision_check CHECK (((memory_revision >= 1) AND (memory_revision <= 384)))
);

-- TABLE: cfa_durable_memory_scope
CREATE TABLE public.cfa_durable_memory_scope (
    memory_scope_ref public.cfa_opaque NOT NULL,
    identity_kind character varying(8) DEFAULT 'MEMORY'::character varying NOT NULL,
    scope_id character varying(160) NOT NULL,
    owner_binding_ref public.cfa_digest NOT NULL,
    actor_ref public.cfa_digest NOT NULL,
    actor_bytes bytea NOT NULL,
    created_at timestamp(6) with time zone NOT NULL,
    revision bigint DEFAULT 0 NOT NULL,
    contributions bigint DEFAULT 0 NOT NULL,
    revocations bigint DEFAULT 0 NOT NULL,
    retained_text_bytes bigint DEFAULT 0 NOT NULL,
    CONSTRAINT cfa_durable_memory_scope_actor_bytes_check CHECK (((octet_length(actor_bytes) >= 1) AND (octet_length(actor_bytes) <= 16384))),
    CONSTRAINT cfa_durable_memory_scope_check CHECK ((revision = (contributions + revocations))),
    CONSTRAINT cfa_durable_memory_scope_contributions_check CHECK (((contributions >= 0) AND (contributions <= 128))),
    CONSTRAINT cfa_durable_memory_scope_identity_kind_check CHECK (((identity_kind)::text = 'MEMORY'::text)),
    CONSTRAINT cfa_durable_memory_scope_retained_text_bytes_check CHECK (((retained_text_bytes >= 0) AND (retained_text_bytes <= 524288))),
    CONSTRAINT cfa_durable_memory_scope_revision_check CHECK (((revision >= 0) AND (revision <= 384))),
    CONSTRAINT cfa_durable_memory_scope_revocations_check CHECK (((revocations >= 0) AND (revocations <= 256)))
);

-- TABLE: cfa_durable_memory_session
CREATE TABLE public.cfa_durable_memory_session (
    scope_id character varying(160) NOT NULL,
    session_id character varying(160) NOT NULL,
    memory_scope_ref public.cfa_opaque NOT NULL,
    retained_bytes bigint DEFAULT 0 NOT NULL,
    CONSTRAINT cfa_durable_memory_session_retained_bytes_check CHECK (((retained_bytes >= 0) AND (retained_bytes <= 16777216)))
);

-- TABLE: cfa_durable_memory_source
CREATE TABLE public.cfa_durable_memory_source (
    memory_scope_ref public.cfa_opaque NOT NULL,
    source_key public.cfa_digest NOT NULL,
    source_evidence_ref public.cfa_digest NOT NULL,
    source_revision bigint NOT NULL,
    memory_revision bigint NOT NULL,
    revocation_command_id public.cfa_opaque,
    CONSTRAINT cfa_durable_memory_source_check CHECK (((revocation_command_id IS NOT NULL) OR (source_revision = 1))),
    CONSTRAINT cfa_durable_memory_source_source_revision_check CHECK ((source_revision = ANY (ARRAY[(1)::bigint, (2)::bigint])))
);

-- TABLE: cfa_durable_memory_source_dependency
CREATE TABLE public.cfa_durable_memory_source_dependency (
    memory_scope_ref public.cfa_opaque NOT NULL,
    memory_revision bigint NOT NULL,
    scope_id character varying(160) NOT NULL,
    source_scope_ref public.cfa_opaque NOT NULL,
    source_session_id character varying(160) NOT NULL,
    source_release_ref public.cfa_digest NOT NULL
);

-- TABLE: cfa_durable_parent_scope
CREATE TABLE public.cfa_durable_parent_scope (
    parent_scope_ref public.cfa_opaque NOT NULL,
    identity_kind character varying(8) DEFAULT 'PARENT'::character varying NOT NULL,
    scope_id character varying(160) NOT NULL,
    owner_binding_ref public.cfa_digest NOT NULL,
    revision bigint DEFAULT 0 NOT NULL,
    state character varying(24) DEFAULT 'OPEN'::character varying NOT NULL,
    accepted_create_count bigint DEFAULT 0 NOT NULL,
    max_accepted_creates bigint NOT NULL,
    created_at timestamp(6) with time zone NOT NULL,
    new_creates_closed_at timestamp(6) with time zone,
    retired_at timestamp(6) with time zone,
    retirement_basis_ref public.cfa_digest,
    CONSTRAINT cfa_durable_parent_scope_accepted_create_count_check CHECK ((accepted_create_count >= 0)),
    CONSTRAINT cfa_durable_parent_scope_check CHECK ((accepted_create_count <= max_accepted_creates)),
    CONSTRAINT cfa_durable_parent_scope_check1 CHECK (((((state)::text = 'OPEN'::text) AND (new_creates_closed_at IS NULL) AND (retired_at IS NULL) AND (retirement_basis_ref IS NULL)) OR (((state)::text = 'NEW_CREATES_CLOSED'::text) AND (new_creates_closed_at IS NOT NULL) AND (retired_at IS NULL) AND (retirement_basis_ref IS NULL)) OR (((state)::text = 'RETIRED'::text) AND (new_creates_closed_at IS NOT NULL) AND (retired_at IS NOT NULL) AND (retirement_basis_ref IS NOT NULL)))),
    CONSTRAINT cfa_durable_parent_scope_identity_kind_check CHECK (((identity_kind)::text = 'PARENT'::text)),
    CONSTRAINT cfa_durable_parent_scope_max_accepted_creates_check CHECK ((max_accepted_creates > 0)),
    CONSTRAINT cfa_durable_parent_scope_revision_check CHECK ((revision >= 0)),
    CONSTRAINT cfa_durable_parent_scope_state_check CHECK ((state IN ('OPEN', 'NEW_CREATES_CLOSED', 'RETIRED')))
);

-- TABLE: cfa_durable_scope_identity
CREATE TABLE public.cfa_durable_scope_identity (
    scope_ref public.cfa_opaque NOT NULL,
    scope_kind character varying(8) NOT NULL,
    scope_id character varying(160) NOT NULL,
    registered_at timestamp(6) with time zone NOT NULL,
    retired_at timestamp(6) with time zone,
    retirement_basis_ref public.cfa_digest,
    CONSTRAINT cfa_durable_scope_identity_check CHECK (((retired_at IS NULL) = (retirement_basis_ref IS NULL))),
    CONSTRAINT cfa_memory_not_retired CHECK ((((scope_kind)::text <> 'MEMORY'::text) OR (retired_at IS NULL))),
    CONSTRAINT cfa_scope_identity_kind CHECK ((scope_kind IN ('PARENT', 'SESSION', 'MEMORY')))
);

-- TABLE: cfa_durable_session_effect_revision
CREATE TABLE public.cfa_durable_session_effect_revision (
    scope_id character varying(160) NOT NULL,
    session_id character varying(160) NOT NULL,
    operation_id public.cfa_opaque NOT NULL,
    revision bigint NOT NULL,
    effect_kind character varying(16) NOT NULL,
    effect_knowledge character varying(16) NOT NULL,
    dispatch_knowledge character varying(24) NOT NULL,
    basis character varying(32) NOT NULL,
    source_refs text[] NOT NULL,
    observed_at timestamp(6) with time zone NOT NULL,
    prepared_ref public.cfa_digest,
    fact_digest public.cfa_digest NOT NULL,
    CONSTRAINT cfa_durable_session_effect_revision_basis_check CHECK ((basis IN ('READ_RESULT', 'PRE_DISPATCH_DECISION', 'TARGET_RECEIPT', 'NATIVE_DISPATCH'))),
    CONSTRAINT cfa_durable_session_effect_revision_check CHECK ((((effect_kind)::text = 'WRITE'::text) = (prepared_ref IS NOT NULL))),
    CONSTRAINT cfa_durable_session_effect_revision_check1 CHECK (((((basis)::text = 'READ_RESULT'::text) AND ((effect_kind)::text = 'READ'::text) AND ((effect_knowledge)::text = 'APPLIED'::text)) OR (((basis)::text = 'PRE_DISPATCH_DECISION'::text) AND ((effect_kind)::text = 'READ'::text) AND ((effect_knowledge)::text = 'NOT_APPLIED'::text) AND ((dispatch_knowledge)::text = 'NOT_DISPATCHED'::text)) OR (((basis)::text = 'TARGET_RECEIPT'::text) AND ((effect_kind)::text = 'WRITE'::text)) OR (((basis)::text = 'NATIVE_DISPATCH'::text) AND ((effect_knowledge)::text = 'UNKNOWN'::text)))),
    CONSTRAINT cfa_durable_session_effect_revision_dispatch_knowledge_check CHECK ((dispatch_knowledge IN ('NOT_DISPATCHED', 'IN_FLIGHT', 'MAY_HAVE_DISPATCHED', 'ACKNOWLEDGED'))),
    CONSTRAINT cfa_durable_session_effect_revision_effect_kind_check CHECK ((effect_kind IN ('READ', 'WRITE'))),
    CONSTRAINT cfa_durable_session_effect_revision_effect_knowledge_check CHECK ((effect_knowledge IN ('APPLIED', 'NOT_APPLIED', 'UNKNOWN'))),
    CONSTRAINT cfa_durable_session_effect_revision_revision_check CHECK ((revision > 0)),
    CONSTRAINT cfa_durable_session_effect_revision_source_refs_check CHECK (((cardinality(source_refs) >= 1) AND (cardinality(source_refs) <= 64)))
);

-- TABLE: cfa_durable_session_fork
CREATE TABLE public.cfa_durable_session_fork (
    scope_id character varying(160) NOT NULL,
    session_id character varying(160) NOT NULL,
    fork_command_id public.cfa_opaque NOT NULL,
    source_scope_ref public.cfa_opaque NOT NULL,
    source_session_id character varying(160) NOT NULL,
    source_history_head bigint NOT NULL,
    source_revision bigint NOT NULL,
    retained_history_head bigint NOT NULL,
    manifest_ref public.cfa_digest NOT NULL,
    source_view_ref public.cfa_digest NOT NULL,
    exclusion_ref public.cfa_digest NOT NULL,
    depth integer NOT NULL,
    CONSTRAINT cfa_durable_session_fork_check CHECK (((retained_history_head >= 0) AND (retained_history_head <= source_history_head))),
    CONSTRAINT cfa_durable_session_fork_check1 CHECK (((session_id)::text <> (source_session_id)::text)),
    CONSTRAINT cfa_durable_session_fork_depth_check CHECK (((depth >= 1) AND (depth <= 16))),
    CONSTRAINT cfa_durable_session_fork_source_history_head_check CHECK ((source_history_head >= 0)),
    CONSTRAINT cfa_durable_session_fork_source_revision_check CHECK ((source_revision >= 0))
);

-- TABLE: cfa_durable_session_revision_fact
CREATE TABLE public.cfa_durable_session_revision_fact (
    scope_id character varying(160) NOT NULL,
    session_id character varying(160) NOT NULL,
    revision bigint NOT NULL,
    kind character varying(32) NOT NULL,
    fact_bytes bytea NOT NULL,
    fact_digest public.cfa_digest NOT NULL,
    CONSTRAINT cfa_durable_session_revision_fact_revision_check CHECK ((revision >= 1))
);

-- TABLE: cfa_durable_session_turn_effect
CREATE TABLE public.cfa_durable_session_turn_effect (
    scope_id character varying(160) NOT NULL,
    session_id character varying(160) NOT NULL,
    turn_id public.cfa_opaque NOT NULL,
    operation_id public.cfa_opaque NOT NULL,
    linked_revision bigint NOT NULL,
    prepared_ref public.cfa_digest,
    CONSTRAINT cfa_durable_session_turn_effect_linked_revision_check CHECK ((linked_revision > 0))
);

-- TABLE: cfa_release_admission_policy_fact
CREATE TABLE public.cfa_release_admission_policy_fact (
    scope_id character varying(160) NOT NULL,
    revision bigint,
    tenant character varying(160) NOT NULL,
    policy_ref public.cfa_digest,
    origin character varying(9) NOT NULL,
    recorded_at timestamp(6) with time zone NOT NULL,
    actor_issuer public.cfa_opaque,
    actor_subject public.cfa_opaque,
    actor_kind character varying(7),
    command_key public.cfa_opaque,
    command_id public.cfa_opaque,
    expected_revision bigint,
    intent_ref public.cfa_digest,
    receipt_ref public.cfa_digest,
    fact_revision bigint NOT NULL,
    fact_kind character varying(24) DEFAULT 'POLICY'::character varying NOT NULL,
    execution_revision bigint,
    expected_execution_revision bigint,
    release_ref public.cfa_digest,
    execution_ref public.cfa_digest,
    subject_ref public.cfa_digest,
    CONSTRAINT cfa_management_fact_facets CHECK ((((((fact_kind)::text = 'POLICY'::text) AND (revision IS NOT NULL) AND (policy_ref IS NOT NULL) AND (execution_revision IS NULL) AND (expected_execution_revision IS NULL) AND (release_ref IS NULL) AND (execution_ref IS NULL) AND (subject_ref IS NULL) AND ((((origin)::text = 'BOOTSTRAP'::text) AND (revision = 1) AND (fact_revision = 1) AND (actor_issuer IS NULL) AND (actor_subject IS NULL) AND (actor_kind IS NULL) AND (command_key IS NULL) AND (command_id IS NULL) AND (expected_revision IS NULL) AND (intent_ref IS NULL) AND (receipt_ref IS NULL)) OR (((origin)::text = 'COMMAND'::text) AND (revision >= 2) AND (actor_issuer IS NOT NULL) AND (actor_subject IS NOT NULL) AND (actor_kind IS NOT NULL) AND (command_key IS NOT NULL) AND (command_id IS NOT NULL) AND (expected_revision = (revision - 1)) AND (intent_ref IS NOT NULL) AND (receipt_ref IS NOT NULL)))) OR (((fact_kind)::text = 'EXECUTION_REVOKE'::text) AND (revision IS NULL) AND (policy_ref IS NULL) AND (expected_revision IS NULL) AND ((origin)::text = 'COMMAND'::text) AND (execution_revision >= 1) AND (expected_execution_revision = (execution_revision - 1)) AND (release_ref IS NOT NULL) AND (execution_ref IS NOT NULL) AND (subject_ref IS NOT NULL) AND (actor_issuer IS NOT NULL) AND (actor_subject IS NOT NULL) AND (actor_kind IS NOT NULL) AND (command_key IS NOT NULL) AND (command_id IS NOT NULL) AND (intent_ref IS NOT NULL) AND (receipt_ref IS NOT NULL))) IS TRUE)),
    CONSTRAINT cfa_management_fact_order CHECK ((fact_revision >= 1)),
    CONSTRAINT cfa_release_admission_policy_fact_actor_kind_check CHECK ((actor_kind IN ('HUMAN', 'SERVICE'))),
    CONSTRAINT cfa_release_admission_policy_fact_origin_check CHECK ((origin IN ('BOOTSTRAP', 'COMMAND'))),
    CONSTRAINT cfa_release_admission_policy_fact_revision_check CHECK ((revision >= 1))
);

-- TABLE: cfa_release_admission_policy_head
CREATE TABLE public.cfa_release_admission_policy_head (
    scope_id character varying(160) NOT NULL,
    revision bigint NOT NULL,
    policy_ref public.cfa_digest NOT NULL,
    fact_revision bigint DEFAULT 1 NOT NULL,
    execution_revision bigint DEFAULT 0 NOT NULL,
    execution_ref public.cfa_digest,
    management_schema integer DEFAULT 2 NOT NULL,
    CONSTRAINT cfa_execution_head_state CHECK (((execution_revision = 0) = (execution_ref IS NULL))),
    CONSTRAINT cfa_management_facet_order CHECK ((fact_revision = (revision + execution_revision))),
    CONSTRAINT cfa_release_admission_policy_head_execution_revision_check CHECK ((execution_revision >= 0)),
    CONSTRAINT cfa_release_admission_policy_head_management_schema_check CHECK ((management_schema = 2)),
    CONSTRAINT cfa_release_admission_policy_head_revision_check CHECK ((revision >= 1))
);

-- TABLE: cfa_session_effect_item
CREATE TABLE public.cfa_session_effect_item (
    snapshot_ref public.cfa_opaque NOT NULL,
    ordinal bigint NOT NULL,
    operation_id public.cfa_opaque NOT NULL,
    revision bigint NOT NULL,
    item_bytes bytea NOT NULL,
    item_digest public.cfa_digest NOT NULL,
    CONSTRAINT cfa_session_effect_item_item_bytes_check CHECK (((octet_length(item_bytes) >= 1) AND (octet_length(item_bytes) <= 4096))),
    CONSTRAINT cfa_session_effect_item_ordinal_check CHECK ((ordinal >= 0)),
    CONSTRAINT cfa_session_effect_item_revision_check CHECK ((revision > 0))
);

-- TABLE: cfa_session_effect_material
CREATE TABLE public.cfa_session_effect_material (
    scope_ref public.cfa_opaque NOT NULL,
    digest character varying(64) NOT NULL,
    scope_id character varying(160) NOT NULL,
    session_id character varying(160) NOT NULL,
    turn_id public.cfa_opaque NOT NULL,
    operation_id public.cfa_opaque NOT NULL,
    revision bigint NOT NULL,
    CONSTRAINT cfa_session_effect_material_revision_check CHECK ((revision > 0))
);

-- TABLE: cfa_session_output_item
CREATE TABLE public.cfa_session_output_item (
    snapshot_ref public.cfa_opaque NOT NULL,
    ordinal bigint NOT NULL,
    output_id public.cfa_opaque NOT NULL,
    kind character varying(16) NOT NULL,
    scope_ref public.cfa_opaque NOT NULL,
    content_digest character varying(64) NOT NULL,
    byte_length bigint NOT NULL,
    media_type character varying(160) NOT NULL,
    source_position bigint NOT NULL,
    source_digest public.cfa_digest NOT NULL,
    CONSTRAINT cfa_session_output_item_byte_length_check CHECK ((byte_length > 0)),
    CONSTRAINT cfa_session_output_item_kind_check CHECK ((kind IN ('MESSAGE', 'TOOL_RESULT', 'ARTIFACT'))),
    CONSTRAINT cfa_session_output_item_ordinal_check CHECK ((ordinal >= 0))
);

-- TABLE: cfa_session_output_snapshot
CREATE TABLE public.cfa_session_output_snapshot (
    snapshot_ref public.cfa_opaque NOT NULL,
    scope_ref public.cfa_opaque NOT NULL,
    scope_id character varying(160) NOT NULL,
    session_id character varying(160) NOT NULL,
    turn_id public.cfa_opaque NOT NULL,
    owner_binding_ref public.cfa_digest NOT NULL,
    revision bigint NOT NULL,
    view_ref public.cfa_opaque NOT NULL,
    collection_kind character varying(8) NOT NULL,
    observed_at timestamp(6) with time zone NOT NULL,
    expires_at timestamp(6) with time zone NOT NULL,
    total_count bigint NOT NULL,
    parent_snapshot_ref public.cfa_opaque,
    effect_projection_version integer DEFAULT 0 NOT NULL,
    known_applied bigint DEFAULT 0 NOT NULL,
    known_not_applied bigint DEFAULT 0 NOT NULL,
    unknown_count bigint DEFAULT 0 NOT NULL,
    pending_count bigint DEFAULT 0 NOT NULL,
    CONSTRAINT cfa_session_output_snapshot_check CHECK ((expires_at > observed_at)),
    CONSTRAINT cfa_session_output_snapshot_check1 CHECK (((effect_projection_version = 0) OR (((collection_kind)::text = 'EFFECTS'::text) AND (total_count = (((known_applied + known_not_applied) + unknown_count) + pending_count))))),
    CONSTRAINT cfa_session_output_snapshot_collection_kind_check CHECK ((collection_kind IN ('OUTPUTS', 'EFFECTS'))),
    CONSTRAINT cfa_session_output_snapshot_effect_projection_version_check CHECK ((effect_projection_version = ANY (ARRAY[0, 1]))),
    CONSTRAINT cfa_session_output_snapshot_known_applied_check CHECK ((known_applied >= 0)),
    CONSTRAINT cfa_session_output_snapshot_known_not_applied_check CHECK ((known_not_applied >= 0)),
    CONSTRAINT cfa_session_output_snapshot_pending_count_check CHECK ((pending_count >= 0)),
    CONSTRAINT cfa_session_output_snapshot_unknown_count_check CHECK ((unknown_count >= 0))
);

-- TABLE: cfa_session_public_material
CREATE TABLE public.cfa_session_public_material (
    scope_ref public.cfa_opaque NOT NULL,
    owner_binding_ref public.cfa_digest NOT NULL,
    tenant character varying(160) NOT NULL,
    digest character varying(64) NOT NULL,
    schema_id character varying(160) NOT NULL
);

-- TABLE: cfa_session_view_page
CREATE TABLE public.cfa_session_view_page (
    page_ref public.cfa_opaque NOT NULL,
    snapshot_ref public.cfa_opaque NOT NULL,
    collection character varying(16) NOT NULL,
    page_bytes bytea NOT NULL,
    page_digest public.cfa_digest NOT NULL,
    CONSTRAINT cfa_session_view_page_collection_check CHECK ((collection IN ('commands', 'turns', 'interactions'))),
    CONSTRAINT cfa_session_view_page_page_bytes_check CHECK (((octet_length(page_bytes) >= 1) AND (octet_length(page_bytes) <= 4194304)))
);

-- TABLE: cfa_session_view_snapshot
CREATE TABLE public.cfa_session_view_snapshot (
    snapshot_ref public.cfa_opaque NOT NULL,
    scope_id character varying(160) NOT NULL,
    session_id character varying(160) NOT NULL,
    scope_ref public.cfa_opaque NOT NULL,
    owner_binding_ref public.cfa_digest NOT NULL,
    revision bigint NOT NULL,
    view_ref public.cfa_opaque NOT NULL,
    observed_at timestamp(6) with time zone NOT NULL,
    snapshot_expires_at timestamp(6) with time zone NOT NULL,
    cursor_expires_at timestamp(6) with time zone NOT NULL,
    tail_sequence bigint NOT NULL,
    cursor_key bytea NOT NULL,
    manifest_bytes bytea,
    manifest_digest public.cfa_digest,
    expected_page_count bigint,
    expected_collection_count bigint,
    CONSTRAINT cfa_session_view_snapshot_check CHECK (((snapshot_expires_at > observed_at) AND (cursor_expires_at > observed_at))),
    CONSTRAINT cfa_session_view_snapshot_check1 CHECK (((manifest_bytes IS NULL) = (manifest_digest IS NULL))),
    CONSTRAINT cfa_session_view_snapshot_check2 CHECK (((expected_page_count IS NULL) = (expected_collection_count IS NULL))),
    CONSTRAINT cfa_session_view_snapshot_cursor_key_check CHECK ((octet_length(cursor_key) = 32)),
    CONSTRAINT cfa_session_view_snapshot_expected_collection_count_check CHECK ((expected_collection_count >= 0)),
    CONSTRAINT cfa_session_view_snapshot_expected_page_count_check CHECK ((expected_page_count >= 3)),
    CONSTRAINT cfa_session_view_snapshot_manifest_bytes_check CHECK (((manifest_bytes IS NULL) OR ((octet_length(manifest_bytes) >= 1) AND (octet_length(manifest_bytes) <= 4194304)))),
    CONSTRAINT cfa_session_view_snapshot_revision_check CHECK ((revision >= 0)),
    CONSTRAINT cfa_session_view_snapshot_tail_sequence_check CHECK ((tail_sequence >= 0))
);

ALTER TABLE public."cfa_durable_admission" ADD COLUMN "turn_id" cfa_opaque COLLATE pg_catalog."C" NOT NULL;
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "submit_command_id" cfa_opaque COLLATE pg_catalog."C" NOT NULL;
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "release_ref" cfa_digest COLLATE pg_catalog."C" NOT NULL;
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "input_digest" cfa_digest COLLATE pg_catalog."C" NOT NULL;
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "bound_at" timestamp(6) with time zone NOT NULL;
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "bound_revision" bigint NOT NULL;
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "history_head" bigint NOT NULL;
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "release_barrier_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "source_retention_state" character varying(16) DEFAULT 'HELD'::character varying NOT NULL;
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "source_release_basis_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "source_release_permitted_at" timestamp(6) with time zone;
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "configuration_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "publication_seq" bigint;
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "publication_history_head" bigint;
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "publication_frame_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "publication_barrier_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "publication_released_at" timestamp with time zone;
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "publication_revision" bigint;
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "context_origin_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "context_deadline" timestamp(6) with time zone;
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "child_origin_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_admission" ADD COLUMN "child_deadline" timestamp(6) with time zone;
ALTER TABLE public."cfa_durable_application_domain" ADD COLUMN "transaction_domain_ref" cfa_opaque COLLATE pg_catalog."C" NOT NULL;
ALTER TABLE public."cfa_durable_application_domain" ADD COLUMN "schema_contract" character varying(64) NOT NULL;
ALTER TABLE public."cfa_durable_application_domain" ADD COLUMN "deployment_qualification_ref" cfa_digest COLLATE pg_catalog."C" NOT NULL;
ALTER TABLE public."cfa_durable_application_domain" ADD COLUMN "content_tenant" character varying(160) NOT NULL;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "scope_id" character varying(160);
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "session_id" character varying(160);
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "turn_id" cfa_opaque COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "command_scope_ref" cfa_opaque COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "interaction_id" cfa_opaque COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "binding_run_id" uuid;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "interaction_kind" character varying(16);
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "source_occurrence_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "source_wait_id" uuid;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "source_element_id" character varying(128);
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "source_occurrence_sequence" bigint;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "request_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "prepared_call_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "prepared_call_view_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "interaction_ordinal" bigint;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "request_revision" bigint;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "source_visibility_revision" bigint;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "interaction_state" character varying(16);
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "decided_response_command_id" cfa_opaque COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "decision_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "response_adoption_observed_at" timestamp(6) with time zone;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "adoption_evidence_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "native_adoption_evidence_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "approval_fact_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "closed_at" timestamp(6) with time zone;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "close_basis" character varying(40);
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "close_evidence_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "revision" bigint;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "context_scope_id" character varying(160);
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "context_session_id" character varying(160);
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "context_turn_id" cfa_opaque COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "context_run_id" uuid;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "context_wait_id" uuid;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "context_occurrence_sequence" bigint;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "context_frame_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "context_request_id" character varying(160);
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "context_deadline" timestamp(6) with time zone;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "context_wake_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "context_wake_result_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "context_wake_observed_at" timestamp with time zone;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "context_wake_resolution" character varying(16);
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "context_terminal_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "child_scope_id" character varying(160);
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "child_session_id" character varying(160);
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "child_turn_id" cfa_opaque COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "child_run_id" uuid;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "child_wait_kind" character varying(16);
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "child_wait_id" uuid;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "child_occurrence_sequence" bigint;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "child_frame_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "child_wait_request_id" character varying(160);
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "child_tool_effect_id" character varying(160);
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "child_request_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "child_deadline" timestamp(6) with time zone;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "child_wake_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "child_wake_result_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "child_wake_observed_at" timestamp with time zone;
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "child_wake_resolution" character varying(16);
ALTER TABLE public."cfa_durable_inbox" ADD COLUMN "child_terminal_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_receipt" ADD COLUMN "adoption_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "command_scope_ref" cfa_opaque COLLATE pg_catalog."C" NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "identity_kind" character varying(8) DEFAULT 'SESSION'::character varying NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "parent_scope_ref" cfa_opaque COLLATE pg_catalog."C" NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "create_command_id" cfa_opaque COLLATE pg_catalog."C" NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "owner_binding_ref" cfa_digest COLLATE pg_catalog."C" NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "release_ref" cfa_digest COLLATE pg_catalog."C" NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "definition_digest" cfa_digest COLLATE pg_catalog."C" NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "profile_ref" cfa_digest COLLATE pg_catalog."C" NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "created_at" timestamp(6) with time zone NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "revision" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "visibility_revision" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "lifecycle" character varying(24) DEFAULT 'OPEN'::character varying NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "close_command_id" cfa_opaque COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "seal_command_id" cfa_opaque COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "closed_at" timestamp(6) with time zone;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "sealed_at" timestamp(6) with time zone;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "accepted_turn_count" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "extra_cancel_count" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "accepted_command_count" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "retained_input_bytes" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "max_input_bytes_per_command" bigint NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "max_retained_input_bytes" bigint NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "max_accepted_turns" bigint NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "max_queued_turns" bigint NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "max_extra_cancel_commands" bigint NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "max_interactions_per_turn" bigint NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "max_logical_commands" bigint NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "receipt_after_seal_seconds" bigint NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "stable_event_after_seal_seconds" bigint NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "receipt_coverage" character varying(8) DEFAULT 'FULL'::character varying NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "receipt_coverage_ended_at" timestamp(6) with time zone;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "coverage_end_basis_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "session_binding_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "execution_registration_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "execution_requirement_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "creation_policy_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "observation_key" bytea;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "initial_configuration_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "configuration_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "configuration_revision" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "max_session_updates" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "accepted_update_count" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "max_session_pause_causes" integer DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "accepted_pause_count" integer DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "context_revision" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "context_preparation_count" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "context_pending_count" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "context_retained_bytes" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "max_context_preparations" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "max_context_pending" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "max_context_retained_bytes" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "max_memory_contributions" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "max_memory_revocations" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "max_child_sessions" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "max_child_goals" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "child_session_count" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_session_head" ADD COLUMN "child_goal_count" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_submission" ALTER COLUMN "queue_sequence" DROP DEFAULT;
ALTER TABLE public."cfa_durable_submission" ALTER COLUMN "expires_at" DROP NOT NULL;
ALTER TABLE public."cfa_durable_submission" ALTER COLUMN "execution_deadline" DROP NOT NULL;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "discovery_sequence" bigint DEFAULT nextval('cfa_durable_submission_discovery_sequence_seq'::regclass) NOT NULL;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "turn_id" cfa_opaque COLLATE pg_catalog."C" NOT NULL;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "submit_command_id" cfa_opaque COLLATE pg_catalog."C" NOT NULL;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "input_byte_length" bigint NOT NULL;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "release_ref" cfa_digest COLLATE pg_catalog."C" NOT NULL;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "input_schema" character varying(64) NOT NULL;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "input_bytes" bytea NOT NULL;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "input_digest" cfa_digest COLLATE pg_catalog."C" NOT NULL;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "history_policy" character varying(32) NOT NULL;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "bound_at" timestamp(6) with time zone;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "bound_revision" bigint;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "input_position" bigint;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "first_cancel_command_id" cfa_opaque COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "interaction_created_count" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "terminal_barrier_at" timestamp(6) with time zone;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "barrier_evidence_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "outcome_schema" character varying(64);
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "outcome_bytes" bytea;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "outcome_digest" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "revision" bigint NOT NULL;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "configuration_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "pause_revision" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "publication_seq" bigint;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "publication_history_head" bigint;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "publication_frame_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "publication_barrier_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "publication_released_at" timestamp with time zone;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "publication_revision" bigint;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "child_work_revision" bigint DEFAULT 0 NOT NULL;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "child_admission_closed" boolean DEFAULT false NOT NULL;
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "child_success_result_ref" cfa_digest COLLATE pg_catalog."C";
ALTER TABLE public."cfa_durable_submission" ADD COLUMN "child_terminal_result_ref" cfa_digest COLLATE pg_catalog."C";

-- FUNCTION: cfa_admission_execution_requirement()
CREATE FUNCTION public.cfa_admission_execution_requirement() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE expected cfa_digest; actual text;
BEGIN
 SELECT execution_requirement_ref INTO expected FROM cfa_durable_session_head
  WHERE scope_id=NEW.scope_id AND session_id=NEW.session_id;
 IF expected IS NOT NULL THEN
  SELECT execution_requirement_ref INTO actual FROM cf_durable_run WHERE run_id=NEW.run_id;
  IF actual IS DISTINCT FROM expected THEN
   RAISE EXCEPTION 'Native admission must retain the original Session execution requirement';
  END IF;
 END IF;
 RETURN NULL;
END $$;

-- FUNCTION: cfa_adopted_result_immutable()
CREATE FUNCTION public.cfa_adopted_result_immutable() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path TO 'pg_catalog'
    AS $$ BEGIN
 IF OLD.adoption_ref IS NOT NULL OR (TG_OP='UPDATE' AND NEW.adoption_ref IS NOT NULL)
 THEN RAISE EXCEPTION 'Original adopted result cannot be changed'; END IF;
 IF TG_OP='DELETE' THEN RETURN OLD; END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_child_cancellation_guard()
CREATE FUNCTION public.cfa_child_cancellation_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
 IF (OLD.cancel_evidence_ref IS NOT NULL
  AND ROW(NEW.cancel_cause_command_id,NEW.cancel_command_id,NEW.cancel_evidence_ref,NEW.cancel_requested_at)
   IS DISTINCT FROM ROW(OLD.cancel_cause_command_id,OLD.cancel_command_id,OLD.cancel_evidence_ref,OLD.cancel_requested_at))
 OR (OLD.closure_ref IS NOT NULL
  AND ROW(NEW.closure_ref,NEW.failure_code) IS DISTINCT FROM ROW(OLD.closure_ref,OLD.failure_code))
 THEN RAISE EXCEPTION 'Original Child cancellation or closure cannot change';END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_child_cancellation_pair()
CREATE FUNCTION public.cfa_child_cancellation_pair() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE parent cfa_durable_submission;cause cfa_durable_command;
 child_submit cfa_durable_command;child_cancel cfa_durable_command;child_turn cfa_durable_submission;
BEGIN
 IF TG_OP='UPDATE' THEN
  IF ROW(NEW.cancel_cause_command_id,NEW.cancel_command_id,NEW.cancel_evidence_ref,NEW.cancel_requested_at,NEW.closure_ref)
   IS NOT DISTINCT FROM ROW(OLD.cancel_cause_command_id,OLD.cancel_command_id,OLD.cancel_evidence_ref,OLD.cancel_requested_at,OLD.closure_ref)
  THEN RETURN NULL;END IF;
 END IF;
 IF NEW.closure_ref IS NULL AND NEW.cancel_evidence_ref IS NULL THEN RETURN NULL;END IF;
 SELECT * INTO STRICT parent FROM cfa_durable_submission
  WHERE scope_id=NEW.scope_id AND session_id=NEW.session_id AND turn_id=NEW.parent_turn_id;
 IF NEW.closure_ref IS NOT NULL THEN
  IF NEW.failure_code='PARENT_CANCELLED_BEFORE_DISPATCH' AND parent.first_cancel_command_id IS NULL
  THEN RAISE EXCEPTION 'Child closure lacks its original parent cancellation';END IF;
  IF NEW.failure_code='DEADLINE_BEFORE_DISPATCH' AND NEW.deadline>clock_timestamp()
  THEN RAISE EXCEPTION 'Child deadline closure precedes its original deadline';END IF;
  RETURN NULL;
 END IF;
 IF NEW.cancel_cause_command_id IS DISTINCT FROM parent.first_cancel_command_id
 THEN RAISE EXCEPTION 'Child cancellation differs from original parent first cancellation';END IF;
 SELECT * INTO STRICT cause FROM cfa_durable_command WHERE command_id=NEW.cancel_cause_command_id;
 IF cause.kind<>'CANCEL_TURN' OR cause.scope_id<>NEW.scope_id OR cause.owner_session_id<>NEW.session_id
  OR cause.target_turn_id<>NEW.parent_turn_id OR cause.accepted_at>NEW.cancel_requested_at
 THEN RAISE EXCEPTION 'Child cancellation lacks its exact parent cancellation command';END IF;
 SELECT * INTO STRICT child_submit FROM cfa_durable_command WHERE command_id=NEW.child_submit_command_id;
 IF child_submit.kind<>'SUBMIT' OR child_submit.scope_id<>NEW.scope_id
 THEN RAISE EXCEPTION 'Child cancellation lacks its original child submission';END IF;
 SELECT * INTO STRICT child_turn FROM cfa_durable_submission
  WHERE scope_id=NEW.scope_id AND session_id=child_submit.owner_session_id
   AND turn_id=child_submit.target_turn_id AND submit_command_id=child_submit.command_id;
 IF NEW.cancel_command_id IS NULL THEN
  IF child_turn.state<>'TERMINAL' OR child_turn.barrier_evidence_ref IS NULL OR child_turn.terminal_barrier_at IS NULL
   OR child_turn.terminal_barrier_at>NEW.cancel_requested_at
  THEN RAISE EXCEPTION 'Child cancellation without a command requires original terminal evidence';END IF;
 ELSE
  SELECT * INTO STRICT child_cancel FROM cfa_durable_command WHERE command_id=NEW.cancel_command_id;
  IF child_cancel.kind<>'CANCEL_TURN' OR child_cancel.scope_id<>NEW.scope_id
   OR child_cancel.scope_ref<>child_submit.scope_ref
   OR child_cancel.owner_session_id<>child_submit.owner_session_id
   OR child_cancel.target_turn_id<>child_submit.target_turn_id
   OR child_cancel.command_key<>('child-cancel-'||NEW.work_command_id)
   OR child_cancel.accepted_at>NEW.cancel_requested_at
  THEN RAISE EXCEPTION 'Child cancellation does not name its exact original target and fixed key';END IF;
 END IF;
 RETURN NULL;
END $$;

-- FUNCTION: cfa_child_command_projection()
CREATE FUNCTION public.cfa_child_command_projection() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF NEW.kind='SUBMIT_CHILD' AND NOT EXISTS(SELECT 1 FROM cfa_durable_child_work WHERE scope_id=NEW.scope_id AND work_command_id=NEW.command_id)
 THEN RAISE EXCEPTION 'Child command requires original work projection';END IF;RETURN NULL;END $$;

-- FUNCTION: cfa_child_head_guard()
CREATE FUNCTION public.cfa_child_head_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF ROW(NEW.max_child_sessions,NEW.max_child_goals) IS DISTINCT FROM ROW(OLD.max_child_sessions,OLD.max_child_goals)
 OR NEW.child_session_count<OLD.child_session_count OR NEW.child_goal_count<OLD.child_goal_count
 THEN RAISE EXCEPTION 'Child lifetime allowances and accepted counts are immutable or monotone';END IF;
 RETURN NEW;END $$;

-- FUNCTION: cfa_child_inbox_guard()
CREATE FUNCTION public.cfa_child_inbox_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF OLD.child_frame_ref IS NOT NULL AND (
   ROW(NEW.tenant,NEW.event_id,NEW.run_id,NEW.event_type,NEW.payload_digest,NEW.encrypted_payload,
       NEW.child_scope_id,NEW.child_session_id,NEW.child_turn_id,NEW.child_run_id,NEW.child_wait_id,
       NEW.child_occurrence_sequence,NEW.child_wait_request_id,NEW.child_frame_ref,NEW.child_deadline,NEW.child_wait_kind,NEW.child_tool_effect_id,NEW.child_request_ref)
   IS DISTINCT FROM ROW(OLD.tenant,OLD.event_id,OLD.run_id,OLD.event_type,OLD.payload_digest,OLD.encrypted_payload,
       OLD.child_scope_id,OLD.child_session_id,OLD.child_turn_id,OLD.child_run_id,OLD.child_wait_id,
       OLD.child_occurrence_sequence,OLD.child_wait_request_id,OLD.child_frame_ref,OLD.child_deadline,OLD.child_wait_kind,OLD.child_tool_effect_id,OLD.child_request_ref)
   OR (OLD.child_wake_ref IS NOT NULL AND ROW(NEW.child_wake_ref,NEW.child_wake_result_ref)
       IS DISTINCT FROM ROW(OLD.child_wake_ref,OLD.child_wake_result_ref))
   OR (OLD.resolved AND ROW(NEW.resolved,NEW.child_wake_observed_at,NEW.child_wake_resolution,NEW.child_terminal_ref)
       IS DISTINCT FROM ROW(OLD.resolved,OLD.child_wake_observed_at,OLD.child_wake_resolution,OLD.child_terminal_ref)))
 THEN RAISE EXCEPTION 'Child original Wait, wake and observed closure are immutable'; END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_child_inbox_pair()
CREATE FUNCTION public.cfa_child_inbox_pair() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ DECLARE a record; i record; BEGIN
 SELECT * INTO i FROM cfa_durable_inbox WHERE tenant=NEW.tenant AND event_id=NEW.event_id;
 IF i.child_frame_ref IS NULL THEN RETURN NULL; END IF;
 SELECT * INTO a FROM cfa_durable_admission WHERE scope_id=i.child_scope_id AND run_id=i.child_run_id;
 IF a.child_origin_ref IS NULL OR ROW(a.session_id,a.turn_id)
   IS DISTINCT FROM ROW(i.child_session_id,i.child_turn_id)
   OR i.child_deadline>a.child_deadline OR(i.child_wait_kind='CONTROLLER' AND i.child_deadline<>a.child_deadline)
   OR (i.child_terminal_ref IS NOT NULL AND (a.released_at IS NULL OR a.release_barrier_ref IS DISTINCT FROM i.child_terminal_ref))
 THEN RAISE EXCEPTION 'Child Inbox must retain its original admission and closure'; END IF;
 RETURN NULL;
END $$;

-- FUNCTION: cfa_child_origin_guard()
CREATE FUNCTION public.cfa_child_origin_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF OLD.child_origin_ref IS NOT NULL AND ROW(NEW.child_origin_ref,NEW.child_deadline) IS DISTINCT FROM ROW(OLD.child_origin_ref,OLD.child_deadline)
 THEN RAISE EXCEPTION 'Original Child controller cannot change';END IF;
 IF OLD.child_origin_ref IS NULL AND NEW.child_origin_ref IS NOT NULL AND OLD.publication_released_at IS NOT NULL
 THEN RAISE EXCEPTION 'Released admission cannot bind a Child controller';END IF;RETURN NEW;END $$;

-- FUNCTION: cfa_child_original_pair()
CREATE FUNCTION public.cfa_child_original_pair() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE original cfa_durable_command;body jsonb;h cfa_durable_session_head;goals bigint;links bigint;
BEGIN
 SELECT * INTO STRICT original FROM cfa_durable_command WHERE command_id=NEW.work_command_id;
 body=convert_from(original.receipt_bytes,'UTF8')::jsonb;
 IF original.kind<>'SUBMIT_CHILD' OR original.scope_id<>NEW.scope_id OR original.owner_session_id<>NEW.session_id
 OR original.target_turn_id<>NEW.parent_turn_id OR original.admitted_revision<>NEW.admitted_revision
 OR (body#>>'{result,goalRevision}')::bigint<>NEW.goal_revision
 OR body#>>'{result,linkCommand,commandId}'<>NEW.link_command_id
 THEN RAISE EXCEPTION 'Child work lacks its original same-transaction command';END IF;
 SELECT * INTO STRICT h FROM cfa_durable_session_head WHERE scope_id=NEW.scope_id AND session_id=NEW.session_id;
 SELECT count(*) INTO goals FROM cfa_durable_child_work WHERE scope_id=NEW.scope_id AND session_id=NEW.session_id;
 SELECT count(*) INTO links FROM cfa_durable_child_link WHERE scope_id=NEW.scope_id AND session_id=NEW.session_id;
 IF goals<>h.child_goal_count OR links<>h.child_session_count THEN RAISE EXCEPTION 'Child accepted counts do not match original work';END IF;
 RETURN NULL;END $$;

-- FUNCTION: cfa_child_projection_guard()
CREATE FUNCTION public.cfa_child_projection_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF TG_OP='DELETE' THEN RAISE EXCEPTION 'Child identities cannot be deleted';END IF;
 IF TG_TABLE_NAME='cfa_durable_child_link' THEN
  IF ROW(NEW.scope_id,NEW.session_id,NEW.link_command_id,NEW.target_id,NEW.target_binding_ref,NEW.target_parent_scope,NEW.create_key,NEW.configuration_key)
   IS DISTINCT FROM ROW(OLD.scope_id,OLD.session_id,OLD.link_command_id,OLD.target_id,OLD.target_binding_ref,OLD.target_parent_scope,OLD.create_key,OLD.configuration_key)
   OR NEW.latest_goal_revision<OLD.latest_goal_revision OR NEW.latest_goal_revision>OLD.latest_goal_revision+1
   OR (OLD.creation_command_id IS NOT NULL AND ROW(NEW.child_session_id,NEW.child_command_scope,NEW.creation_command_id,NEW.configuration_command_id,NEW.configuration_ref,NEW.configuration_revision)
    IS DISTINCT FROM ROW(OLD.child_session_id,OLD.child_command_scope,OLD.creation_command_id,OLD.configuration_command_id,OLD.configuration_ref,OLD.configuration_revision))
  THEN RAISE EXCEPTION 'Child original relationship changed';END IF;
 ELSE
  IF ROW(NEW.scope_id,NEW.session_id,NEW.work_command_id,NEW.parent_turn_id,NEW.link_command_id,NEW.goal_revision,NEW.request_ref,NEW.submit_key,NEW.deadline,NEW.admitted_revision)
   IS DISTINCT FROM ROW(OLD.scope_id,OLD.session_id,OLD.work_command_id,OLD.parent_turn_id,OLD.link_command_id,OLD.goal_revision,OLD.request_ref,OLD.submit_key,OLD.deadline,OLD.admitted_revision)
   OR (OLD.dispatch_evidence_ref IS NOT NULL AND ROW(NEW.child_submit_command_id,NEW.dispatch_effect_id,NEW.dispatch_evidence_ref,NEW.dispatched_at)
    IS DISTINCT FROM ROW(OLD.child_submit_command_id,OLD.dispatch_effect_id,OLD.dispatch_evidence_ref,OLD.dispatched_at))
   OR (OLD.state<>'ACCEPTED' AND NEW.state='ACCEPTED') OR (OLD.state='CLOSED' AND NEW.state<>'CLOSED')
   OR (OLD.delivery_ref IS NOT NULL AND ROW(NEW.delivery_ref,NEW.delivery_effect_id) IS DISTINCT FROM ROW(OLD.delivery_ref,OLD.delivery_effect_id))
   OR (OLD.settlement_ref IS NOT NULL AND NEW.settlement_ref IS DISTINCT FROM OLD.settlement_ref)
   OR (OLD.adoption_ref IS NOT NULL AND NEW.adoption_ref IS DISTINCT FROM OLD.adoption_ref)
  THEN RAISE EXCEPTION 'Child original work changed';END IF;
 END IF;RETURN NEW;END $$;

-- FUNCTION: cfa_child_terminal_selection_guard()
CREATE FUNCTION public.cfa_child_terminal_selection_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF OLD.child_terminal_result_ref IS NOT NULL AND NEW.child_terminal_result_ref IS DISTINCT FROM OLD.child_terminal_result_ref
 THEN RAISE EXCEPTION 'Original Child terminal selection cannot change';END IF;RETURN NEW;END $$;

-- FUNCTION: cfa_child_turn_guard()
CREATE FUNCTION public.cfa_child_turn_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF NEW.child_work_revision<OLD.child_work_revision OR (OLD.child_admission_closed AND NOT NEW.child_admission_closed)
 OR (OLD.child_success_result_ref IS NOT NULL AND NEW.child_success_result_ref IS DISTINCT FROM OLD.child_success_result_ref)
 THEN RAISE EXCEPTION 'Child admission and original successful selection cannot reopen';END IF;RETURN NEW;END $$;

-- FUNCTION: cfa_context_adoption_immutable()
CREATE FUNCTION public.cfa_context_adoption_immutable() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 RAISE EXCEPTION 'Original Context adoption is immutable';
END $$;

-- FUNCTION: cfa_context_adoption_pair()
CREATE FUNCTION public.cfa_context_adoption_pair() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ DECLARE r record; o record; BEGIN
 SELECT * INTO r FROM cfa_durable_receipt WHERE tenant=NEW.tenant AND run_id=NEW.run_id::text
  AND effect_id=NEW.effect_id AND operation='materialize:result';
 SELECT * INTO o FROM cfa_durable_receipt WHERE tenant=NEW.tenant AND run_id=NEW.run_id::text
  AND effect_id=NEW.effect_id AND operation='materialize';
 IF r.request_digest IS DISTINCT FROM NEW.input_frame_ref OR r.result_digest IS DISTINCT FROM NEW.result_ref
  OR r.adoption_ref IS DISTINCT FROM NEW.proof_ref OR o.request_digest IS DISTINCT FROM NEW.input_frame_ref
  OR o.result_digest IS DISTINCT FROM NEW.observation_ref
 THEN RAISE EXCEPTION 'Context CAS, adoption and original selected result must commit together'; END IF;
 RETURN NULL;
END $$;

-- FUNCTION: cfa_context_adoption_revision()
CREATE FUNCTION public.cfa_context_adoption_revision() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ DECLARE h record; n bigint; last bigint; BEGIN
 SELECT * INTO h FROM cfa_durable_session_head WHERE scope_id=NEW.scope_id AND session_id=NEW.session_id;
 SELECT count(*),coalesce(max(context_revision),0) INTO n,last FROM cfa_durable_context_adoption
  WHERE scope_id=NEW.scope_id AND session_id=NEW.session_id;
 IF h.context_revision IS DISTINCT FROM n OR last IS DISTINCT FROM n
 THEN RAISE EXCEPTION 'Context revision must equal its immutable first Turn adoptions'; END IF;
 RETURN NULL;
END $$;

-- FUNCTION: cfa_context_adoption_window()
CREATE FUNCTION public.cfa_context_adoption_window() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ DECLARE a record; t record; w record; BEGIN
 SELECT * INTO a FROM cfa_durable_admission WHERE scope_id=NEW.scope_id AND run_id=NEW.run_id;
 SELECT * INTO t FROM cfa_durable_submission WHERE scope_id=NEW.scope_id AND run_id=NEW.run_id;
 SELECT * INTO w FROM cfa_durable_context_work WHERE scope_id=NEW.scope_id AND session_id=NEW.session_id AND prepare_command_id=NEW.prepare_command_id;
 IF a.publication_released_at IS NOT NULL OR a.released_at IS NOT NULL OR t.publication_released_at IS NOT NULL
  OR t.state IS DISTINCT FROM 'BOUND' OR t.first_cancel_command_id IS NOT NULL
  OR w.execution IS DISTINCT FROM 'SUCCEEDED' OR w.cancel_command_id IS NOT NULL
  OR w.candidate_ref IS DISTINCT FROM NEW.candidate_ref OR w.candidate_source_manifest_ref IS DISTINCT FROM NEW.source_manifest_ref
  OR w.expected_context_revision+1 IS DISTINCT FROM NEW.context_revision OR NEW.adopted_at>=w.candidate_expires_at
 THEN RAISE EXCEPTION 'Context adoption requires the original open foreground and current candidate'; END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_context_command_guard()
CREATE FUNCTION public.cfa_context_command_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF NEW.target_context_command_id IS DISTINCT FROM OLD.target_context_command_id
 THEN RAISE EXCEPTION 'Context command target is immutable'; END IF; RETURN NEW;
END $$;

-- FUNCTION: cfa_context_counts()
CREATE FUNCTION public.cfa_context_counts() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ DECLARE h record; total bigint; pending bigint; bytes bigint; BEGIN
 SELECT * INTO h FROM cfa_durable_session_head WHERE scope_id=NEW.scope_id AND session_id=NEW.session_id;
 SELECT count(*),count(*) FILTER(WHERE execution IN('QUEUED','RUNNING')),COALESCE(sum(retained_bytes),0)
  INTO total,pending,bytes FROM cfa_durable_context_work WHERE scope_id=NEW.scope_id AND session_id=NEW.session_id;
 IF h.context_preparation_count IS DISTINCT FROM total OR h.context_pending_count IS DISTINCT FROM pending
  OR h.context_retained_bytes IS DISTINCT FROM bytes
 THEN RAISE EXCEPTION 'Context work capacity and original Session must commit together'; END IF;
 RETURN NULL;
END $$;

-- FUNCTION: cfa_context_head_guard()
CREATE FUNCTION public.cfa_context_head_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF ROW(NEW.max_context_preparations,NEW.max_context_pending,NEW.max_context_retained_bytes)
 IS DISTINCT FROM ROW(OLD.max_context_preparations,OLD.max_context_pending,OLD.max_context_retained_bytes)
 OR NEW.context_preparation_count<OLD.context_preparation_count OR NEW.context_retained_bytes<OLD.context_retained_bytes
 OR NEW.context_revision<OLD.context_revision
 THEN RAISE EXCEPTION 'Context bounds and retained facts are monotone'; END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_context_inbox_guard()
CREATE FUNCTION public.cfa_context_inbox_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF OLD.context_frame_ref IS NOT NULL AND (
   ROW(NEW.tenant,NEW.event_id,NEW.run_id,NEW.event_type,NEW.payload_digest,NEW.encrypted_payload,
       NEW.context_scope_id,NEW.context_session_id,NEW.context_turn_id,NEW.context_run_id,NEW.context_wait_id,
       NEW.context_occurrence_sequence,NEW.context_request_id,NEW.context_frame_ref,NEW.context_deadline)
   IS DISTINCT FROM ROW(OLD.tenant,OLD.event_id,OLD.run_id,OLD.event_type,OLD.payload_digest,OLD.encrypted_payload,
       OLD.context_scope_id,OLD.context_session_id,OLD.context_turn_id,OLD.context_run_id,OLD.context_wait_id,
       OLD.context_occurrence_sequence,OLD.context_request_id,OLD.context_frame_ref,OLD.context_deadline)
   OR (OLD.context_wake_ref IS NOT NULL AND ROW(NEW.context_wake_ref,NEW.context_wake_result_ref)
       IS DISTINCT FROM ROW(OLD.context_wake_ref,OLD.context_wake_result_ref))
   OR (OLD.resolved AND ROW(NEW.resolved,NEW.context_wake_observed_at,NEW.context_wake_resolution,NEW.context_terminal_ref)
       IS DISTINCT FROM ROW(OLD.resolved,OLD.context_wake_observed_at,OLD.context_wake_resolution,OLD.context_terminal_ref)))
 THEN RAISE EXCEPTION 'Context original Wait, wake and observed closure are immutable'; END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_context_inbox_pair()
CREATE FUNCTION public.cfa_context_inbox_pair() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ DECLARE a record; i record; BEGIN
 SELECT * INTO i FROM cfa_durable_inbox WHERE tenant=NEW.tenant AND event_id=NEW.event_id;
 IF i.context_frame_ref IS NULL THEN RETURN NULL; END IF;
 SELECT * INTO a FROM cfa_durable_admission WHERE scope_id=i.context_scope_id AND run_id=i.context_run_id;
 IF a.context_origin_ref IS NULL OR ROW(a.session_id,a.turn_id,a.context_deadline)
   IS DISTINCT FROM ROW(i.context_session_id,i.context_turn_id,i.context_deadline)
   OR (i.context_terminal_ref IS NOT NULL AND (a.released_at IS NULL OR a.release_barrier_ref IS DISTINCT FROM i.context_terminal_ref))
 THEN RAISE EXCEPTION 'Context Inbox must retain its original admission and closure'; END IF;
 RETURN NULL;
END $$;

-- FUNCTION: cfa_context_origin_guard()
CREATE FUNCTION public.cfa_context_origin_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF OLD.context_origin_ref IS NOT NULL AND ROW(NEW.context_origin_ref,NEW.context_deadline)
  IS DISTINCT FROM ROW(OLD.context_origin_ref,OLD.context_deadline)
 THEN RAISE EXCEPTION 'Original Context controller is immutable'; END IF;
 IF OLD.context_origin_ref IS NULL AND NEW.context_origin_ref IS NOT NULL AND OLD.publication_released_at IS NOT NULL
 THEN RAISE EXCEPTION 'Cannot add a Context controller after publication'; END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_context_pair()
CREATE FUNCTION public.cfa_context_pair() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ DECLARE w record; command record; a record; h record; BEGIN
 IF TG_TABLE_NAME='cfa_durable_command' THEN
  IF NEW.kind NOT IN('PREPARE_CONTEXT','CANCEL_CONTEXT_WORK') THEN RETURN NULL; END IF;
  SELECT * INTO w FROM cfa_durable_context_work WHERE scope_id=NEW.scope_id AND session_id=NEW.owner_session_id AND prepare_command_id=NEW.target_context_command_id;
  IF NEW.kind='CANCEL_CONTEXT_WORK' AND w.cancel_command_id IS DISTINCT FROM NEW.command_id
  THEN RAISE EXCEPTION 'Cancellation and original work must select each other'; END IF;
 ELSE
  SELECT * INTO w FROM cfa_durable_context_work WHERE scope_id=NEW.scope_id AND session_id=NEW.session_id AND prepare_command_id=NEW.prepare_command_id;
 END IF;
 IF w.prepare_command_id IS NULL THEN RAISE EXCEPTION 'Context work and command must commit together'; END IF;
 SELECT * INTO command FROM cfa_durable_command WHERE command_id=w.prepare_command_id;
 SELECT * INTO a FROM cfa_durable_admission WHERE scope_id=w.scope_id AND run_id=w.origin_run_id;
 SELECT * INTO h FROM cfa_durable_session_head WHERE scope_id=w.scope_id AND session_id=w.session_id;
 IF command.kind IS DISTINCT FROM 'PREPARE_CONTEXT' OR command.target_turn_id IS DISTINCT FROM w.origin_turn_id
  OR command.owner_session_id IS DISTINCT FROM w.session_id OR command.scope_id IS DISTINCT FROM w.scope_id
  OR command.target_context_command_id IS DISTINCT FROM w.prepare_command_id OR command.accepted_at IS DISTINCT FROM w.accepted_at
  OR command.admitted_revision>w.revision OR a.context_origin_ref IS NULL OR w.deadline>a.context_deadline
  OR h.max_context_preparations=0 THEN RAISE EXCEPTION 'Context requires its original command and controller'; END IF;
 IF w.cancel_command_id IS NOT NULL THEN
  SELECT * INTO command FROM cfa_durable_command WHERE command_id=w.cancel_command_id;
  IF command.kind IS DISTINCT FROM 'CANCEL_CONTEXT_WORK' OR command.target_context_command_id IS DISTINCT FROM w.prepare_command_id
   OR command.scope_id IS DISTINCT FROM w.scope_id OR command.owner_session_id IS DISTINCT FROM w.session_id
   OR command.accepted_at IS DISTINCT FROM w.cancelled_at
  THEN RAISE EXCEPTION 'Context cancellation must select its original preparation'; END IF;
 END IF;
 RETURN NULL;
END $$;

-- FUNCTION: cfa_context_prepare_window()
CREATE FUNCTION public.cfa_context_prepare_window() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ DECLARE a record; t record; BEGIN
 SELECT * INTO a FROM cfa_durable_admission WHERE scope_id=NEW.scope_id AND run_id=NEW.origin_run_id;
 SELECT * INTO t FROM cfa_durable_submission WHERE scope_id=NEW.scope_id AND run_id=NEW.origin_run_id;
 IF a.context_origin_ref IS NULL OR a.publication_released_at IS NOT NULL OR t.publication_released_at IS NOT NULL
  OR a.released_at IS NOT NULL OR t.state IS DISTINCT FROM 'BOUND'
 THEN RAISE EXCEPTION 'Original Context preparation window is closed'; END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_context_summary_identity_guard()
CREATE FUNCTION public.cfa_context_summary_identity_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF ROW(NEW.kind,NEW.logical_call_id) IS DISTINCT FROM ROW(OLD.kind,OLD.logical_call_id)
 THEN RAISE EXCEPTION 'Context kind and original logical call are immutable'; END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_context_work_guard()
CREATE FUNCTION public.cfa_context_work_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF ROW(NEW.scope_id,NEW.session_id,NEW.prepare_command_id,NEW.work_id,NEW.origin_turn_id,NEW.origin_run_id,
  NEW.request_ref,NEW.source_manifest_ref,NEW.policy_id,NEW.policy_generation,NEW.deadline,NEW.candidate_expires_at,
  NEW.expected_context_revision,NEW.expected_history_head,NEW.accepted_at)
 IS DISTINCT FROM ROW(OLD.scope_id,OLD.session_id,OLD.prepare_command_id,OLD.work_id,OLD.origin_turn_id,OLD.origin_run_id,
  OLD.request_ref,OLD.source_manifest_ref,OLD.policy_id,OLD.policy_generation,OLD.deadline,OLD.candidate_expires_at,
  OLD.expected_context_revision,OLD.expected_history_head,OLD.accepted_at)
 OR NEW.revision<OLD.revision OR NEW.retained_bytes<OLD.retained_bytes
 OR(OLD.execution IN('SUCCEEDED','FAILED','CANCELLED') AND NEW.execution<>OLD.execution)
 OR(OLD.execution='RUNNING' AND NEW.execution='QUEUED')
 OR(OLD.cancel_command_id IS NOT NULL AND ROW(NEW.cancel_command_id,NEW.cancelled_at) IS DISTINCT FROM ROW(OLD.cancel_command_id,OLD.cancelled_at))
 OR(OLD.load_effect_id IS NOT NULL AND NEW.load_effect_id IS DISTINCT FROM OLD.load_effect_id)
 OR(OLD.read_effect_id IS NOT NULL AND NEW.read_effect_id IS DISTINCT FROM OLD.read_effect_id)
 OR(OLD.observation_ref IS NOT NULL AND ROW(NEW.observation_ref,NEW.record_effect_id,NEW.recorded_at,NEW.candidate_ref,NEW.candidate_source_manifest_ref)
  IS DISTINCT FROM ROW(OLD.observation_ref,OLD.record_effect_id,OLD.recorded_at,OLD.candidate_ref,OLD.candidate_source_manifest_ref))
 THEN RAISE EXCEPTION 'Context original identity and accepted facts are immutable'; END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_control_claim_guard()
CREATE FUNCTION public.cfa_control_claim_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF NEW.accepted_visibility_revision<>OLD.accepted_visibility_revision
 OR(NEW.delivery_seq=OLD.delivery_seq+1 AND
  (OLD.claim_closed OR OLD.application NOT IN('PENDING','UNKNOWN') OR OLD.delivery_seq>=8
   OR NEW.current_claim_owner IS NULL OR NEW.current_claim_owner IS NOT DISTINCT FROM OLD.current_claim_owner
   OR NEW.current_claimed_at IS NULL OR NEW.current_lease_until<NEW.current_claimed_at
   OR(OLD.current_lease_until IS NOT NULL AND NEW.current_claimed_at<OLD.current_lease_until)
   OR(OLD.next_delivery_at IS NOT NULL AND NEW.current_claimed_at<OLD.next_delivery_at)))
 OR(OLD.first_unknown_delivery_no IS NOT NULL AND NEW.first_unknown_delivery_no IS DISTINCT FROM OLD.first_unknown_delivery_no)
 OR(OLD.ack_evidence_ref IS NOT NULL AND ROW(NEW.ack_basis,NEW.ack_delivery_no,NEW.ack_evidence_ref) IS DISTINCT FROM ROW(OLD.ack_basis,OLD.ack_delivery_no,OLD.ack_evidence_ref))
 THEN RAISE EXCEPTION 'Control claims and evidence are immutable continuous facts'; END IF;
 RETURN NEW; END $$;

-- FUNCTION: cfa_durable_admission_guard()
CREATE OR REPLACE FUNCTION public.cfa_durable_admission_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF ROW(NEW.scope_id,NEW.request_id,NEW.run_id,NEW.canonical_intent,NEW.session_id,NEW.input_position,NEW.accepted_at,
 NEW.turn_id,NEW.submit_command_id,NEW.release_ref,NEW.input_digest,NEW.bound_at,NEW.bound_revision,NEW.history_head)
 IS DISTINCT FROM ROW(OLD.scope_id,OLD.request_id,OLD.run_id,OLD.canonical_intent,OLD.session_id,OLD.input_position,OLD.accepted_at,
 OLD.turn_id,OLD.submit_command_id,OLD.release_ref,OLD.input_digest,OLD.bound_at,OLD.bound_revision,OLD.history_head)
 OR NEW.projected_seq<OLD.projected_seq THEN RAISE EXCEPTION 'Admission facts are immutable'; END IF;
 IF OLD.settled_at IS NOT NULL AND ROW(NEW.projected_seq,NEW.settled_final_seq,NEW.terminal_kind,NEW.settled_at)
 IS DISTINCT FROM ROW(OLD.projected_seq,OLD.settled_final_seq,OLD.terminal_kind,OLD.settled_at)
 THEN RAISE EXCEPTION 'Final projection is immutable'; END IF;
 IF OLD.released_at IS NOT NULL AND ROW(NEW.released_at,NEW.release_barrier_ref) IS DISTINCT FROM ROW(OLD.released_at,OLD.release_barrier_ref)
 OR OLD.release_barrier_ref IS NOT NULL AND NEW.release_barrier_ref IS DISTINCT FROM OLD.release_barrier_ref
 THEN RAISE EXCEPTION 'Work barrier release is immutable'; END IF;
 RETURN NEW; END $$;

-- FUNCTION: cfa_execution_registration_immutable()
CREATE FUNCTION public.cfa_execution_registration_immutable() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF NEW.execution_registration_ref IS DISTINCT FROM OLD.execution_registration_ref
    OR NEW.execution_requirement_ref IS DISTINCT FROM OLD.execution_requirement_ref
 THEN RAISE EXCEPTION 'Original execution registration and requirement are immutable'; END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_execution_registration_root()
CREATE FUNCTION public.cfa_execution_registration_root() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF NEW.session_binding_ref IS NOT NULL AND NEW.execution_registration_ref IS NULL THEN
  RAISE EXCEPTION 'New bound Sessions require their original execution registration';
 END IF;
 IF NEW.execution_registration_ref IS NOT NULL THEN
  IF NEW.session_binding_ref IS NULL OR NOT EXISTS (
   SELECT 1 FROM cfa_durable_material_root r JOIN cfa_durable_application_domain d ON d.scope_id=NEW.scope_id
   WHERE r.scope_ref=NEW.command_scope_ref AND r.owner_kind='SESSION' AND r.owner_id=NEW.session_id
    AND r.tenant=d.content_tenant AND r.digest=NEW.execution_registration_ref
    AND r.schema_id='cfa.execution-registration/1')
  OR NOT EXISTS (
   SELECT 1 FROM cfa_durable_material_root r JOIN cfa_durable_application_domain d ON d.scope_id=NEW.scope_id
   WHERE r.scope_ref=NEW.command_scope_ref AND r.owner_kind='SESSION' AND r.owner_id=NEW.session_id
    AND r.tenant=d.content_tenant AND r.digest=NEW.execution_requirement_ref
    AND r.schema_id='cfa.execution-requirement/1')
  THEN RAISE EXCEPTION 'Original execution registration requires its own retained materials'; END IF;
 END IF;
 RETURN NULL;
END $$;

-- FUNCTION: cfa_fork_immutable()
CREATE FUNCTION public.cfa_fork_immutable() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 RAISE EXCEPTION 'Original Fork provenance and retention dependencies are immutable';END $$;

-- FUNCTION: cfa_fork_original_pair()
CREATE FUNCTION public.cfa_fork_original_pair() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE f cfa_durable_session_fork;h cfa_durable_session_head;command cfa_durable_command;fact cfa_durable_session_fact;namespace varchar(160);
BEGIN
 IF TG_TABLE_NAME='cfa_durable_command' THEN
  IF NEW.kind<>'FORK_SESSION' THEN RETURN NULL;END IF;
  SELECT * INTO STRICT f FROM cfa_durable_session_fork WHERE fork_command_id=NEW.command_id;
 ELSE SELECT * INTO STRICT f FROM cfa_durable_session_fork WHERE scope_id=NEW.scope_id AND session_id=NEW.session_id;END IF;
 SELECT * INTO STRICT h FROM cfa_durable_session_head WHERE scope_id=f.scope_id AND session_id=f.session_id;
 SELECT * INTO STRICT command FROM cfa_durable_command WHERE command_id=f.fork_command_id;
 SELECT * INTO STRICT fact FROM cfa_durable_session_fact WHERE scope_id=f.scope_id AND session_id=f.session_id AND position=1;
 IF command.kind<>'FORK_SESSION' OR command.created_session_id<>f.session_id OR command.scope_id<>f.scope_id
  OR h.create_command_id<>command.command_id OR h.parent_scope_ref<>command.scope_ref
  OR fact.origin_kind<>'MUTATION' OR fact.request_id<>command.command_id OR fact.schema_id<>'cfa.pg-fork-source/1'
  OR fact.canonical_intent IS DISTINCT FROM command.intent_bytes OR h.head_position<1
 THEN RAISE EXCEPTION 'Fork must commit its one original command, target and genesis';END IF;
 SELECT content_tenant INTO STRICT namespace FROM cfa_durable_application_domain WHERE scope_id=f.scope_id;
 IF NOT EXISTS(SELECT 1 FROM cfa_durable_material_root WHERE tenant=namespace AND scope_ref=h.command_scope_ref AND owner_kind='SESSION' AND owner_id=f.session_id AND digest=f.manifest_ref AND schema_id='cfa.fork-source/1')
  OR NOT EXISTS(SELECT 1 FROM cfa_durable_fork_source_dependency WHERE scope_id=f.scope_id AND session_id=f.session_id AND source_scope_ref=f.source_scope_ref AND source_session_id=f.source_session_id)
 THEN RAISE EXCEPTION 'Fork must retain its original source closure';END IF;RETURN NULL;
END $$;

-- FUNCTION: cfa_interaction_guard()
CREATE FUNCTION public.cfa_interaction_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF OLD.scope_id IS NOT NULL THEN
  IF ROW(NEW.tenant,NEW.event_id,NEW.run_id,NEW.event_type,NEW.payload_digest,NEW.encrypted_payload,NEW.approval_deadline,
    NEW.scope_id,NEW.session_id,NEW.turn_id,NEW.command_scope_ref,NEW.interaction_id,NEW.binding_run_id,NEW.interaction_kind,
    NEW.source_occurrence_ref,NEW.source_wait_id,NEW.source_element_id,NEW.source_occurrence_sequence,NEW.request_ref,
    NEW.prepared_call_ref,NEW.prepared_call_view_ref,NEW.interaction_ordinal,NEW.request_revision,NEW.source_visibility_revision)
   IS DISTINCT FROM ROW(OLD.tenant,OLD.event_id,OLD.run_id,OLD.event_type,OLD.payload_digest,OLD.encrypted_payload,OLD.approval_deadline,
    OLD.scope_id,OLD.session_id,OLD.turn_id,OLD.command_scope_ref,OLD.interaction_id,OLD.binding_run_id,OLD.interaction_kind,
    OLD.source_occurrence_ref,OLD.source_wait_id,OLD.source_element_id,OLD.source_occurrence_sequence,OLD.request_ref,
    OLD.prepared_call_ref,OLD.prepared_call_view_ref,OLD.interaction_ordinal,OLD.request_revision,OLD.source_visibility_revision)
   OR NEW.revision<OLD.revision OR(OLD.interaction_state='CLOSED' AND NEW.interaction_state<>'CLOSED')
   OR(OLD.interaction_state='RESPONDING' AND NEW.interaction_state='OPEN')
   OR(OLD.decided_response_command_id IS NOT NULL AND ROW(NEW.decided_response_command_id,NEW.decision_ref) IS DISTINCT FROM ROW(OLD.decided_response_command_id,OLD.decision_ref))
   OR(OLD.adoption_evidence_ref IS NOT NULL AND ROW(NEW.adoption_evidence_ref,NEW.response_adoption_observed_at) IS DISTINCT FROM ROW(OLD.adoption_evidence_ref,OLD.response_adoption_observed_at))
   OR(OLD.native_adoption_evidence_ref IS NOT NULL AND NEW.native_adoption_evidence_ref IS DISTINCT FROM OLD.native_adoption_evidence_ref)
   OR(OLD.approval_fact_ref IS NOT NULL AND NEW.approval_fact_ref IS DISTINCT FROM OLD.approval_fact_ref)
   OR(OLD.closed_at IS NOT NULL AND ROW(NEW.closed_at,NEW.close_basis,NEW.close_evidence_ref) IS DISTINCT FROM ROW(OLD.closed_at,OLD.close_basis,OLD.close_evidence_ref)
    AND NOT(OLD.close_basis='TARGET_CLOSED_KNOWLEDGE_UNKNOWN' AND NEW.close_basis='ADOPTED' AND NEW.closed_at=OLD.closed_at AND NEW.adoption_evidence_ref IS NOT NULL))
  THEN RAISE EXCEPTION 'Interaction source, selection and known facts are immutable'; END IF;
 END IF; RETURN NEW; END $$;

-- FUNCTION: cfa_interaction_pair()
CREATE FUNCTION public.cfa_interaction_pair() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ DECLARE i record; c record; t record; BEGIN
 IF TG_TABLE_NAME='cfa_durable_command' THEN
  IF NEW.kind<>'RESPOND' THEN RETURN NULL; END IF;
  SELECT * INTO i FROM cfa_durable_inbox WHERE scope_id=NEW.scope_id AND session_id=NEW.owner_session_id AND turn_id=NEW.target_turn_id AND interaction_id=NEW.target_interaction_id;
 ELSE
  IF NEW.scope_id IS NULL THEN RETURN NULL; END IF;
  SELECT * INTO i FROM cfa_durable_inbox WHERE tenant=NEW.tenant AND event_id=NEW.event_id;
 END IF;
 SELECT * INTO t FROM cfa_durable_submission WHERE scope_id=i.scope_id AND session_id=i.session_id AND turn_id=i.turn_id;
 IF t.run_id IS DISTINCT FROM i.binding_run_id THEN RAISE EXCEPTION 'Interaction must retain its original bound Run'; END IF;
 IF i.decided_response_command_id IS NOT NULL THEN
  SELECT * INTO c FROM cfa_durable_command WHERE command_id=i.decided_response_command_id;
  IF c.kind IS DISTINCT FROM 'RESPOND' OR ROW(c.scope_id,c.owner_session_id,c.target_turn_id,c.target_interaction_id,c.decision_ref,c.delivery_run_id,c.expected_interaction_revision)
   IS DISTINCT FROM ROW(i.scope_id,i.session_id,i.turn_id,i.interaction_id,i.decision_ref,i.binding_run_id,i.request_revision)
  THEN RAISE EXCEPTION 'Response and Interaction must select each other exactly'; END IF;
  IF i.adoption_evidence_ref IS NOT NULL AND(c.application IS DISTINCT FROM 'APPLIED' OR c.ack_basis IS DISTINCT FROM 'INTERACTION_ADOPTED')
  THEN RAISE EXCEPTION 'Adoption must agree with command knowledge'; END IF;
 END IF;
 RETURN NULL; END $$;

-- FUNCTION: cfa_memory_binding_guard()
CREATE FUNCTION public.cfa_memory_binding_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE h cfa_durable_session_head;m cfa_durable_memory_scope;
BEGIN
 SELECT * INTO STRICT h FROM cfa_durable_session_head WHERE scope_id=NEW.scope_id AND session_id=NEW.session_id;
 SELECT * INTO STRICT m FROM cfa_durable_memory_scope WHERE memory_scope_ref=NEW.memory_scope_ref;
 IF h.max_memory_contributions<>128 OR h.max_memory_revocations<>256 OR h.owner_binding_ref<>m.owner_binding_ref
  OR h.scope_id<>m.scope_id THEN RAISE EXCEPTION 'Memory is not bound to the original enabled owner domain';END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_memory_command_requires_projection()
CREATE FUNCTION public.cfa_memory_command_requires_projection() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
 IF NEW.kind IN('CONTRIBUTE_MEMORY','REVOKE_MEMORY_SOURCE') AND NOT EXISTS(
  SELECT 1 FROM cfa_durable_memory_event e WHERE e.command_id=NEW.command_id AND e.command_scope_ref=NEW.scope_ref
    AND e.scope_id=NEW.scope_id AND e.session_id=NEW.owner_session_id)
 THEN RAISE EXCEPTION 'Original Memory command lacks its same-transaction projection';END IF;
 RETURN NULL;
END $$;

-- FUNCTION: cfa_memory_dependency_original()
CREATE FUNCTION public.cfa_memory_dependency_original() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE source cfa_durable_session_head;memory cfa_durable_memory_scope;
BEGIN
 SELECT * INTO STRICT source FROM cfa_durable_session_head WHERE scope_id=NEW.scope_id AND session_id=NEW.source_session_id AND command_scope_ref=NEW.source_scope_ref;
 SELECT * INTO STRICT memory FROM cfa_durable_memory_scope WHERE memory_scope_ref=NEW.memory_scope_ref;
 IF source.release_ref<>NEW.source_release_ref OR memory.scope_id<>NEW.scope_id OR source.owner_binding_ref<>memory.owner_binding_ref
 THEN RAISE EXCEPTION 'Memory dependency does not identify its original source Release';END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_memory_original_command_guard()
CREATE FUNCTION public.cfa_memory_original_command_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE original cfa_durable_command;membership cfa_durable_memory_session;body jsonb;identity cfa_durable_memory_scope;total bigint;
BEGIN
 SELECT * INTO STRICT original FROM cfa_durable_command WHERE command_id=NEW.command_id;
 SELECT * INTO STRICT membership FROM cfa_durable_memory_session WHERE scope_id=NEW.scope_id AND session_id=NEW.session_id;
 SELECT * INTO STRICT identity FROM cfa_durable_memory_scope WHERE memory_scope_ref=NEW.memory_scope_ref;
 body=convert_from(original.receipt_bytes,'UTF8')::jsonb;
 IF original.scope_kind<>'SESSION' OR original.kind NOT IN('CONTRIBUTE_MEMORY','REVOKE_MEMORY_SOURCE')
  OR membership.memory_scope_ref<>NEW.memory_scope_ref OR original.scope_id<>NEW.scope_id OR original.owner_session_id<>NEW.session_id
  OR original.scope_ref<>NEW.command_scope_ref OR (body#>>'{result,memoryRevision}')::bigint<>NEW.memory_revision
  OR (CASE WHEN original.kind='CONTRIBUTE_MEMORY' THEN body#>>'{result,claim,claimRef,memoryScope}' ELSE body#>>'{result,memoryScope}' END)<>NEW.memory_scope_ref
  THEN RAISE EXCEPTION 'Memory projection is not its original Session command';END IF;
 SELECT count(*) INTO total FROM cfa_durable_memory_event WHERE memory_scope_ref=NEW.memory_scope_ref;
 IF total<>identity.revision OR NOT EXISTS(SELECT 1 FROM cfa_durable_memory_source_dependency WHERE memory_scope_ref=NEW.memory_scope_ref AND memory_revision=NEW.memory_revision)
 OR NOT EXISTS(SELECT 1 FROM cfa_durable_material_root r JOIN cfa_durable_application_domain d ON d.scope_id=NEW.scope_id
   WHERE r.scope_ref=NEW.memory_scope_ref AND r.owner_kind='MEMORY_COMMAND' AND r.owner_id=NEW.command_id AND r.tenant=d.content_tenant
   AND r.digest=original.receipt_digest AND r.schema_id='cfa.command-receipt/1')
  THEN RAISE EXCEPTION 'Memory original receipt root or projection count missing';END IF;
 RETURN NULL;
END $$;

-- FUNCTION: cfa_memory_projection_guard()
CREATE FUNCTION public.cfa_memory_projection_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
 IF TG_OP='DELETE' THEN RAISE EXCEPTION 'Memory roots cannot be retired'; END IF;
 IF TG_TABLE_NAME='cfa_durable_memory_scope' THEN
  IF ROW(NEW.memory_scope_ref,NEW.identity_kind,NEW.scope_id,NEW.owner_binding_ref,NEW.actor_ref,NEW.actor_bytes,NEW.created_at)
   IS DISTINCT FROM ROW(OLD.memory_scope_ref,OLD.identity_kind,OLD.scope_id,OLD.owner_binding_ref,OLD.actor_ref,OLD.actor_bytes,OLD.created_at)
   OR NEW.revision<>OLD.revision+1 OR NEW.contributions<OLD.contributions OR NEW.revocations<OLD.revocations OR NEW.retained_text_bytes<OLD.retained_text_bytes
   THEN RAISE EXCEPTION 'Memory original identity or revision changed';END IF;
 ELSIF TG_TABLE_NAME='cfa_durable_memory_session' THEN
  IF ROW(NEW.scope_id,NEW.session_id,NEW.memory_scope_ref) IS DISTINCT FROM ROW(OLD.scope_id,OLD.session_id,OLD.memory_scope_ref)
   OR NEW.retained_bytes<OLD.retained_bytes THEN RAISE EXCEPTION 'Memory Session binding changed';END IF;
 ELSIF TG_TABLE_NAME='cfa_durable_memory_source' THEN
  IF ROW(NEW.memory_scope_ref,NEW.source_key,NEW.source_evidence_ref) IS DISTINCT FROM ROW(OLD.memory_scope_ref,OLD.source_key,OLD.source_evidence_ref)
   OR OLD.revocation_command_id IS NOT NULL OR NEW.revocation_command_id IS NULL OR NEW.source_revision<>OLD.source_revision+1
   OR NEW.memory_revision<=OLD.memory_revision THEN RAISE EXCEPTION 'Memory source tombstone changed';END IF;
 ELSE
  IF ROW(NEW.memory_scope_ref,NEW.claim_key) IS DISTINCT FROM ROW(OLD.memory_scope_ref,OLD.claim_key)
   OR NEW.claim_revision<>OLD.claim_revision+1 THEN RAISE EXCEPTION 'Memory claim revision changed';END IF;
 END IF;RETURN NEW;
END $$;

-- FUNCTION: cfa_pause_command_guard()
CREATE FUNCTION public.cfa_pause_command_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF ROW(NEW.pause_cause_command_id,NEW.pause_origin_ref) IS DISTINCT FROM ROW(OLD.pause_cause_command_id,OLD.pause_origin_ref)
 OR(OLD.pause_release_command_id IS NOT NULL AND NEW.pause_release_command_id IS DISTINCT FROM OLD.pause_release_command_id)
 OR(NOT OLD.queued_pause_active AND NEW.queued_pause_active)
 THEN RAISE EXCEPTION 'Original cause and its single release slot are immutable';END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_pause_committed()
CREATE FUNCTION public.cfa_pause_committed() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE h record; p record; r record; t record; n bigint; namespace varchar(160);
BEGIN
 IF TG_TABLE_NAME='cfa_durable_session_head' THEN
  SELECT * INTO h FROM cfa_durable_session_head WHERE scope_id=NEW.scope_id AND session_id=NEW.session_id;
 ELSE
  SELECT * INTO h FROM cfa_durable_session_head WHERE scope_id=NEW.scope_id AND session_id=COALESCE(NEW.owner_session_id,NEW.created_session_id);
 END IF;
 IF h.session_id IS NULL THEN RAISE EXCEPTION 'Pause facts require their original Session';END IF;
 SELECT count(*) INTO n FROM cfa_durable_command WHERE scope_id=h.scope_id AND owner_session_id=h.session_id AND kind='PAUSE_TURN';
 IF n<>h.accepted_pause_count THEN RAISE EXCEPTION 'Pause count and original commands must commit together';END IF;
 IF TG_TABLE_NAME='cfa_durable_session_head' THEN RETURN NULL;END IF;
 IF NEW.kind NOT IN('PAUSE_TURN','RESUME_TURN') THEN RETURN NULL;END IF;
 IF h.max_session_pause_causes<1 THEN RAISE EXCEPTION 'Original profile does not admit pause causes';END IF;
 SELECT * INTO p FROM cfa_durable_command WHERE scope_id=NEW.scope_id AND command_id=NEW.pause_cause_command_id;
 SELECT * INTO t FROM cfa_durable_submission WHERE scope_id=NEW.scope_id AND session_id=NEW.owner_session_id AND turn_id=NEW.target_turn_id;
 IF p.kind IS DISTINCT FROM 'PAUSE_TURN' OR p.target_turn_id IS DISTINCT FROM NEW.target_turn_id
 OR p.owner_session_id IS DISTINCT FROM NEW.owner_session_id OR p.scope_ref IS DISTINCT FROM NEW.scope_ref
 OR p.pause_origin_ref IS DISTINCT FROM NEW.pause_origin_ref OR t.turn_id IS NULL
 OR NEW.delivery_run_id IS DISTINCT FROM p.delivery_run_id
 OR(NEW.delivery_run_id IS NOT NULL AND NEW.delivery_run_id IS DISTINCT FROM t.run_id)
 THEN RAISE EXCEPTION 'Pause command must bind its original cause and Turn';END IF;
 IF p.pause_release_command_id IS NOT NULL THEN
  SELECT * INTO r FROM cfa_durable_command WHERE scope_id=NEW.scope_id AND command_id=p.pause_release_command_id;
  IF r.kind IS DISTINCT FROM 'RESUME_TURN' OR r.pause_cause_command_id IS DISTINCT FROM p.command_id
    OR r.target_turn_id IS DISTINCT FROM p.target_turn_id OR r.owner_session_id IS DISTINCT FROM p.owner_session_id OR p.queued_pause_active
  THEN RAISE EXCEPTION 'Release must occupy exactly its original cause slot';END IF;
 ELSIF NEW.kind='RESUME_TURN' THEN RAISE EXCEPTION 'Release must reserve the original slot';END IF;
 IF NEW.kind='RESUME_TURN' AND p.pause_release_command_id IS DISTINCT FROM NEW.command_id THEN RAISE EXCEPTION 'Different original release command';END IF;
 IF p.delivery_run_id IS NULL THEN
  IF p.queued_pause_active IS DISTINCT FROM (p.pause_release_command_id IS NULL)
    OR NEW.application IS DISTINCT FROM 'APPLIED' OR NEW.ack_basis IS DISTINCT FROM 'SESSION_ATOMIC' OR NOT NEW.claim_closed OR NEW.delivery_seq<>0
  THEN RAISE EXCEPTION 'Queued causes commit atomically without native delivery';END IF;
 END IF;
 SELECT content_tenant INTO namespace FROM cfa_durable_application_domain WHERE scope_id=NEW.scope_id;
 IF NOT EXISTS(SELECT 1 FROM cfa_durable_material_root WHERE tenant=namespace AND scope_ref=NEW.scope_ref AND owner_kind='COMMAND' AND owner_id=NEW.command_id AND digest=NEW.pause_origin_ref AND schema_id='cfa.turn-pause-origin/1')
 THEN RAISE EXCEPTION 'Pause origin requires its original protected command root';END IF;
 RETURN NULL;
END $$;

-- FUNCTION: cfa_pause_head_guard()
CREATE FUNCTION public.cfa_pause_head_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF TG_OP='INSERT' THEN
  IF NEW.accepted_pause_count<>0 THEN RAISE EXCEPTION 'A new Session has no pause causes';END IF;
 ELSE
  IF NEW.max_session_pause_causes<>OLD.max_session_pause_causes THEN RAISE EXCEPTION 'Original pause allowance is immutable';END IF;
  IF NEW.accepted_pause_count<>OLD.accepted_pause_count AND
    (NEW.accepted_pause_count<>OLD.accepted_pause_count+1 OR NEW.accepted_command_count<>OLD.accepted_command_count+1 OR NEW.revision<>OLD.revision+1 OR OLD.lifecycle='SEALED')
  THEN RAISE EXCEPTION 'Pause admission shares the original command transaction';END IF;
 END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_pause_turn_committed()
CREATE FUNCTION public.cfa_pause_turn_committed() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE h record; t record; native_run record; expected bigint;
BEGIN
 SELECT * INTO h FROM cfa_durable_session_head WHERE scope_id=NEW.scope_id AND session_id=NEW.session_id;
 SELECT * INTO t FROM cfa_durable_submission WHERE scope_id=NEW.scope_id AND session_id=NEW.session_id AND turn_id=NEW.turn_id;
 IF h.session_id IS NULL OR t.turn_id IS NULL THEN RAISE EXCEPTION 'Pause gate requires original Session and Turn';END IF;
 SELECT count(*) INTO expected FROM cfa_durable_command WHERE scope_id=t.scope_id AND owner_session_id=t.session_id AND target_turn_id=t.turn_id AND kind IN('PAUSE_TURN','RESUME_TURN') AND delivery_run_id IS NULL;
 IF t.pause_revision<>expected THEN RAISE EXCEPTION 'Queued source revision must match its adopted original commands';END IF;
 IF t.run_id IS NOT NULL THEN
  IF EXISTS(SELECT 1 FROM cfa_durable_command WHERE scope_id=t.scope_id AND owner_session_id=t.session_id AND target_turn_id=t.turn_id AND queued_pause_active)
  THEN RAISE EXCEPTION 'An active queued cause forbids Run binding';END IF;
  IF h.max_session_pause_causes>0 THEN
   SELECT hold_authority_id,hold_max_causes INTO native_run FROM cf_durable_run WHERE run_id=t.run_id;
   IF NOT FOUND OR native_run.hold_authority_id IS DISTINCT FROM h.scope_id OR native_run.hold_max_causes IS DISTINCT FROM h.max_session_pause_causes
   THEN RAISE EXCEPTION 'Original Run must freeze the exact Session hold policy';END IF;
  END IF;
 END IF;
 RETURN NULL;
END $$;

-- FUNCTION: cfa_pause_writer_guard()
CREATE FUNCTION public.cfa_pause_writer_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE expected integer; session_key cfa_durable_session_head.session_id%TYPE; scope_key cfa_durable_session_head.scope_id%TYPE;
BEGIN
 IF TG_TABLE_NAME='cfa_durable_session_head' THEN
  expected:=NEW.max_session_pause_causes;
 ELSE
  scope_key:=NEW.scope_id;
  IF TG_TABLE_NAME='cfa_durable_command' THEN session_key:=COALESCE(NEW.owner_session_id,NEW.created_session_id);
  ELSE session_key:=NEW.session_id;END IF;
  SELECT max_session_pause_causes INTO expected FROM cfa_durable_session_head WHERE scope_id=scope_key AND session_id=session_key;
 END IF;
 IF expected>0 AND(current_setting('cfa.pause_protocol',true) IS DISTINCT FROM '1'
   OR current_setting('cfa.execution_protocol_xid',true) IS DISTINCT FROM pg_current_xact_id()::text)
 THEN RAISE EXCEPTION 'Original USER hold protocol is required';END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_registered_command_write_protocol()
CREATE FUNCTION public.cfa_registered_command_write_protocol() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF EXISTS (SELECT 1 FROM cfa_durable_session_head h WHERE h.scope_id=OLD.scope_id
     AND h.session_id=OLD.owner_session_id AND h.execution_requirement_ref IS NOT NULL)
    AND (current_setting('cfa.execution_protocol',true) IS DISTINCT FROM '1'
      OR current_setting('cfa.execution_protocol_xid',true) IS DISTINCT FROM pg_current_xact_id()::text)
 THEN RAISE EXCEPTION 'Registered command requires current execution protocol'; END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_release_policy_fact_committed()
CREATE FUNCTION public.cfa_release_policy_fact_committed() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path TO 'pg_catalog'
    AS $$ BEGIN
 IF NOT EXISTS(SELECT 1 FROM public.cfa_release_admission_policy_head h
   WHERE h.scope_id=NEW.scope_id AND h.fact_revision>=NEW.fact_revision
    AND (NEW.fact_kind='POLICY' AND h.revision>=NEW.revision
      OR NEW.fact_kind='EXECUTION_REVOKE' AND h.execution_revision>=NEW.execution_revision))
  THEN RAISE EXCEPTION 'Management fact and head must commit together'; END IF;
 RETURN NULL;
END $$;

-- FUNCTION: cfa_release_policy_fact_guard()
CREATE FUNCTION public.cfa_release_policy_fact_guard() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path TO 'pg_catalog'
    AS $$ BEGIN
 IF TG_OP<>'INSERT' THEN RAISE EXCEPTION 'Release admission facts are append-only'; END IF;
 IF NOT EXISTS(SELECT 1 FROM public.cfa_durable_application_domain d
    WHERE d.scope_id=NEW.scope_id AND d.content_tenant=NEW.tenant)
 THEN RAISE EXCEPTION 'Release policy content belongs to another domain'; END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_release_policy_head_guard()
CREATE FUNCTION public.cfa_release_policy_head_guard() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path TO 'pg_catalog'
    AS $$ BEGIN
 IF TG_OP='DELETE' THEN RAISE EXCEPTION 'Management head cannot be deleted'; END IF;
 IF TG_OP='INSERT' THEN
  IF NEW.revision<>1 OR NEW.fact_revision<>1 OR NEW.execution_revision<>0 OR NEW.execution_ref IS NOT NULL
   THEN RAISE EXCEPTION 'Management starts at its bootstrap policy'; END IF;
 ELSE
  IF NEW.scope_id IS DISTINCT FROM OLD.scope_id OR NEW.management_schema IS DISTINCT FROM OLD.management_schema
   OR NEW.fact_revision<>OLD.fact_revision+1
   THEN RAISE EXCEPTION 'Management fact order must advance exactly once'; END IF;
  IF NOT ((NEW.revision=OLD.revision+1 AND NEW.policy_ref IS DISTINCT FROM OLD.policy_ref
       AND NEW.execution_revision=OLD.execution_revision AND NEW.execution_ref IS NOT DISTINCT FROM OLD.execution_ref)
    OR (NEW.revision=OLD.revision AND NEW.policy_ref IS NOT DISTINCT FROM OLD.policy_ref
       AND NEW.execution_revision=OLD.execution_revision+1 AND NEW.execution_ref IS DISTINCT FROM OLD.execution_ref))
   THEN RAISE EXCEPTION 'Exactly one management facet must advance'; END IF;
 END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_session_binding_immutable()
CREATE FUNCTION public.cfa_session_binding_immutable() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF NEW.session_binding_ref IS DISTINCT FROM OLD.session_binding_ref
 THEN RAISE EXCEPTION 'Original Session binding is immutable'; END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_session_binding_root()
CREATE FUNCTION public.cfa_session_binding_root() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF NEW.session_binding_ref IS NOT NULL AND NOT EXISTS (
  SELECT 1 FROM cfa_durable_material_root r JOIN cfa_durable_application_domain d ON d.scope_id=NEW.scope_id
  WHERE r.scope_ref=NEW.command_scope_ref AND r.owner_kind='SESSION' AND r.owner_id=NEW.session_id
   AND r.tenant=d.content_tenant AND r.digest=NEW.session_binding_ref
   AND r.schema_id='compileflow-agent.session-binding/v1')
 THEN RAISE EXCEPTION 'Original Session binding requires its own retained material'; END IF;
 RETURN NULL;
END $$;

-- FUNCTION: cfa_session_command_guard()
CREATE FUNCTION public.cfa_session_command_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF ROW(NEW.command_id,NEW.scope_id,NEW.scope_ref,NEW.command_key,NEW.kind,NEW.owner_session_id,NEW.created_session_id,NEW.target_turn_id,
 NEW.intent_schema,NEW.intent_bytes,NEW.intent_digest,NEW.receipt_schema,NEW.receipt_bytes,NEW.receipt_digest,NEW.trusted_context_ref,
 NEW.profile_ref,NEW.accepted_at,NEW.admitted_revision,NEW.delivery_run_id)
 IS DISTINCT FROM ROW(OLD.command_id,OLD.scope_id,OLD.scope_ref,OLD.command_key,OLD.kind,OLD.owner_session_id,OLD.created_session_id,OLD.target_turn_id,
 OLD.intent_schema,OLD.intent_bytes,OLD.intent_digest,OLD.receipt_schema,OLD.receipt_bytes,OLD.receipt_digest,OLD.trusted_context_ref,
 OLD.profile_ref,OLD.accepted_at,OLD.admitted_revision,OLD.delivery_run_id)
 OR NEW.delivery_seq NOT BETWEEN OLD.delivery_seq AND OLD.delivery_seq+1
 OR(OLD.claim_closed AND NOT NEW.claim_closed) OR(OLD.unknown_ever AND NOT NEW.unknown_ever)
 OR(OLD.application IN('APPLIED','NOT_APPLIED') AND NEW.application IS DISTINCT FROM OLD.application)
 OR(OLD.application='UNKNOWN' AND NEW.application='PENDING') THEN RAISE EXCEPTION 'Command admission and knowledge are monotone'; END IF;
 RETURN NEW; END $$;

-- FUNCTION: cfa_session_command_target()
CREATE FUNCTION public.cfa_session_command_target() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ DECLARE h record; t record; BEGIN
 IF NEW.kind IN('CREATE_SESSION','FORK_SESSION') THEN
  SELECT * INTO h FROM cfa_durable_session_head WHERE scope_id=NEW.scope_id AND session_id=NEW.created_session_id;
  IF h.create_command_id IS DISTINCT FROM NEW.command_id OR h.parent_scope_ref IS DISTINCT FROM NEW.scope_ref THEN RAISE EXCEPTION 'Create must identify its exact new Session'; END IF;
 ELSE
  SELECT * INTO h FROM cfa_durable_session_head WHERE scope_id=NEW.scope_id AND session_id=NEW.owner_session_id;
  IF h.command_scope_ref IS DISTINCT FROM NEW.scope_ref THEN RAISE EXCEPTION 'Command scope must match exact Session'; END IF;
  IF NEW.kind IN('SUBMIT','CANCEL_TURN','RESPOND') THEN
   SELECT * INTO t FROM cfa_durable_submission WHERE scope_id=NEW.scope_id AND session_id=NEW.owner_session_id AND turn_id=NEW.target_turn_id;
   IF t.turn_id IS NULL OR(NEW.kind='SUBMIT' AND t.submit_command_id IS DISTINCT FROM NEW.command_id)
    OR(NEW.delivery_run_id IS NOT NULL AND NEW.delivery_run_id IS DISTINCT FROM t.run_id) THEN RAISE EXCEPTION 'Command target must match exact Turn and binding'; END IF;
  ELSIF (NEW.kind='CLOSE_NEW_WORK' AND h.close_command_id IS DISTINCT FROM NEW.command_id)
     OR(NEW.kind='SEAL_COMMANDS' AND h.seal_command_id IS DISTINCT FROM NEW.command_id) THEN RAISE EXCEPTION 'Boundary must match exact Session'; END IF;
 END IF; RETURN NULL; END $$;

-- FUNCTION: cfa_session_configuration_committed()
CREATE FUNCTION public.cfa_session_configuration_committed() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE h record; original record; latest record; updates bigint; namespace varchar(160);
BEGIN
 IF TG_TABLE_NAME='cfa_durable_session_head' THEN
  SELECT * INTO h FROM cfa_durable_session_head WHERE scope_id=NEW.scope_id AND session_id=NEW.session_id;
 ELSIF NEW.kind IN('CREATE_SESSION','FORK_SESSION') THEN
  SELECT * INTO h FROM cfa_durable_session_head WHERE scope_id=NEW.scope_id AND session_id=NEW.created_session_id;
 ELSE
  SELECT * INTO h FROM cfa_durable_session_head WHERE scope_id=NEW.scope_id AND session_id=NEW.owner_session_id;
 END IF;
 IF h.session_id IS NULL THEN RAISE EXCEPTION 'Configuration requires its original Session'; END IF;
 SELECT * INTO original FROM cfa_durable_command WHERE command_id=h.create_command_id AND scope_id=h.scope_id;
 IF original.configuration_ref IS DISTINCT FROM h.initial_configuration_ref
 THEN RAISE EXCEPTION 'CREATE must retain its original configuration reference'; END IF;
 SELECT count(*) INTO updates FROM cfa_durable_command
  WHERE scope_id=h.scope_id AND owner_session_id=h.session_id AND kind='UPDATE_SESSION';
 IF updates<>h.accepted_update_count THEN RAISE EXCEPTION 'Configuration and command acceptance must commit together'; END IF;
 IF h.max_session_updates=0 THEN
  IF TG_TABLE_NAME='cfa_durable_command' AND NEW.configuration_ref IS NOT NULL
  THEN RAISE EXCEPTION 'An original v1 Session cannot acquire configuration versions'; END IF;
  RETURN NULL;
 END IF;
 SELECT content_tenant INTO namespace FROM cfa_durable_application_domain WHERE scope_id=h.scope_id;
 IF NOT EXISTS(SELECT 1 FROM cfa_durable_material_root WHERE tenant=namespace AND scope_ref=h.command_scope_ref
   AND owner_kind='SESSION' AND owner_id=h.session_id AND digest=h.initial_configuration_ref
   AND schema_id='compileflow-agent.session-configuration/v1')
 OR NOT EXISTS(SELECT 1 FROM cfa_durable_material_root WHERE tenant=namespace AND scope_ref=h.command_scope_ref
   AND owner_kind='SESSION' AND owner_id=h.session_id AND digest=h.configuration_ref
   AND schema_id='compileflow-agent.session-configuration/v1')
 THEN RAISE EXCEPTION 'Session configuration requires its own original material roots'; END IF;
 IF updates=0 THEN
  IF h.configuration_ref IS DISTINCT FROM h.initial_configuration_ref THEN RAISE EXCEPTION 'Initial configuration differs'; END IF;
 ELSE
  SELECT * INTO latest FROM cfa_durable_command WHERE scope_id=h.scope_id AND owner_session_id=h.session_id
   AND kind='UPDATE_SESSION' ORDER BY admitted_revision DESC LIMIT 1;
  IF latest.configuration_ref IS DISTINCT FROM h.configuration_ref OR latest.admitted_revision>h.revision
  THEN RAISE EXCEPTION 'Current configuration must be the last accepted update'; END IF;
 END IF;
 IF TG_TABLE_NAME='cfa_durable_command' THEN
  IF NEW.kind='UPDATE_SESSION' THEN
  IF NOT EXISTS(SELECT 1 FROM cfa_durable_material_root WHERE tenant=namespace AND scope_ref=h.command_scope_ref
    AND owner_kind='SESSION' AND owner_id=h.session_id AND digest=NEW.configuration_ref
    AND schema_id='compileflow-agent.session-configuration/v1')
  OR NOT EXISTS(SELECT 1 FROM cfa_durable_material_root WHERE tenant=namespace AND scope_ref=h.command_scope_ref
    AND owner_kind='COMMAND' AND owner_id=NEW.command_id AND digest=NEW.configuration_ref
    AND schema_id='compileflow-agent.session-configuration/v1')
  THEN RAISE EXCEPTION 'Accepted update must retain its own immutable configuration material'; END IF;
  END IF;
 END IF;
 RETURN NULL;
END $$;

-- FUNCTION: cfa_session_configuration_guard()
CREATE FUNCTION public.cfa_session_configuration_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF TG_OP='INSERT' THEN
  IF NEW.configuration_revision<>0 OR NEW.accepted_update_count<>0
    OR NEW.configuration_ref IS DISTINCT FROM NEW.initial_configuration_ref
  THEN RAISE EXCEPTION 'A new Session starts with its original configuration'; END IF;
 ELSE
  IF NEW.initial_configuration_ref IS DISTINCT FROM OLD.initial_configuration_ref
    OR NEW.max_session_updates IS DISTINCT FROM OLD.max_session_updates
  THEN RAISE EXCEPTION 'Original configuration and update allowance cannot change'; END IF;
  IF NEW.configuration_ref IS DISTINCT FROM OLD.configuration_ref THEN
   IF OLD.lifecycle='SEALED' OR OLD.max_session_updates=0
     OR NEW.configuration_revision<>OLD.configuration_revision+1
     OR NEW.accepted_update_count<>OLD.accepted_update_count+1
     OR NEW.accepted_command_count<>OLD.accepted_command_count+1 OR NEW.revision<>OLD.revision+1
   THEN RAISE EXCEPTION 'Configuration changes share their original command admission'; END IF;
  ELSIF NEW.configuration_revision<>OLD.configuration_revision OR NEW.accepted_update_count<>OLD.accepted_update_count
  THEN RAISE EXCEPTION 'Configuration counters require an original version'; END IF;
 END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_session_configuration_reference_immutable()
CREATE FUNCTION public.cfa_session_configuration_reference_immutable() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF NEW.configuration_ref IS DISTINCT FROM OLD.configuration_ref
 THEN RAISE EXCEPTION 'Accepted command and Run configuration references are immutable'; END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_session_creation_policy_immutable()
CREATE FUNCTION public.cfa_session_creation_policy_immutable() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path TO 'pg_catalog'
    AS $$ BEGIN
 IF NEW.creation_policy_ref IS DISTINCT FROM OLD.creation_policy_ref
 THEN RAISE EXCEPTION 'Original Session creation policy is immutable'; END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_session_creation_policy_root()
CREATE FUNCTION public.cfa_session_creation_policy_root() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path TO 'pg_catalog'
    AS $$ BEGIN
 IF NEW.creation_policy_ref IS NULL THEN
  IF EXISTS(SELECT 1 FROM public.cfa_release_admission_policy_head h WHERE h.scope_id=NEW.scope_id)
  THEN RAISE EXCEPTION 'Managed CREATE requires its original admission policy'; END IF;
 ELSIF NOT EXISTS(
  SELECT 1 FROM public.cfa_durable_material_root r
   JOIN public.cfa_durable_application_domain d ON d.scope_id=NEW.scope_id
   JOIN public.cfa_release_admission_policy_fact f ON f.scope_id=d.scope_id AND f.policy_ref=NEW.creation_policy_ref
  WHERE r.scope_ref=NEW.command_scope_ref AND r.owner_kind='SESSION' AND r.owner_id=NEW.session_id
   AND r.tenant=d.content_tenant AND r.digest=NEW.creation_policy_ref
   AND r.schema_id='compileflow-agent.release-admission-policy/v1')
 THEN RAISE EXCEPTION 'Original creation policy requires its exact Session material root'; END IF;
 RETURN NULL;
END $$;

-- FUNCTION: cfa_session_head_guard()
CREATE FUNCTION public.cfa_session_head_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF ROW(NEW.scope_id,NEW.session_id,NEW.command_scope_ref,NEW.parent_scope_ref,NEW.create_command_id,NEW.owner_binding_ref,NEW.release_ref,NEW.definition_digest,NEW.profile_ref,NEW.created_at,
 NEW.max_input_bytes_per_command,NEW.max_retained_input_bytes,NEW.max_accepted_turns,NEW.max_queued_turns,NEW.max_extra_cancel_commands,NEW.max_interactions_per_turn,NEW.max_logical_commands,NEW.receipt_after_seal_seconds,NEW.stable_event_after_seal_seconds)
 IS DISTINCT FROM ROW(OLD.scope_id,OLD.session_id,OLD.command_scope_ref,OLD.parent_scope_ref,OLD.create_command_id,OLD.owner_binding_ref,OLD.release_ref,OLD.definition_digest,OLD.profile_ref,OLD.created_at,
 OLD.max_input_bytes_per_command,OLD.max_retained_input_bytes,OLD.max_accepted_turns,OLD.max_queued_turns,OLD.max_extra_cancel_commands,OLD.max_interactions_per_turn,OLD.max_logical_commands,OLD.receipt_after_seal_seconds,OLD.stable_event_after_seal_seconds)
 OR NEW.head_position<OLD.head_position OR NEW.revision<OLD.revision OR NEW.visibility_revision<OLD.visibility_revision
 OR NEW.accepted_turn_count<OLD.accepted_turn_count OR NEW.accepted_command_count<OLD.accepted_command_count
 OR NEW.extra_cancel_count<OLD.extra_cancel_count OR NEW.retained_input_bytes<OLD.retained_input_bytes
 OR(OLD.lifecycle='SEALED' AND NEW.lifecycle<>'SEALED') OR(OLD.lifecycle='NEW_WORK_CLOSED' AND NEW.lifecycle='OPEN')
 OR(OLD.close_command_id IS NOT NULL AND ROW(NEW.close_command_id,NEW.closed_at) IS DISTINCT FROM ROW(OLD.close_command_id,OLD.closed_at))
 OR(OLD.seal_command_id IS NOT NULL AND ROW(NEW.seal_command_id,NEW.sealed_at) IS DISTINCT FROM ROW(OLD.seal_command_id,OLD.sealed_at))
 THEN RAISE EXCEPTION 'Session identity, limits, counters and boundaries are monotone'; END IF; RETURN NEW; END $$;

-- FUNCTION: cfa_session_identity_guard()
CREATE FUNCTION public.cfa_session_identity_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF ROW(NEW.scope_ref,NEW.scope_kind,NEW.scope_id,NEW.registered_at) IS DISTINCT FROM ROW(OLD.scope_ref,OLD.scope_kind,OLD.scope_id,OLD.registered_at)
 OR(OLD.retired_at IS NOT NULL AND ROW(NEW.retired_at,NEW.retirement_basis_ref) IS DISTINCT FROM ROW(OLD.retired_at,OLD.retirement_basis_ref))
 THEN RAISE EXCEPTION 'Scope identity cannot be reused'; END IF; RETURN NEW; END $$;

-- FUNCTION: cfa_session_observation_key_guard()
CREATE FUNCTION public.cfa_session_observation_key_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF OLD.observation_key IS NOT NULL AND NEW.observation_key IS DISTINCT FROM OLD.observation_key
 THEN RAISE EXCEPTION 'Original Session observation key is immutable'; END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_session_pair_constraint()
CREATE FUNCTION public.cfa_session_pair_constraint() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ DECLARE s record; a record; c record; BEGIN
 IF TG_TABLE_NAME='cfa_durable_submission' THEN
  SELECT * INTO s FROM cfa_durable_submission WHERE scope_id=NEW.scope_id AND request_id=NEW.request_id;
 ELSE SELECT * INTO s FROM cfa_durable_submission WHERE scope_id=NEW.scope_id AND request_id=NEW.request_id; END IF;
 SELECT * INTO a FROM cfa_durable_admission WHERE scope_id=s.scope_id AND request_id=s.request_id;
 SELECT * INTO c FROM cfa_durable_command WHERE command_id=s.submit_command_id;
 IF c.kind IS DISTINCT FROM 'SUBMIT' OR c.owner_session_id IS DISTINCT FROM s.session_id OR c.target_turn_id IS DISTINCT FROM s.turn_id
 OR(s.run_id IS NULL AND a.run_id IS NOT NULL) OR(s.run_id IS NOT NULL AND
 (a.run_id IS DISTINCT FROM s.run_id OR a.turn_id IS DISTINCT FROM s.turn_id OR a.submit_command_id IS DISTINCT FROM s.submit_command_id
 OR a.release_ref IS DISTINCT FROM s.release_ref OR a.input_digest IS DISTINCT FROM s.input_digest OR a.bound_at IS DISTINCT FROM s.bound_at
 OR a.bound_revision IS DISTINCT FROM s.bound_revision OR a.history_head IS DISTINCT FROM s.applied_history_head OR a.input_position IS DISTINCT FROM s.input_position))
 THEN RAISE EXCEPTION 'Turn command and binding must be exact and atomic'; END IF;
 IF a.released_at IS NOT NULL AND (s.state<>'TERMINAL' OR a.release_barrier_ref IS DISTINCT FROM s.barrier_evidence_ref)
 THEN RAISE EXCEPTION 'Gate release requires public Turn barrier'; END IF; RETURN NULL; END $$;

-- FUNCTION: cfa_session_turn_guard()
CREATE FUNCTION public.cfa_session_turn_guard() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF ROW(NEW.scope_id,NEW.session_id,NEW.turn_id,NEW.submit_command_id,NEW.queue_sequence,NEW.canonical_intent,NEW.request_payload,
 NEW.input_bytes,NEW.input_digest,NEW.release_ref,NEW.accepted_at,NEW.expires_at,NEW.execution_deadline,NEW.history_policy,NEW.fixed_history_head)
 IS DISTINCT FROM ROW(OLD.scope_id,OLD.session_id,OLD.turn_id,OLD.submit_command_id,OLD.queue_sequence,OLD.canonical_intent,OLD.request_payload,
 OLD.input_bytes,OLD.input_digest,OLD.release_ref,OLD.accepted_at,OLD.expires_at,OLD.execution_deadline,OLD.history_policy,OLD.fixed_history_head)
 OR(OLD.run_id IS NOT NULL AND NEW.run_id IS DISTINCT FROM OLD.run_id)
 OR(OLD.first_cancel_command_id IS NOT NULL AND NEW.first_cancel_command_id IS DISTINCT FROM OLD.first_cancel_command_id)
 OR(OLD.state='TERMINAL' AND NEW IS DISTINCT FROM OLD)
 OR(OLD.state='BOUND' AND NEW.state NOT IN('BOUND','TERMINAL')) OR NEW.revision<OLD.revision
 THEN RAISE EXCEPTION 'Turn identity, binding and terminal facts are immutable'; END IF; RETURN NEW; END $$;

-- FUNCTION: cfa_submission_configuration_cut()
CREATE FUNCTION public.cfa_submission_configuration_cut() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ DECLARE original cfa_digest; BEGIN
 SELECT configuration_ref INTO original FROM cfa_durable_session_head
  WHERE scope_id=NEW.scope_id AND session_id=NEW.session_id;
 IF NOT FOUND OR NEW.configuration_ref IS DISTINCT FROM original
 THEN RAISE EXCEPTION 'New Turn must freeze the configuration at its original admission'; END IF;
 RETURN NEW;
END $$;

-- FUNCTION: cfa_turn_configuration_committed()
CREATE FUNCTION public.cfa_turn_configuration_committed() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE t record; a record; h record; command record; namespace varchar(160);
BEGIN
 SELECT * INTO t FROM cfa_durable_submission WHERE scope_id=NEW.scope_id AND request_id=NEW.request_id;
 SELECT * INTO h FROM cfa_durable_session_head WHERE scope_id=t.scope_id AND session_id=t.session_id;
 SELECT * INTO a FROM cfa_durable_admission WHERE scope_id=t.scope_id AND request_id=t.request_id;
 SELECT * INTO command FROM cfa_durable_command WHERE command_id=t.submit_command_id AND scope_id=t.scope_id;
 IF command.configuration_ref IS DISTINCT FROM t.configuration_ref
   OR (t.run_id IS NOT NULL AND a.configuration_ref IS DISTINCT FROM t.configuration_ref)
   OR (h.max_session_updates=0 AND t.configuration_ref IS NOT NULL)
   OR (h.max_session_updates>0 AND t.configuration_ref IS NULL)
 THEN RAISE EXCEPTION 'Original SUBMIT, Turn and Run must share the accepted configuration'; END IF;
 IF t.configuration_ref IS NOT NULL THEN
  SELECT content_tenant INTO namespace FROM cfa_durable_application_domain WHERE scope_id=t.scope_id;
  IF NOT EXISTS(SELECT 1 FROM cfa_durable_material_root WHERE tenant=namespace AND scope_ref=h.command_scope_ref
    AND owner_kind='TURN' AND owner_id=t.turn_id AND digest=t.configuration_ref
    AND schema_id='compileflow-agent.session-configuration/v1')
  THEN RAISE EXCEPTION 'Original Turn must retain its accepted configuration'; END IF;
 END IF;
 RETURN NULL;
END $$;

-- FUNCTION: cfa_turn_publication_immutable()
CREATE FUNCTION public.cfa_turn_publication_immutable() RETURNS trigger
    LANGUAGE plpgsql
    AS $$ BEGIN
 IF OLD.publication_released_at IS NOT NULL AND
 ROW(NEW.publication_seq,NEW.publication_history_head,NEW.publication_frame_ref,NEW.publication_barrier_ref,
     NEW.publication_released_at,NEW.publication_revision) IS DISTINCT FROM
 ROW(OLD.publication_seq,OLD.publication_history_head,OLD.publication_frame_ref,OLD.publication_barrier_ref,
     OLD.publication_released_at,OLD.publication_revision)
 THEN RAISE EXCEPTION 'Turn publication is immutable'; END IF;
 RETURN NEW;
END; $$;

-- FUNCTION: cfa_turn_publication_matches()
CREATE FUNCTION public.cfa_turn_publication_matches() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE a record; t record;
BEGIN
 IF NEW.publication_released_at IS NULL THEN RETURN NEW; END IF;
 SELECT * INTO a FROM cfa_durable_admission WHERE scope_id=NEW.scope_id AND run_id=NEW.run_id;
 SELECT * INTO t FROM cfa_durable_submission WHERE scope_id=NEW.scope_id AND run_id=NEW.run_id;
 IF a.run_id IS NULL OR t.run_id IS NULL OR
 ROW(a.publication_seq,a.publication_history_head,a.publication_frame_ref,a.publication_barrier_ref,
     a.publication_released_at,a.publication_revision) IS DISTINCT FROM
 ROW(t.publication_seq,t.publication_history_head,t.publication_frame_ref,t.publication_barrier_ref,
     t.publication_released_at,t.publication_revision)
 THEN RAISE EXCEPTION 'Turn and admission publication must commit together'; END IF;
 RETURN NEW;
END; $$;

-- CONSTRAINT: cfa_durable_child_link cfa_durable_child_link_pkey
ALTER TABLE ONLY public.cfa_durable_child_link
    ADD CONSTRAINT cfa_durable_child_link_pkey PRIMARY KEY (scope_id, link_command_id);

-- CONSTRAINT: cfa_durable_child_link cfa_durable_child_link_scope_id_child_session_id_key
ALTER TABLE ONLY public.cfa_durable_child_link
    ADD CONSTRAINT cfa_durable_child_link_scope_id_child_session_id_key UNIQUE (scope_id, child_session_id);

-- CONSTRAINT: cfa_durable_child_link cfa_durable_child_link_scope_id_session_id_link_command_id_key
ALTER TABLE ONLY public.cfa_durable_child_link
    ADD CONSTRAINT cfa_durable_child_link_scope_id_session_id_link_command_id_key UNIQUE (scope_id, session_id, link_command_id);

-- CONSTRAINT: cfa_durable_child_work cfa_durable_child_work_pkey
ALTER TABLE ONLY public.cfa_durable_child_work
    ADD CONSTRAINT cfa_durable_child_work_pkey PRIMARY KEY (scope_id, work_command_id);

-- CONSTRAINT: cfa_durable_child_work cfa_durable_child_work_scope_id_link_command_id_goal_revisi_key
ALTER TABLE ONLY public.cfa_durable_child_work
    ADD CONSTRAINT cfa_durable_child_work_scope_id_link_command_id_goal_revisi_key UNIQUE (scope_id, link_command_id, goal_revision);

-- CONSTRAINT: cfa_durable_child_work cfa_durable_child_work_scope_id_session_id_work_command_id_key
ALTER TABLE ONLY public.cfa_durable_child_work
    ADD CONSTRAINT cfa_durable_child_work_scope_id_session_id_work_command_id_key UNIQUE (scope_id, session_id, work_command_id);

-- CONSTRAINT: cfa_durable_command cfa_durable_command_pause_release_command_id_key
ALTER TABLE ONLY public.cfa_durable_command
    ADD CONSTRAINT cfa_durable_command_pause_release_command_id_key UNIQUE (pause_release_command_id);

-- CONSTRAINT: cfa_durable_command cfa_durable_command_pkey
ALTER TABLE ONLY public.cfa_durable_command
    ADD CONSTRAINT cfa_durable_command_pkey PRIMARY KEY (command_id);

-- CONSTRAINT: cfa_durable_command cfa_durable_command_scope_id_owner_session_id_command_id_key
ALTER TABLE ONLY public.cfa_durable_command
    ADD CONSTRAINT cfa_durable_command_scope_id_owner_session_id_command_id_key UNIQUE (scope_id, owner_session_id, command_id);

-- CONSTRAINT: cfa_durable_command cfa_durable_command_scope_ref_command_id_key
ALTER TABLE ONLY public.cfa_durable_command
    ADD CONSTRAINT cfa_durable_command_scope_ref_command_id_key UNIQUE (scope_ref, command_id);

-- CONSTRAINT: cfa_durable_command cfa_durable_command_scope_ref_command_key_key
ALTER TABLE ONLY public.cfa_durable_command
    ADD CONSTRAINT cfa_durable_command_scope_ref_command_key_key UNIQUE (scope_ref, command_key);

-- CONSTRAINT: cfa_durable_context_adoption cfa_durable_context_adoption_pkey
ALTER TABLE ONLY public.cfa_durable_context_adoption
    ADD CONSTRAINT cfa_durable_context_adoption_pkey PRIMARY KEY (scope_id, session_id, turn_id);

-- CONSTRAINT: cfa_durable_context_adoption cfa_durable_context_adoption_scope_id_run_id_key
ALTER TABLE ONLY public.cfa_durable_context_adoption
    ADD CONSTRAINT cfa_durable_context_adoption_scope_id_run_id_key UNIQUE (scope_id, run_id);

-- CONSTRAINT: cfa_durable_context_adoption cfa_durable_context_adoption_scope_id_session_id_context_re_key
ALTER TABLE ONLY public.cfa_durable_context_adoption
    ADD CONSTRAINT cfa_durable_context_adoption_scope_id_session_id_context_re_key UNIQUE (scope_id, session_id, context_revision);

-- CONSTRAINT: cfa_durable_context_adoption cfa_durable_context_adoption_tenant_run_id_effect_id_key
ALTER TABLE ONLY public.cfa_durable_context_adoption
    ADD CONSTRAINT cfa_durable_context_adoption_tenant_run_id_effect_id_key UNIQUE (tenant, run_id, effect_id);

-- CONSTRAINT: cfa_durable_context_work cfa_durable_context_work_cancel_command_id_key
ALTER TABLE ONLY public.cfa_durable_context_work
    ADD CONSTRAINT cfa_durable_context_work_cancel_command_id_key UNIQUE (cancel_command_id);

-- CONSTRAINT: cfa_durable_context_work cfa_durable_context_work_pkey
ALTER TABLE ONLY public.cfa_durable_context_work
    ADD CONSTRAINT cfa_durable_context_work_pkey PRIMARY KEY (scope_id, session_id, prepare_command_id);

-- CONSTRAINT: cfa_durable_context_work cfa_durable_context_work_scope_id_origin_run_id_load_effect_key
ALTER TABLE ONLY public.cfa_durable_context_work
    ADD CONSTRAINT cfa_durable_context_work_scope_id_origin_run_id_load_effect_key UNIQUE (scope_id, origin_run_id, load_effect_id);

-- CONSTRAINT: cfa_durable_context_work cfa_durable_context_work_scope_id_origin_run_id_read_effect_key
ALTER TABLE ONLY public.cfa_durable_context_work
    ADD CONSTRAINT cfa_durable_context_work_scope_id_origin_run_id_read_effect_key UNIQUE (scope_id, origin_run_id, read_effect_id);

-- CONSTRAINT: cfa_durable_context_work cfa_durable_context_work_scope_id_origin_run_id_record_effe_key
ALTER TABLE ONLY public.cfa_durable_context_work
    ADD CONSTRAINT cfa_durable_context_work_scope_id_origin_run_id_record_effe_key UNIQUE (scope_id, origin_run_id, record_effect_id);

-- CONSTRAINT: cfa_durable_context_work cfa_durable_context_work_scope_id_session_id_work_id_key
ALTER TABLE ONLY public.cfa_durable_context_work
    ADD CONSTRAINT cfa_durable_context_work_scope_id_session_id_work_id_key UNIQUE (scope_id, session_id, work_id);

-- CONSTRAINT: cfa_durable_fork_source_dependency cfa_durable_fork_source_dependency_pkey
ALTER TABLE ONLY public.cfa_durable_fork_source_dependency
    ADD CONSTRAINT cfa_durable_fork_source_dependency_pkey PRIMARY KEY (scope_id, session_id, source_scope_ref);

-- CONSTRAINT: cfa_durable_material_root cfa_durable_material_root_pkey
ALTER TABLE ONLY public.cfa_durable_material_root
    ADD CONSTRAINT cfa_durable_material_root_pkey PRIMARY KEY (scope_ref, owner_kind, owner_id, tenant, digest);

-- CONSTRAINT: cfa_durable_memory_claim cfa_durable_memory_claim_command_id_key
ALTER TABLE ONLY public.cfa_durable_memory_claim
    ADD CONSTRAINT cfa_durable_memory_claim_command_id_key UNIQUE (command_id);

-- CONSTRAINT: cfa_durable_memory_claim cfa_durable_memory_claim_memory_scope_ref_claim_key_claim_r_key
ALTER TABLE ONLY public.cfa_durable_memory_claim
    ADD CONSTRAINT cfa_durable_memory_claim_memory_scope_ref_claim_key_claim_r_key UNIQUE (memory_scope_ref, claim_key, claim_revision, material_ref);

-- CONSTRAINT: cfa_durable_memory_claim cfa_durable_memory_claim_pkey
ALTER TABLE ONLY public.cfa_durable_memory_claim
    ADD CONSTRAINT cfa_durable_memory_claim_pkey PRIMARY KEY (memory_scope_ref, claim_key, claim_revision);

-- CONSTRAINT: cfa_durable_memory_claim_head cfa_durable_memory_claim_head_pkey
ALTER TABLE ONLY public.cfa_durable_memory_claim_head
    ADD CONSTRAINT cfa_durable_memory_claim_head_pkey PRIMARY KEY (memory_scope_ref, claim_key);

-- CONSTRAINT: cfa_durable_memory_event cfa_durable_memory_event_command_id_key
ALTER TABLE ONLY public.cfa_durable_memory_event
    ADD CONSTRAINT cfa_durable_memory_event_command_id_key UNIQUE (command_id);

-- CONSTRAINT: cfa_durable_memory_event cfa_durable_memory_event_pkey
ALTER TABLE ONLY public.cfa_durable_memory_event
    ADD CONSTRAINT cfa_durable_memory_event_pkey PRIMARY KEY (memory_scope_ref, memory_revision);

-- CONSTRAINT: cfa_durable_memory_scope cfa_durable_memory_scope_memory_scope_ref_scope_id_key
ALTER TABLE ONLY public.cfa_durable_memory_scope
    ADD CONSTRAINT cfa_durable_memory_scope_memory_scope_ref_scope_id_key UNIQUE (memory_scope_ref, scope_id);

-- CONSTRAINT: cfa_durable_memory_scope cfa_durable_memory_scope_pkey
ALTER TABLE ONLY public.cfa_durable_memory_scope
    ADD CONSTRAINT cfa_durable_memory_scope_pkey PRIMARY KEY (memory_scope_ref);

-- CONSTRAINT: cfa_durable_memory_scope cfa_durable_memory_scope_scope_id_owner_binding_ref_actor_r_key
ALTER TABLE ONLY public.cfa_durable_memory_scope
    ADD CONSTRAINT cfa_durable_memory_scope_scope_id_owner_binding_ref_actor_r_key UNIQUE (scope_id, owner_binding_ref, actor_ref);

-- CONSTRAINT: cfa_durable_memory_session cfa_durable_memory_session_pkey
ALTER TABLE ONLY public.cfa_durable_memory_session
    ADD CONSTRAINT cfa_durable_memory_session_pkey PRIMARY KEY (scope_id, session_id);

-- CONSTRAINT: cfa_durable_memory_source cfa_durable_memory_source_pkey
ALTER TABLE ONLY public.cfa_durable_memory_source
    ADD CONSTRAINT cfa_durable_memory_source_pkey PRIMARY KEY (memory_scope_ref, source_key);

-- CONSTRAINT: cfa_durable_memory_source_dependency cfa_durable_memory_source_dependency_pkey
ALTER TABLE ONLY public.cfa_durable_memory_source_dependency
    ADD CONSTRAINT cfa_durable_memory_source_dependency_pkey PRIMARY KEY (memory_scope_ref, memory_revision, source_scope_ref, source_session_id);

-- CONSTRAINT: cfa_durable_parent_scope cfa_durable_parent_scope_pkey
ALTER TABLE ONLY public.cfa_durable_parent_scope
    ADD CONSTRAINT cfa_durable_parent_scope_pkey PRIMARY KEY (parent_scope_ref);

-- CONSTRAINT: cfa_durable_parent_scope cfa_durable_parent_scope_scope_id_parent_scope_ref_key
ALTER TABLE ONLY public.cfa_durable_parent_scope
    ADD CONSTRAINT cfa_durable_parent_scope_scope_id_parent_scope_ref_key UNIQUE (scope_id, parent_scope_ref);

-- CONSTRAINT: cfa_durable_scope_identity cfa_durable_scope_identity_pkey
ALTER TABLE ONLY public.cfa_durable_scope_identity
    ADD CONSTRAINT cfa_durable_scope_identity_pkey PRIMARY KEY (scope_ref);

-- CONSTRAINT: cfa_durable_scope_identity cfa_durable_scope_identity_scope_ref_scope_kind_scope_id_key
ALTER TABLE ONLY public.cfa_durable_scope_identity
    ADD CONSTRAINT cfa_durable_scope_identity_scope_ref_scope_kind_scope_id_key UNIQUE (scope_ref, scope_kind, scope_id);

-- CONSTRAINT: cfa_durable_session_effect_revision cfa_durable_session_effect_revision_pkey
ALTER TABLE ONLY public.cfa_durable_session_effect_revision
    ADD CONSTRAINT cfa_durable_session_effect_revision_pkey PRIMARY KEY (scope_id, session_id, operation_id, revision);

-- CONSTRAINT: cfa_durable_session_fork cfa_durable_session_fork_fork_command_id_key
ALTER TABLE ONLY public.cfa_durable_session_fork
    ADD CONSTRAINT cfa_durable_session_fork_fork_command_id_key UNIQUE (fork_command_id);

-- CONSTRAINT: cfa_durable_session_fork cfa_durable_session_fork_pkey
ALTER TABLE ONLY public.cfa_durable_session_fork
    ADD CONSTRAINT cfa_durable_session_fork_pkey PRIMARY KEY (scope_id, session_id);

-- CONSTRAINT: cfa_durable_session_revision_fact cfa_durable_session_revision_fact_pkey
ALTER TABLE ONLY public.cfa_durable_session_revision_fact
    ADD CONSTRAINT cfa_durable_session_revision_fact_pkey PRIMARY KEY (scope_id, session_id, revision);

-- CONSTRAINT: cfa_durable_session_turn_effect cfa_durable_session_turn_effect_pkey
ALTER TABLE ONLY public.cfa_durable_session_turn_effect
    ADD CONSTRAINT cfa_durable_session_turn_effect_pkey PRIMARY KEY (scope_id, session_id, turn_id, operation_id);

-- CONSTRAINT: cfa_release_admission_policy_fact cfa_policy_revision_unique
ALTER TABLE ONLY public.cfa_release_admission_policy_fact
    ADD CONSTRAINT cfa_policy_revision_unique UNIQUE (scope_id, revision);

-- CONSTRAINT: cfa_release_admission_policy_fact cfa_release_admission_policy__scope_id_actor_issuer_actor_s_key
ALTER TABLE ONLY public.cfa_release_admission_policy_fact
    ADD CONSTRAINT cfa_release_admission_policy__scope_id_actor_issuer_actor_s_key UNIQUE (scope_id, actor_issuer, actor_subject, actor_kind, command_key);

-- CONSTRAINT: cfa_release_admission_policy_fact cfa_release_admission_policy__scope_id_execution_revision_e_key
ALTER TABLE ONLY public.cfa_release_admission_policy_fact
    ADD CONSTRAINT cfa_release_admission_policy__scope_id_execution_revision_e_key UNIQUE (scope_id, execution_revision, execution_ref);

-- CONSTRAINT: cfa_release_admission_policy_fact cfa_release_admission_policy_f_scope_id_revision_policy_ref_key
ALTER TABLE ONLY public.cfa_release_admission_policy_fact
    ADD CONSTRAINT cfa_release_admission_policy_f_scope_id_revision_policy_ref_key UNIQUE (scope_id, revision, policy_ref);

-- CONSTRAINT: cfa_release_admission_policy_fact cfa_release_admission_policy_fa_scope_id_execution_revision_key
ALTER TABLE ONLY public.cfa_release_admission_policy_fact
    ADD CONSTRAINT cfa_release_admission_policy_fa_scope_id_execution_revision_key UNIQUE (scope_id, execution_revision);

-- CONSTRAINT: cfa_release_admission_policy_fact cfa_release_admission_policy_fact_pkey
ALTER TABLE ONLY public.cfa_release_admission_policy_fact
    ADD CONSTRAINT cfa_release_admission_policy_fact_pkey PRIMARY KEY (scope_id, fact_revision);

-- CONSTRAINT: cfa_release_admission_policy_fact cfa_release_admission_policy_fact_scope_id_command_id_key
ALTER TABLE ONLY public.cfa_release_admission_policy_fact
    ADD CONSTRAINT cfa_release_admission_policy_fact_scope_id_command_id_key UNIQUE (scope_id, command_id);

-- CONSTRAINT: cfa_release_admission_policy_fact cfa_release_admission_policy_fact_scope_id_policy_ref_key
ALTER TABLE ONLY public.cfa_release_admission_policy_fact
    ADD CONSTRAINT cfa_release_admission_policy_fact_scope_id_policy_ref_key UNIQUE (scope_id, policy_ref);

-- CONSTRAINT: cfa_release_admission_policy_fact cfa_release_admission_policy_fact_scope_id_release_ref_key
ALTER TABLE ONLY public.cfa_release_admission_policy_fact
    ADD CONSTRAINT cfa_release_admission_policy_fact_scope_id_release_ref_key UNIQUE (scope_id, release_ref);

-- CONSTRAINT: cfa_release_admission_policy_head cfa_release_admission_policy_head_pkey
ALTER TABLE ONLY public.cfa_release_admission_policy_head
    ADD CONSTRAINT cfa_release_admission_policy_head_pkey PRIMARY KEY (scope_id);

-- CONSTRAINT: cfa_session_effect_item cfa_session_effect_item_pkey
ALTER TABLE ONLY public.cfa_session_effect_item
    ADD CONSTRAINT cfa_session_effect_item_pkey PRIMARY KEY (snapshot_ref, ordinal);

-- CONSTRAINT: cfa_session_effect_item cfa_session_effect_item_snapshot_ref_operation_id_key
ALTER TABLE ONLY public.cfa_session_effect_item
    ADD CONSTRAINT cfa_session_effect_item_snapshot_ref_operation_id_key UNIQUE (snapshot_ref, operation_id);

-- CONSTRAINT: cfa_session_effect_material cfa_session_effect_material_pkey
ALTER TABLE ONLY public.cfa_session_effect_material
    ADD CONSTRAINT cfa_session_effect_material_pkey PRIMARY KEY (scope_ref, digest, turn_id);

-- CONSTRAINT: cfa_session_output_item cfa_session_output_item_pkey
ALTER TABLE ONLY public.cfa_session_output_item
    ADD CONSTRAINT cfa_session_output_item_pkey PRIMARY KEY (snapshot_ref, ordinal);

-- CONSTRAINT: cfa_session_output_snapshot cfa_session_output_snapshot_pkey
ALTER TABLE ONLY public.cfa_session_output_snapshot
    ADD CONSTRAINT cfa_session_output_snapshot_pkey PRIMARY KEY (snapshot_ref);

-- CONSTRAINT: cfa_session_public_material cfa_session_public_material_pkey
ALTER TABLE ONLY public.cfa_session_public_material
    ADD CONSTRAINT cfa_session_public_material_pkey PRIMARY KEY (scope_ref, digest);

-- CONSTRAINT: cfa_session_view_page cfa_session_view_page_pkey
ALTER TABLE ONLY public.cfa_session_view_page
    ADD CONSTRAINT cfa_session_view_page_pkey PRIMARY KEY (page_ref);

-- CONSTRAINT: cfa_session_view_snapshot cfa_session_view_snapshot_pkey
ALTER TABLE ONLY public.cfa_session_view_snapshot
    ADD CONSTRAINT cfa_session_view_snapshot_pkey PRIMARY KEY (snapshot_ref);

-- SEQUENCE OWNED BY: cfa_durable_submission_discovery_sequence_seq
ALTER SEQUENCE public.cfa_durable_submission_discovery_sequence_seq OWNED BY public.cfa_durable_submission.discovery_sequence;

ALTER TABLE public."cfa_durable_admission" ADD CONSTRAINT "cfa_admission_publication_shape" CHECK ((((publication_released_at IS NULL) AND (publication_seq IS NULL) AND (publication_history_head IS NULL) AND (publication_frame_ref IS NULL) AND (publication_barrier_ref IS NULL) AND (publication_revision IS NULL)) OR ((publication_released_at IS NOT NULL) AND (publication_seq IS NOT NULL) AND (publication_seq = projected_seq) AND (publication_history_head IS NOT NULL) AND (publication_history_head = (input_position + publication_seq)) AND (publication_barrier_ref IS NOT NULL) AND (publication_revision IS NOT NULL) AND (publication_revision >= 0))));

ALTER TABLE public."cfa_durable_admission" ADD CONSTRAINT "cfa_admission_release_requires_publication" CHECK (((released_at IS NULL) OR (publication_released_at IS NOT NULL)));

ALTER TABLE public."cfa_durable_admission" ADD CONSTRAINT "cfa_child_origin_shape" CHECK (((child_origin_ref IS NULL) = (child_deadline IS NULL)));

ALTER TABLE public."cfa_durable_admission" ADD CONSTRAINT "cfa_context_controller_shape" CHECK (((context_origin_ref IS NULL) = (context_deadline IS NULL)));

ALTER TABLE public."cfa_durable_admission" ADD CONSTRAINT "cfa_durable_admission_check1" CHECK ((((settled_at IS NULL) AND (settled_final_seq IS NULL) AND (terminal_kind IS NULL)) OR ((settled_at IS NOT NULL) AND (settled_final_seq = projected_seq) AND (terminal_kind IN ('SUCCEEDED', 'FAILED', 'CANCELLED')))));

ALTER TABLE public."cfa_durable_admission" ADD CONSTRAINT "cfa_durable_admission_check2" CHECK (((released_at IS NULL) OR ((settled_at IS NOT NULL) AND (release_barrier_ref IS NOT NULL))));

ALTER TABLE public."cfa_durable_admission" ADD CONSTRAINT "cfa_durable_admission_scope_id_session_id_turn_id_run_id_key" UNIQUE (scope_id, session_id, turn_id, run_id);

ALTER TABLE public."cfa_durable_admission" ADD CONSTRAINT "cfa_durable_admission_submit_command_id_key" UNIQUE (submit_command_id);

ALTER TABLE public."cfa_durable_application_domain" ADD CONSTRAINT "cfa_durable_application_domain_schema_contract_check" CHECK (((schema_contract)::text = 'cfa.pg-session/1'::text));

ALTER TABLE public."cfa_durable_application_domain" ADD CONSTRAINT "cfa_durable_application_domain_scope_id_key" UNIQUE (scope_id);

ALTER TABLE public."cfa_durable_application_domain" ADD CONSTRAINT "cfa_durable_application_domain_transaction_domain_ref_key" UNIQUE (transaction_domain_ref);

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_child_inbox_shape" CHECK (((((child_frame_ref IS NULL) AND (child_scope_id IS NULL) AND (child_session_id IS NULL) AND (child_turn_id IS NULL) AND (child_run_id IS NULL) AND (child_wait_id IS NULL) AND (child_wait_kind IS NULL) AND (child_tool_effect_id IS NULL) AND (child_request_ref IS NULL) AND (child_occurrence_sequence IS NULL) AND (child_wait_request_id IS NULL) AND (child_deadline IS NULL) AND (child_wake_ref IS NULL) AND (child_wake_result_ref IS NULL) AND (child_wake_observed_at IS NULL) AND (child_wake_resolution IS NULL) AND (child_terminal_ref IS NULL)) OR ((child_frame_ref IS NOT NULL) AND (child_scope_id IS NOT NULL) AND (child_session_id IS NOT NULL) AND (child_turn_id IS NOT NULL) AND (child_run_id IS NOT NULL) AND (child_wait_id IS NOT NULL) AND (child_occurrence_sequence > 0) AND (child_wait_request_id IS NOT NULL) AND (child_deadline IS NOT NULL) AND (child_wait_kind IN ('CONTROLLER', 'COLLECT')) AND ((((child_wait_kind)::text = 'CONTROLLER'::text) AND (child_tool_effect_id IS NULL) AND (child_request_ref IS NULL)) OR (((child_wait_kind)::text = 'COLLECT'::text) AND (child_tool_effect_id IS NOT NULL) AND (child_request_ref IS NOT NULL))) AND ((run_id)::text = (child_run_id)::text) AND ((event_type)::text = 'WAIT_COMMITTED'::text) AND (scope_id IS NULL) AND (interaction_id IS NULL) AND (approval_deadline IS NULL) AND (context_frame_ref IS NULL) AND ((child_wake_ref IS NULL) = (child_wake_result_ref IS NULL)) AND ((child_wake_observed_at IS NULL) = (child_wake_resolution IS NULL)) AND ((child_wake_resolution IS NULL) OR (child_wake_resolution IN ('COMPLETED', 'TIMED_OUT'))) AND (((child_wake_resolution)::text IS DISTINCT FROM 'COMPLETED'::text) OR (child_wake_result_ref IS NOT NULL)) AND (NOT ((child_wake_observed_at IS NOT NULL) AND (child_terminal_ref IS NOT NULL))) AND (resolved = ((child_wake_observed_at IS NOT NULL) OR (child_terminal_ref IS NOT NULL))))) IS TRUE));

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_context_inbox_shape" CHECK (((((context_frame_ref IS NULL) AND (context_scope_id IS NULL) AND (context_session_id IS NULL) AND (context_turn_id IS NULL) AND (context_run_id IS NULL) AND (context_wait_id IS NULL) AND (context_occurrence_sequence IS NULL) AND (context_request_id IS NULL) AND (context_deadline IS NULL) AND (context_wake_ref IS NULL) AND (context_wake_result_ref IS NULL) AND (context_wake_observed_at IS NULL) AND (context_wake_resolution IS NULL) AND (context_terminal_ref IS NULL)) OR ((context_frame_ref IS NOT NULL) AND (context_scope_id IS NOT NULL) AND (context_session_id IS NOT NULL) AND (context_turn_id IS NOT NULL) AND (context_run_id IS NOT NULL) AND (context_wait_id IS NOT NULL) AND (context_occurrence_sequence > 0) AND (context_request_id IS NOT NULL) AND (context_deadline IS NOT NULL) AND ((run_id)::text = (context_run_id)::text) AND ((event_type)::text = 'WAIT_COMMITTED'::text) AND (scope_id IS NULL) AND (interaction_id IS NULL) AND (approval_deadline IS NULL) AND ((context_wake_ref IS NULL) = (context_wake_result_ref IS NULL)) AND ((context_wake_observed_at IS NULL) = (context_wake_resolution IS NULL)) AND ((context_wake_resolution IS NULL) OR (context_wake_resolution IN ('COMPLETED', 'TIMED_OUT'))) AND (((context_wake_resolution)::text IS DISTINCT FROM 'COMPLETED'::text) OR (context_wake_result_ref IS NOT NULL)) AND (NOT ((context_wake_observed_at IS NOT NULL) AND (context_terminal_ref IS NOT NULL))) AND (resolved = ((context_wake_observed_at IS NOT NULL) OR (context_terminal_ref IS NOT NULL))))) IS TRUE));

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_child_scope_id_child_run_id_child_wait_id_key" UNIQUE (child_scope_id, child_run_id, child_wait_id);

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_child_scope_id_child_run_id_child_wait_k_key1" UNIQUE (child_scope_id, child_run_id, child_wait_kind, child_occurrence_sequence);

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_child_scope_id_child_run_id_child_wait_ki_key" UNIQUE (child_scope_id, child_run_id, child_wait_kind, child_wait_request_id);

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_context_scope_id_context_run_id_context_o_key" UNIQUE (context_scope_id, context_run_id, context_occurrence_sequence);

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_context_scope_id_context_run_id_context_r_key" UNIQUE (context_scope_id, context_run_id, context_request_id);

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_context_scope_id_context_run_id_context_w_key" UNIQUE (context_scope_id, context_run_id, context_wait_id);

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_decided_response_command_id_key" UNIQUE (decided_response_command_id);

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_scope_id_binding_run_id_request_ref_key" UNIQUE (scope_id, binding_run_id, request_ref);

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_scope_id_binding_run_id_source_element_id_key" UNIQUE (scope_id, binding_run_id, source_element_id, source_occurrence_sequence);

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_scope_id_binding_run_id_source_wait_id_key" UNIQUE (scope_id, binding_run_id, source_wait_id);

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_scope_id_session_id_turn_id_interaction_i_key" UNIQUE (scope_id, session_id, turn_id, interaction_id);

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_scope_id_session_id_turn_id_interaction_o_key" UNIQUE (scope_id, session_id, turn_id, interaction_ordinal);

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_scope_id_session_id_turn_id_source_occurr_key" UNIQUE (scope_id, session_id, turn_id, source_occurrence_ref);

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_interaction_shape" CHECK (((scope_id IS NULL) OR (((session_id IS NOT NULL) AND (turn_id IS NOT NULL) AND (command_scope_ref IS NOT NULL) AND (interaction_id IS NOT NULL) AND (binding_run_id IS NOT NULL) AND ((run_id)::text = (binding_run_id)::text) AND ((interaction_kind)::text = 'TOOL_APPROVAL'::text) AND ((event_type)::text = 'WAIT_COMMITTED'::text) AND (source_occurrence_ref IS NOT NULL) AND (source_wait_id IS NOT NULL) AND ((source_element_id)::text = 'toolApproval'::text) AND (source_occurrence_sequence > 0) AND (request_ref IS NOT NULL) AND (prepared_call_ref IS NOT NULL) AND (prepared_call_view_ref IS NOT NULL) AND ((interaction_ordinal >= 1) AND (interaction_ordinal <= 8)) AND (request_revision > 0) AND (source_visibility_revision >= 0) AND (revision >= request_revision) AND (approval_deadline IS NOT NULL) AND (interaction_state IN ('OPEN', 'RESPONDING', 'CLOSED')) AND ((decided_response_command_id IS NULL) = (decision_ref IS NULL)) AND ((response_adoption_observed_at IS NULL) = (adoption_evidence_ref IS NULL)) AND (((interaction_state)::text = 'CLOSED'::text) = ((closed_at IS NOT NULL) AND (close_basis IS NOT NULL) AND (close_evidence_ref IS NOT NULL))) AND (resolved = ((interaction_state)::text = 'CLOSED'::text)) AND ((close_basis IS NULL) OR (close_basis IN ('ADOPTED', 'IMMUTABLE_PRECLUDED', 'TARGET_CLOSED_KNOWLEDGE_UNKNOWN', 'EXPIRED_WITH_PROOF'))) AND (((interaction_state)::text <> 'OPEN'::text) OR ((decided_response_command_id IS NULL) AND (adoption_evidence_ref IS NULL) AND (revision = request_revision))) AND (((interaction_state)::text <> 'RESPONDING'::text) OR ((decided_response_command_id IS NOT NULL) AND (adoption_evidence_ref IS NULL))) AND ((adoption_evidence_ref IS NULL) OR (((interaction_state)::text = 'CLOSED'::text) AND ((close_basis)::text = 'ADOPTED'::text) AND (decided_response_command_id IS NOT NULL))) AND ((native_adoption_evidence_ref IS NULL) OR ((interaction_state)::text = 'CLOSED'::text)) AND ((approval_fact_ref IS NULL) OR ((native_adoption_evidence_ref IS NOT NULL) AND ((close_basis)::text = 'ADOPTED'::text)))) IS TRUE)));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_child_head_bounds" CHECK ((((max_child_sessions = 0) = (max_child_goals = 0)) AND ((child_session_count >= 0) AND (child_session_count <= max_child_sessions)) AND ((child_goal_count >= child_session_count) AND (child_goal_count <= max_child_goals))));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_context_capacity" CHECK(context_preparation_count BETWEEN 0 AND max_context_preparations
  AND context_pending_count BETWEEN 0 AND context_preparation_count AND context_pending_count<=max_context_pending
  AND context_retained_bytes BETWEEN 0 AND max_context_retained_bytes
  AND ((max_context_preparations=0 AND max_context_pending=0 AND max_context_retained_bytes=0 AND context_revision=0)
   OR(max_context_preparations>0 AND max_context_pending BETWEEN 1 AND max_context_preparations AND max_context_retained_bytes>0)));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_accepted_command_count_check" CHECK ((accepted_command_count >= 0));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_accepted_turn_count_check" CHECK ((accepted_turn_count >= 0));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_check" CHECK (((accepted_turn_count <= max_accepted_turns) AND (extra_cancel_count <= max_extra_cancel_commands) AND (accepted_command_count <= max_logical_commands) AND (retained_input_bytes <= max_retained_input_bytes) AND (max_input_bytes_per_command <= max_retained_input_bytes) AND (max_queued_turns <= max_accepted_turns)));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_check2" CHECK (((((lifecycle)::text = 'OPEN'::text) AND (close_command_id IS NULL) AND (closed_at IS NULL) AND (seal_command_id IS NULL) AND (sealed_at IS NULL)) OR (((lifecycle)::text = 'NEW_WORK_CLOSED'::text) AND (close_command_id IS NOT NULL) AND (closed_at IS NOT NULL) AND (seal_command_id IS NULL) AND (sealed_at IS NULL)) OR (((lifecycle)::text = 'SEALED'::text) AND (close_command_id IS NOT NULL) AND (closed_at IS NOT NULL) AND (seal_command_id IS NOT NULL) AND (sealed_at >= closed_at))));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_command_scope_ref_key" UNIQUE (command_scope_ref);

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_context_revision_check" CHECK ((context_revision >= 0));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_create_command_id_key" UNIQUE (create_command_id);

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_extra_cancel_count_check" CHECK ((extra_cancel_count >= 0));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_identity_kind_check" CHECK (((identity_kind)::text = 'SESSION'::text));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_lifecycle_check" CHECK ((lifecycle IN ('OPEN', 'NEW_WORK_CLOSED', 'SEALED')));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_max_accepted_turns_check" CHECK ((max_accepted_turns > 0));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_max_child_goals_check" CHECK (((max_child_goals >= 0) AND (max_child_goals <= 1024)));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_max_child_sessions_check" CHECK (((max_child_sessions >= 0) AND (max_child_sessions <= 64)));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_max_context_pending_check" CHECK (((max_context_pending >= 0) AND (max_context_pending <= 16)));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_max_context_preparations_check" CHECK (((max_context_preparations >= 0) AND (max_context_preparations <= 128)));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_max_context_retained_bytes_check" CHECK (((max_context_retained_bytes >= 0) AND (max_context_retained_bytes <= 16777216)));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_max_extra_cancel_commands_check" CHECK ((max_extra_cancel_commands >= 0));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_max_input_bytes_per_command_check" CHECK ((max_input_bytes_per_command > 0));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_max_interactions_per_turn_check" CHECK ((max_interactions_per_turn >= 0));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_max_memory_contributions_check" CHECK ((max_memory_contributions = ANY (ARRAY[(0)::bigint, (128)::bigint])));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_max_memory_revocations_check" CHECK ((max_memory_revocations = ANY (ARRAY[(0)::bigint, (256)::bigint])));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_max_queued_turns_check" CHECK ((max_queued_turns > 0));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_max_session_pause_causes_check" CHECK (((max_session_pause_causes >= 0) AND (max_session_pause_causes <= 1024)));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_observation_key_check" CHECK (((observation_key IS NULL) OR (octet_length(observation_key) = 32)));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_receipt_after_seal_seconds_check" CHECK ((receipt_after_seal_seconds > 0));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_receipt_coverage_check" CHECK ((receipt_coverage IN ('FULL', 'ENDED')));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_retained_input_bytes_check" CHECK ((retained_input_bytes >= 0));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_revision_check" CHECK ((revision >= 0));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_scope_id_command_scope_ref_key" UNIQUE (scope_id, command_scope_ref);

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_scope_id_session_id_command_scope__key" UNIQUE (scope_id, session_id, command_scope_ref);

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_stable_event_after_seal_seconds_check" CHECK ((stable_event_after_seal_seconds > 0));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_visibility_revision_check" CHECK ((visibility_revision >= 0));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_execution_registration_pair" CHECK (((execution_registration_ref IS NULL) = (execution_requirement_ref IS NULL)));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_memory_session_bounds" CHECK ((((max_memory_contributions = 0) AND (max_memory_revocations = 0)) OR ((max_memory_contributions = 128) AND (max_memory_revocations = 256))));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_session_configuration_shape" CHECK (
  (max_session_updates=0 AND initial_configuration_ref IS NULL AND configuration_ref IS NULL
   AND configuration_revision=0 AND accepted_update_count=0)
  OR (max_session_updates BETWEEN 1 AND 65536 AND initial_configuration_ref IS NOT NULL
   AND configuration_ref IS NOT NULL AND configuration_revision=accepted_update_count
   AND accepted_update_count BETWEEN 0 AND max_session_updates));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_session_logical_command_budget" CHECK (((max_logical_commands)::numeric = (((((((((((2)::numeric * (max_accepted_turns)::numeric) + (max_extra_cancel_commands)::numeric) + ((max_accepted_turns)::numeric * (max_interactions_per_turn)::numeric)) + (2)::numeric) + (max_session_updates)::numeric) + ((2 * max_session_pause_causes))::numeric) + ((2 * max_context_preparations))::numeric) + (max_memory_contributions)::numeric) + (max_memory_revocations)::numeric) + ((2 * max_child_goals))::numeric)));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_session_pause_capacity" CHECK (((accepted_pause_count >= 0) AND (accepted_pause_count <= max_session_pause_causes)));

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_session_pause_configuration" CHECK (((max_session_pause_causes = 0) OR (max_session_updates > 0)));

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_child_success_closed" CHECK (((child_success_result_ref IS NULL) OR child_admission_closed));

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_child_terminal_selection_shape" CHECK (((child_terminal_result_ref IS NULL) OR ((run_id IS NOT NULL) AND child_admission_closed)));

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_durable_submission_check" CHECK (((input_byte_length = octet_length(input_bytes)) AND ((input_byte_length >= 1) AND (input_byte_length <= 1048576))));

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_durable_submission_check1" CHECK ((((expires_at IS NULL) AND (execution_deadline IS NULL)) OR ((expires_at = execution_deadline) AND (expires_at > accepted_at))));

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_durable_submission_check2" CHECK (((((history_policy)::text = 'SERIAL_COMMITTED_AT_START'::text) AND (fixed_history_head IS NULL)) OR (((history_policy)::text = 'EXACT_COMMITTED_HEAD'::text) AND (fixed_history_head >= 0))));

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_durable_submission_check3" CHECK (((((state)::text = 'QUEUED'::text) AND (run_id IS NULL) AND (bound_at IS NULL) AND (bound_revision IS NULL) AND (applied_history_head IS NULL) AND (input_position IS NULL) AND (terminal_barrier_at IS NULL)) OR (((state)::text = 'BOUND'::text) AND (run_id IS NOT NULL) AND (bound_at IS NOT NULL) AND (bound_revision IS NOT NULL) AND (applied_history_head >= 0) AND (input_position > 0) AND (terminal_barrier_at IS NULL)) OR (((state)::text = 'TERMINAL'::text) AND (terminal_barrier_at IS NOT NULL))));

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_durable_submission_check4" CHECK ((((terminal_barrier_at IS NULL) AND (barrier_evidence_ref IS NULL) AND (outcome_schema IS NULL) AND (outcome_bytes IS NULL) AND (outcome_digest IS NULL)) OR ((terminal_barrier_at IS NOT NULL) AND (barrier_evidence_ref IS NOT NULL) AND (outcome_schema IS NOT NULL) AND (outcome_bytes IS NOT NULL) AND (outcome_digest IS NOT NULL))));

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_durable_submission_child_work_revision_check" CHECK ((child_work_revision >= 0));

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_durable_submission_discovery_sequence_key" UNIQUE (discovery_sequence);

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_durable_submission_first_cancel_command_id_key" UNIQUE (first_cancel_command_id);

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_durable_submission_interaction_created_count_check" CHECK ((interaction_created_count >= 0));

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_durable_submission_pause_revision_check" CHECK ((pause_revision >= 0));

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_durable_submission_revision_check" CHECK ((revision >= 1));

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_durable_submission_scope_id_session_id_queue_sequence_key" UNIQUE (scope_id, session_id, queue_sequence);

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_durable_submission_scope_id_session_id_turn_id_key" UNIQUE (scope_id, session_id, turn_id);

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_durable_submission_submit_command_id_key" UNIQUE (submit_command_id);

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_submission_publication_shape" CHECK ((((publication_released_at IS NULL) AND (publication_seq IS NULL) AND (publication_history_head IS NULL) AND (publication_frame_ref IS NULL) AND (publication_barrier_ref IS NULL) AND (publication_revision IS NULL)) OR ((publication_released_at IS NOT NULL) AND (run_id IS NOT NULL) AND (state IN ('BOUND', 'TERMINAL')) AND (publication_seq IS NOT NULL) AND (publication_seq >= 0) AND (publication_history_head IS NOT NULL) AND (publication_history_head = (input_position + publication_seq)) AND (publication_barrier_ref IS NOT NULL) AND (publication_revision IS NOT NULL) AND (publication_revision >= 0) AND (publication_revision <= revision))));

-- INDEX: cfa_active_queued_pause
CREATE INDEX cfa_active_queued_pause ON public.cfa_durable_command USING btree (scope_id, owner_session_id, target_turn_id) WHERE queued_pause_active;

-- INDEX: cfa_child_inbox_pending
CREATE INDEX cfa_child_inbox_pending ON public.cfa_durable_inbox USING btree (tenant, child_scope_id, event_id) WHERE ((child_frame_ref IS NOT NULL) AND (NOT resolved));

-- INDEX: cfa_child_parent_work
CREATE INDEX cfa_child_parent_work ON public.cfa_durable_child_work USING btree (scope_id, session_id, parent_turn_id, admitted_revision);

-- INDEX: cfa_context_inbox_pending
CREATE INDEX cfa_context_inbox_pending ON public.cfa_durable_inbox USING btree (tenant, context_scope_id, event_id) WHERE ((context_frame_ref IS NOT NULL) AND (NOT resolved));

-- INDEX: cfa_context_original_model_call
CREATE UNIQUE INDEX cfa_context_original_model_call ON public.cfa_durable_context_work USING btree (scope_id, origin_run_id, logical_call_id) WHERE (logical_call_id IS NOT NULL);

-- INDEX: cfa_context_pending
CREATE INDEX cfa_context_pending ON public.cfa_durable_context_work USING btree (scope_id, origin_run_id, accepted_at, prepare_command_id) WHERE (execution IN ('QUEUED', 'RUNNING'));

-- INDEX: cfa_context_single_running
CREATE UNIQUE INDEX cfa_context_single_running ON public.cfa_durable_context_work USING btree (scope_id, origin_run_id) WHERE ((execution)::text = 'RUNNING'::text);

-- INDEX: cfa_control_delivery_pending
CREATE INDEX cfa_control_delivery_pending ON public.cfa_durable_command USING btree (scope_id, next_delivery_at, accepted_at, command_id) WHERE ((NOT claim_closed) AND (application IN ('PENDING', 'UNKNOWN')));

-- INDEX: cfa_interaction_session
CREATE INDEX cfa_interaction_session ON public.cfa_durable_inbox USING btree (scope_id, session_id, revision, interaction_id) WHERE (scope_id IS NOT NULL);

-- INDEX: cfa_memory_dependency_release
CREATE INDEX cfa_memory_dependency_release ON public.cfa_durable_memory_source_dependency USING btree (scope_id, source_release_ref);

-- INDEX: cfa_output_snapshot_owner
CREATE INDEX cfa_output_snapshot_owner ON public.cfa_session_output_snapshot USING btree (scope_id, owner_binding_ref, expires_at);

-- INDEX: cfa_output_snapshot_parent
CREATE INDEX cfa_output_snapshot_parent ON public.cfa_session_output_snapshot USING btree (parent_snapshot_ref);

-- INDEX: cfa_parent_open_owner
CREATE UNIQUE INDEX cfa_parent_open_owner ON public.cfa_durable_parent_scope USING btree (scope_id, owner_binding_ref) WHERE ((state)::text = 'OPEN'::text);

-- INDEX: cfa_session_configuration_history
CREATE INDEX cfa_session_configuration_history ON public.cfa_durable_command USING btree (scope_id, owner_session_id, admitted_revision) WHERE ((kind)::text = 'UPDATE_SESSION'::text);

-- INDEX: cfa_session_effect_cut
CREATE INDEX cfa_session_effect_cut ON public.cfa_durable_session_effect_revision USING btree (scope_id, session_id, revision, operation_id);

-- INDEX: cfa_session_turn_queued
CREATE INDEX cfa_session_turn_queued ON public.cfa_durable_submission USING btree (scope_id, session_id, queue_sequence) WHERE ((state)::text = 'QUEUED'::text);

-- INDEX: cfa_session_update_material
CREATE UNIQUE INDEX cfa_session_update_material ON public.cfa_durable_command USING btree (scope_id, owner_session_id, configuration_ref) WHERE ((kind)::text = 'UPDATE_SESSION'::text);

-- INDEX: cfa_single_cause_release
CREATE UNIQUE INDEX cfa_single_cause_release ON public.cfa_durable_command USING btree (scope_id, owner_session_id, pause_cause_command_id) WHERE ((kind)::text = 'RESUME_TURN'::text);

-- INDEX: cfa_view_snapshot_owner
CREATE INDEX cfa_view_snapshot_owner ON public.cfa_session_view_snapshot USING btree (scope_id, owner_binding_ref, snapshot_expires_at, cursor_expires_at);

-- INDEX: idx_cfa_durable_session_gate
CREATE UNIQUE INDEX idx_cfa_durable_session_gate ON public.cfa_durable_admission USING btree (scope_id, session_id) WHERE ((session_id IS NOT NULL) AND (publication_released_at IS NULL));

ALTER TABLE public."cfa_durable_admission" ADD CONSTRAINT "cfa_durable_admission_scope_id_session_id_turn_id_fkey" FOREIGN KEY (scope_id, session_id, turn_id) REFERENCES cfa_durable_submission(scope_id, session_id, turn_id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_binding_run_id_fkey" FOREIGN KEY (binding_run_id) REFERENCES cf_durable_run(run_id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_child_run_id_fkey" FOREIGN KEY (child_run_id) REFERENCES cf_durable_run(run_id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_child_scope_id_child_session_id_child_tu_fkey" FOREIGN KEY (child_scope_id, child_session_id, child_turn_id) REFERENCES cfa_durable_submission(scope_id, session_id, turn_id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_context_run_id_fkey" FOREIGN KEY (context_run_id) REFERENCES cf_durable_run(run_id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_context_scope_id_context_session_id_cont_fkey" FOREIGN KEY (context_scope_id, context_session_id, context_turn_id) REFERENCES cfa_durable_submission(scope_id, session_id, turn_id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_scope_id_session_id_command_scope_ref_fkey" FOREIGN KEY (scope_id, session_id, command_scope_ref) REFERENCES cfa_durable_session_head(scope_id, session_id, command_scope_ref) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_scope_id_session_id_decided_response_com_fkey" FOREIGN KEY (scope_id, session_id, decided_response_command_id) REFERENCES cfa_durable_command(scope_id, owner_session_id, command_id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE public."cfa_durable_inbox" ADD CONSTRAINT "cfa_durable_inbox_scope_id_session_id_turn_id_fkey" FOREIGN KEY (scope_id, session_id, turn_id) REFERENCES cfa_durable_submission(scope_id, session_id, turn_id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE public."cfa_durable_receipt" ADD CONSTRAINT "cfa_durable_receipt_tenant_adoption_ref_fkey" FOREIGN KEY (tenant, adoption_ref) REFERENCES cfa_durable_content(tenant, digest) ON DELETE RESTRICT;

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_close_command_id_fkey" FOREIGN KEY (close_command_id) REFERENCES cfa_durable_command(command_id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_command_scope_ref_identity_kind_s_fkey" FOREIGN KEY (command_scope_ref, identity_kind, scope_id) REFERENCES cfa_durable_scope_identity(scope_ref, scope_kind, scope_id);

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_create_command_id_fkey" FOREIGN KEY (create_command_id) REFERENCES cfa_durable_command(command_id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_scope_id_parent_scope_ref_fkey" FOREIGN KEY (scope_id, parent_scope_ref) REFERENCES cfa_durable_parent_scope(scope_id, parent_scope_ref);

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_durable_session_head_seal_command_id_fkey" FOREIGN KEY (seal_command_id) REFERENCES cfa_durable_command(command_id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE public."cfa_durable_session_head" ADD CONSTRAINT "cfa_session_creation_policy_fact" FOREIGN KEY (scope_id, creation_policy_ref) REFERENCES cfa_release_admission_policy_fact(scope_id, policy_ref) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_durable_submission_first_cancel_command_id_fkey" FOREIGN KEY (first_cancel_command_id) REFERENCES cfa_durable_command(command_id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_durable_submission_scope_id_session_id_submit_command__fkey" FOREIGN KEY (scope_id, session_id, submit_command_id) REFERENCES cfa_durable_command(scope_id, owner_session_id, command_id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE public."cfa_durable_submission" ADD CONSTRAINT "cfa_durable_submission_scope_id_session_id_turn_id_run_id_fkey" FOREIGN KEY (scope_id, session_id, turn_id, run_id) REFERENCES cfa_durable_admission(scope_id, session_id, turn_id, run_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_child_link cfa_durable_child_link_configuration_command_id_fkey
ALTER TABLE ONLY public.cfa_durable_child_link
    ADD CONSTRAINT cfa_durable_child_link_configuration_command_id_fkey FOREIGN KEY (configuration_command_id) REFERENCES public.cfa_durable_command(command_id);

-- FK CONSTRAINT: cfa_durable_child_link cfa_durable_child_link_creation_command_id_fkey
ALTER TABLE ONLY public.cfa_durable_child_link
    ADD CONSTRAINT cfa_durable_child_link_creation_command_id_fkey FOREIGN KEY (creation_command_id) REFERENCES public.cfa_durable_command(command_id);

-- FK CONSTRAINT: cfa_durable_child_link cfa_durable_child_link_scope_id_child_session_id_child_com_fkey
ALTER TABLE ONLY public.cfa_durable_child_link
    ADD CONSTRAINT cfa_durable_child_link_scope_id_child_session_id_child_com_fkey FOREIGN KEY (scope_id, child_session_id, child_command_scope) REFERENCES public.cfa_durable_session_head(scope_id, session_id, command_scope_ref);

-- FK CONSTRAINT: cfa_durable_child_link cfa_durable_child_link_scope_id_session_id_link_command_id_fkey
ALTER TABLE ONLY public.cfa_durable_child_link
    ADD CONSTRAINT cfa_durable_child_link_scope_id_session_id_link_command_id_fkey FOREIGN KEY (scope_id, session_id, link_command_id) REFERENCES public.cfa_durable_command(scope_id, owner_session_id, command_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_child_link cfa_durable_child_link_scope_id_target_parent_scope_fkey
ALTER TABLE ONLY public.cfa_durable_child_link
    ADD CONSTRAINT cfa_durable_child_link_scope_id_target_parent_scope_fkey FOREIGN KEY (scope_id, target_parent_scope) REFERENCES public.cfa_durable_parent_scope(scope_id, parent_scope_ref);

-- FK CONSTRAINT: cfa_durable_child_work cfa_child_cancel_cause_fk
ALTER TABLE ONLY public.cfa_durable_child_work
    ADD CONSTRAINT cfa_child_cancel_cause_fk FOREIGN KEY (scope_id, session_id, cancel_cause_command_id) REFERENCES public.cfa_durable_command(scope_id, owner_session_id, command_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_child_work cfa_child_cancel_command_fk
ALTER TABLE ONLY public.cfa_durable_child_work
    ADD CONSTRAINT cfa_child_cancel_command_fk FOREIGN KEY (cancel_command_id) REFERENCES public.cfa_durable_command(command_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_child_work cfa_durable_child_work_child_submit_command_id_fkey
ALTER TABLE ONLY public.cfa_durable_child_work
    ADD CONSTRAINT cfa_durable_child_work_child_submit_command_id_fkey FOREIGN KEY (child_submit_command_id) REFERENCES public.cfa_durable_command(command_id);

-- FK CONSTRAINT: cfa_durable_child_work cfa_durable_child_work_scope_id_session_id_link_command_id_fkey
ALTER TABLE ONLY public.cfa_durable_child_work
    ADD CONSTRAINT cfa_durable_child_work_scope_id_session_id_link_command_id_fkey FOREIGN KEY (scope_id, session_id, link_command_id) REFERENCES public.cfa_durable_child_link(scope_id, session_id, link_command_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_child_work cfa_durable_child_work_scope_id_session_id_parent_turn_id_fkey
ALTER TABLE ONLY public.cfa_durable_child_work
    ADD CONSTRAINT cfa_durable_child_work_scope_id_session_id_parent_turn_id_fkey FOREIGN KEY (scope_id, session_id, parent_turn_id) REFERENCES public.cfa_durable_submission(scope_id, session_id, turn_id);

-- FK CONSTRAINT: cfa_durable_child_work cfa_durable_child_work_scope_id_session_id_work_command_id_fkey
ALTER TABLE ONLY public.cfa_durable_child_work
    ADD CONSTRAINT cfa_durable_child_work_scope_id_session_id_work_command_id_fkey FOREIGN KEY (scope_id, session_id, work_command_id) REFERENCES public.cfa_durable_command(scope_id, owner_session_id, command_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_command cfa_context_command_target
ALTER TABLE ONLY public.cfa_durable_command
    ADD CONSTRAINT cfa_context_command_target FOREIGN KEY (scope_id, owner_session_id, target_context_command_id) REFERENCES public.cfa_durable_context_work(scope_id, session_id, prepare_command_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_command cfa_durable_command_delivery_run_id_fkey
ALTER TABLE ONLY public.cfa_durable_command
    ADD CONSTRAINT cfa_durable_command_delivery_run_id_fkey FOREIGN KEY (delivery_run_id) REFERENCES public.cf_durable_run(run_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_command cfa_durable_command_scope_id_created_session_id_fkey
ALTER TABLE ONLY public.cfa_durable_command
    ADD CONSTRAINT cfa_durable_command_scope_id_created_session_id_fkey FOREIGN KEY (scope_id, created_session_id) REFERENCES public.cfa_durable_session_head(scope_id, session_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_command cfa_durable_command_scope_id_owner_session_id_scope_ref_fkey
ALTER TABLE ONLY public.cfa_durable_command
    ADD CONSTRAINT cfa_durable_command_scope_id_owner_session_id_scope_ref_fkey FOREIGN KEY (scope_id, owner_session_id, scope_ref) REFERENCES public.cfa_durable_session_head(scope_id, session_id, command_scope_ref);

-- FK CONSTRAINT: cfa_durable_command cfa_durable_command_scope_id_owner_session_id_target_turn__fkey
ALTER TABLE ONLY public.cfa_durable_command
    ADD CONSTRAINT cfa_durable_command_scope_id_owner_session_id_target_turn__fkey FOREIGN KEY (scope_id, owner_session_id, target_turn_id) REFERENCES public.cfa_durable_submission(scope_id, session_id, turn_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_command cfa_durable_command_scope_ref_scope_kind_scope_id_fkey
ALTER TABLE ONLY public.cfa_durable_command
    ADD CONSTRAINT cfa_durable_command_scope_ref_scope_kind_scope_id_fkey FOREIGN KEY (scope_ref, scope_kind, scope_id) REFERENCES public.cfa_durable_scope_identity(scope_ref, scope_kind, scope_id);

-- FK CONSTRAINT: cfa_durable_command cfa_pause_original_cause
ALTER TABLE ONLY public.cfa_durable_command
    ADD CONSTRAINT cfa_pause_original_cause FOREIGN KEY (scope_id, owner_session_id, pause_cause_command_id) REFERENCES public.cfa_durable_command(scope_id, owner_session_id, command_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_command cfa_pause_original_release
ALTER TABLE ONLY public.cfa_durable_command
    ADD CONSTRAINT cfa_pause_original_release FOREIGN KEY (scope_id, owner_session_id, pause_release_command_id) REFERENCES public.cfa_durable_command(scope_id, owner_session_id, command_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_command cfa_response_target
ALTER TABLE ONLY public.cfa_durable_command
    ADD CONSTRAINT cfa_response_target FOREIGN KEY (scope_id, owner_session_id, target_turn_id, target_interaction_id) REFERENCES public.cfa_durable_inbox(scope_id, session_id, turn_id, interaction_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_context_adoption cfa_durable_context_adoption_scope_id_session_id_prepare_c_fkey
ALTER TABLE ONLY public.cfa_durable_context_adoption
    ADD CONSTRAINT cfa_durable_context_adoption_scope_id_session_id_prepare_c_fkey FOREIGN KEY (scope_id, session_id, prepare_command_id) REFERENCES public.cfa_durable_context_work(scope_id, session_id, prepare_command_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_context_adoption cfa_durable_context_adoption_scope_id_session_id_turn_id_r_fkey
ALTER TABLE ONLY public.cfa_durable_context_adoption
    ADD CONSTRAINT cfa_durable_context_adoption_scope_id_session_id_turn_id_r_fkey FOREIGN KEY (scope_id, session_id, turn_id, run_id) REFERENCES public.cfa_durable_admission(scope_id, session_id, turn_id, run_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_context_adoption cfa_durable_context_adoption_tenant_proof_ref_fkey
ALTER TABLE ONLY public.cfa_durable_context_adoption
    ADD CONSTRAINT cfa_durable_context_adoption_tenant_proof_ref_fkey FOREIGN KEY (tenant, proof_ref) REFERENCES public.cfa_durable_content(tenant, digest) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_context_work cfa_durable_context_work_scope_id_session_id_cancel_comman_fkey
ALTER TABLE ONLY public.cfa_durable_context_work
    ADD CONSTRAINT cfa_durable_context_work_scope_id_session_id_cancel_comman_fkey FOREIGN KEY (scope_id, session_id, cancel_command_id) REFERENCES public.cfa_durable_command(scope_id, owner_session_id, command_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_context_work cfa_durable_context_work_scope_id_session_id_origin_turn_i_fkey
ALTER TABLE ONLY public.cfa_durable_context_work
    ADD CONSTRAINT cfa_durable_context_work_scope_id_session_id_origin_turn_i_fkey FOREIGN KEY (scope_id, session_id, origin_turn_id, origin_run_id) REFERENCES public.cfa_durable_admission(scope_id, session_id, turn_id, run_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_context_work cfa_durable_context_work_scope_id_session_id_prepare_comma_fkey
ALTER TABLE ONLY public.cfa_durable_context_work
    ADD CONSTRAINT cfa_durable_context_work_scope_id_session_id_prepare_comma_fkey FOREIGN KEY (scope_id, session_id, prepare_command_id) REFERENCES public.cfa_durable_command(scope_id, owner_session_id, command_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_fork_source_dependency cfa_durable_fork_source_depen_scope_id_source_session_id_s_fkey
ALTER TABLE ONLY public.cfa_durable_fork_source_dependency
    ADD CONSTRAINT cfa_durable_fork_source_depen_scope_id_source_session_id_s_fkey FOREIGN KEY (scope_id, source_session_id, source_scope_ref) REFERENCES public.cfa_durable_session_head(scope_id, session_id, command_scope_ref);

-- FK CONSTRAINT: cfa_durable_fork_source_dependency cfa_durable_fork_source_dependency_scope_id_session_id_fkey
ALTER TABLE ONLY public.cfa_durable_fork_source_dependency
    ADD CONSTRAINT cfa_durable_fork_source_dependency_scope_id_session_id_fkey FOREIGN KEY (scope_id, session_id) REFERENCES public.cfa_durable_session_fork(scope_id, session_id);

-- FK CONSTRAINT: cfa_durable_material_root cfa_durable_material_root_scope_ref_fkey
ALTER TABLE ONLY public.cfa_durable_material_root
    ADD CONSTRAINT cfa_durable_material_root_scope_ref_fkey FOREIGN KEY (scope_ref) REFERENCES public.cfa_durable_scope_identity(scope_ref);

-- FK CONSTRAINT: cfa_durable_material_root cfa_durable_material_root_tenant_digest_fkey
ALTER TABLE ONLY public.cfa_durable_material_root
    ADD CONSTRAINT cfa_durable_material_root_tenant_digest_fkey FOREIGN KEY (tenant, digest) REFERENCES public.cfa_durable_content(tenant, digest);

-- FK CONSTRAINT: cfa_durable_memory_claim cfa_durable_memory_claim_command_id_fkey
ALTER TABLE ONLY public.cfa_durable_memory_claim
    ADD CONSTRAINT cfa_durable_memory_claim_command_id_fkey FOREIGN KEY (command_id) REFERENCES public.cfa_durable_command(command_id);

-- FK CONSTRAINT: cfa_durable_memory_claim cfa_durable_memory_claim_memory_scope_ref_memory_revision_fkey
ALTER TABLE ONLY public.cfa_durable_memory_claim
    ADD CONSTRAINT cfa_durable_memory_claim_memory_scope_ref_memory_revision_fkey FOREIGN KEY (memory_scope_ref, memory_revision) REFERENCES public.cfa_durable_memory_event(memory_scope_ref, memory_revision);

-- FK CONSTRAINT: cfa_durable_memory_claim_head cfa_durable_memory_claim_head_memory_scope_ref_claim_key_c_fkey
ALTER TABLE ONLY public.cfa_durable_memory_claim_head
    ADD CONSTRAINT cfa_durable_memory_claim_head_memory_scope_ref_claim_key_c_fkey FOREIGN KEY (memory_scope_ref, claim_key, claim_revision, material_ref) REFERENCES public.cfa_durable_memory_claim(memory_scope_ref, claim_key, claim_revision, material_ref);

-- FK CONSTRAINT: cfa_durable_memory_event cfa_durable_memory_event_command_scope_ref_command_id_fkey
ALTER TABLE ONLY public.cfa_durable_memory_event
    ADD CONSTRAINT cfa_durable_memory_event_command_scope_ref_command_id_fkey FOREIGN KEY (command_scope_ref, command_id) REFERENCES public.cfa_durable_command(scope_ref, command_id);

-- FK CONSTRAINT: cfa_durable_memory_event cfa_durable_memory_event_memory_scope_ref_scope_id_fkey
ALTER TABLE ONLY public.cfa_durable_memory_event
    ADD CONSTRAINT cfa_durable_memory_event_memory_scope_ref_scope_id_fkey FOREIGN KEY (memory_scope_ref, scope_id) REFERENCES public.cfa_durable_memory_scope(memory_scope_ref, scope_id);

-- FK CONSTRAINT: cfa_durable_memory_event cfa_durable_memory_event_scope_id_session_id_command_id_fkey
ALTER TABLE ONLY public.cfa_durable_memory_event
    ADD CONSTRAINT cfa_durable_memory_event_scope_id_session_id_command_id_fkey FOREIGN KEY (scope_id, session_id, command_id) REFERENCES public.cfa_durable_command(scope_id, owner_session_id, command_id);

-- FK CONSTRAINT: cfa_durable_memory_event cfa_durable_memory_event_scope_id_session_id_fkey
ALTER TABLE ONLY public.cfa_durable_memory_event
    ADD CONSTRAINT cfa_durable_memory_event_scope_id_session_id_fkey FOREIGN KEY (scope_id, session_id) REFERENCES public.cfa_durable_memory_session(scope_id, session_id);

-- FK CONSTRAINT: cfa_durable_memory_scope cfa_durable_memory_scope_memory_scope_ref_identity_kind_sc_fkey
ALTER TABLE ONLY public.cfa_durable_memory_scope
    ADD CONSTRAINT cfa_durable_memory_scope_memory_scope_ref_identity_kind_sc_fkey FOREIGN KEY (memory_scope_ref, identity_kind, scope_id) REFERENCES public.cfa_durable_scope_identity(scope_ref, scope_kind, scope_id);

-- FK CONSTRAINT: cfa_durable_memory_session cfa_durable_memory_session_memory_scope_ref_scope_id_fkey
ALTER TABLE ONLY public.cfa_durable_memory_session
    ADD CONSTRAINT cfa_durable_memory_session_memory_scope_ref_scope_id_fkey FOREIGN KEY (memory_scope_ref, scope_id) REFERENCES public.cfa_durable_memory_scope(memory_scope_ref, scope_id);

-- FK CONSTRAINT: cfa_durable_memory_session cfa_durable_memory_session_scope_id_session_id_fkey
ALTER TABLE ONLY public.cfa_durable_memory_session
    ADD CONSTRAINT cfa_durable_memory_session_scope_id_session_id_fkey FOREIGN KEY (scope_id, session_id) REFERENCES public.cfa_durable_session_head(scope_id, session_id);

-- FK CONSTRAINT: cfa_durable_memory_source cfa_durable_memory_source_memory_scope_ref_memory_revision_fkey
ALTER TABLE ONLY public.cfa_durable_memory_source
    ADD CONSTRAINT cfa_durable_memory_source_memory_scope_ref_memory_revision_fkey FOREIGN KEY (memory_scope_ref, memory_revision) REFERENCES public.cfa_durable_memory_event(memory_scope_ref, memory_revision);

-- FK CONSTRAINT: cfa_durable_memory_source cfa_durable_memory_source_revocation_command_id_fkey
ALTER TABLE ONLY public.cfa_durable_memory_source
    ADD CONSTRAINT cfa_durable_memory_source_revocation_command_id_fkey FOREIGN KEY (revocation_command_id) REFERENCES public.cfa_durable_command(command_id);

-- FK CONSTRAINT: cfa_durable_memory_source_dependency cfa_durable_memory_source_dep_memory_scope_ref_memory_revi_fkey
ALTER TABLE ONLY public.cfa_durable_memory_source_dependency
    ADD CONSTRAINT cfa_durable_memory_source_dep_memory_scope_ref_memory_revi_fkey FOREIGN KEY (memory_scope_ref, memory_revision) REFERENCES public.cfa_durable_memory_event(memory_scope_ref, memory_revision);

-- FK CONSTRAINT: cfa_durable_memory_source_dependency cfa_durable_memory_source_dep_scope_id_source_session_id_s_fkey
ALTER TABLE ONLY public.cfa_durable_memory_source_dependency
    ADD CONSTRAINT cfa_durable_memory_source_dep_scope_id_source_session_id_s_fkey FOREIGN KEY (scope_id, source_session_id, source_scope_ref) REFERENCES public.cfa_durable_session_head(scope_id, session_id, command_scope_ref);

-- FK CONSTRAINT: cfa_durable_parent_scope cfa_durable_parent_scope_parent_scope_ref_identity_kind_sc_fkey
ALTER TABLE ONLY public.cfa_durable_parent_scope
    ADD CONSTRAINT cfa_durable_parent_scope_parent_scope_ref_identity_kind_sc_fkey FOREIGN KEY (parent_scope_ref, identity_kind, scope_id) REFERENCES public.cfa_durable_scope_identity(scope_ref, scope_kind, scope_id);

-- FK CONSTRAINT: cfa_durable_scope_identity cfa_durable_scope_identity_scope_id_fkey
ALTER TABLE ONLY public.cfa_durable_scope_identity
    ADD CONSTRAINT cfa_durable_scope_identity_scope_id_fkey FOREIGN KEY (scope_id) REFERENCES public.cfa_durable_application_domain(scope_id);

-- FK CONSTRAINT: cfa_durable_session_effect_revision cfa_durable_session_effect_re_scope_id_session_id_revision_fkey
ALTER TABLE ONLY public.cfa_durable_session_effect_revision
    ADD CONSTRAINT cfa_durable_session_effect_re_scope_id_session_id_revision_fkey FOREIGN KEY (scope_id, session_id, revision) REFERENCES public.cfa_durable_session_revision_fact(scope_id, session_id, revision) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_session_effect_revision cfa_durable_session_effect_revision_scope_id_session_id_fkey
ALTER TABLE ONLY public.cfa_durable_session_effect_revision
    ADD CONSTRAINT cfa_durable_session_effect_revision_scope_id_session_id_fkey FOREIGN KEY (scope_id, session_id) REFERENCES public.cfa_durable_session_head(scope_id, session_id);

-- FK CONSTRAINT: cfa_durable_session_fork cfa_durable_session_fork_fork_command_id_fkey
ALTER TABLE ONLY public.cfa_durable_session_fork
    ADD CONSTRAINT cfa_durable_session_fork_fork_command_id_fkey FOREIGN KEY (fork_command_id) REFERENCES public.cfa_durable_command(command_id) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_session_fork cfa_durable_session_fork_scope_id_session_id_fkey
ALTER TABLE ONLY public.cfa_durable_session_fork
    ADD CONSTRAINT cfa_durable_session_fork_scope_id_session_id_fkey FOREIGN KEY (scope_id, session_id) REFERENCES public.cfa_durable_session_head(scope_id, session_id);

-- FK CONSTRAINT: cfa_durable_session_fork cfa_durable_session_fork_scope_id_source_session_id_source_fkey
ALTER TABLE ONLY public.cfa_durable_session_fork
    ADD CONSTRAINT cfa_durable_session_fork_scope_id_source_session_id_source_fkey FOREIGN KEY (scope_id, source_session_id, source_scope_ref) REFERENCES public.cfa_durable_session_head(scope_id, session_id, command_scope_ref);

-- FK CONSTRAINT: cfa_durable_session_revision_fact cfa_durable_session_revision_fact_scope_id_session_id_fkey
ALTER TABLE ONLY public.cfa_durable_session_revision_fact
    ADD CONSTRAINT cfa_durable_session_revision_fact_scope_id_session_id_fkey FOREIGN KEY (scope_id, session_id) REFERENCES public.cfa_durable_session_head(scope_id, session_id);

-- FK CONSTRAINT: cfa_durable_session_turn_effect cfa_durable_session_turn_effe_scope_id_session_id_linked_r_fkey
ALTER TABLE ONLY public.cfa_durable_session_turn_effect
    ADD CONSTRAINT cfa_durable_session_turn_effe_scope_id_session_id_linked_r_fkey FOREIGN KEY (scope_id, session_id, linked_revision) REFERENCES public.cfa_durable_session_revision_fact(scope_id, session_id, revision) DEFERRABLE INITIALLY DEFERRED;

-- FK CONSTRAINT: cfa_durable_session_turn_effect cfa_durable_session_turn_effec_scope_id_session_id_turn_id_fkey
ALTER TABLE ONLY public.cfa_durable_session_turn_effect
    ADD CONSTRAINT cfa_durable_session_turn_effec_scope_id_session_id_turn_id_fkey FOREIGN KEY (scope_id, session_id, turn_id) REFERENCES public.cfa_durable_submission(scope_id, session_id, turn_id);

-- FK CONSTRAINT: cfa_release_admission_policy_fact cfa_release_admission_policy_fact_scope_id_fkey
ALTER TABLE ONLY public.cfa_release_admission_policy_fact
    ADD CONSTRAINT cfa_release_admission_policy_fact_scope_id_fkey FOREIGN KEY (scope_id) REFERENCES public.cfa_durable_application_domain(scope_id);

-- FK CONSTRAINT: cfa_release_admission_policy_fact cfa_release_admission_policy_fact_tenant_execution_ref_fkey
ALTER TABLE ONLY public.cfa_release_admission_policy_fact
    ADD CONSTRAINT cfa_release_admission_policy_fact_tenant_execution_ref_fkey FOREIGN KEY (tenant, execution_ref) REFERENCES public.cfa_durable_content(tenant, digest);

-- FK CONSTRAINT: cfa_release_admission_policy_fact cfa_release_admission_policy_fact_tenant_intent_ref_fkey
ALTER TABLE ONLY public.cfa_release_admission_policy_fact
    ADD CONSTRAINT cfa_release_admission_policy_fact_tenant_intent_ref_fkey FOREIGN KEY (tenant, intent_ref) REFERENCES public.cfa_durable_content(tenant, digest) ON DELETE RESTRICT;

-- FK CONSTRAINT: cfa_release_admission_policy_fact cfa_release_admission_policy_fact_tenant_policy_ref_fkey
ALTER TABLE ONLY public.cfa_release_admission_policy_fact
    ADD CONSTRAINT cfa_release_admission_policy_fact_tenant_policy_ref_fkey FOREIGN KEY (tenant, policy_ref) REFERENCES public.cfa_durable_content(tenant, digest) ON DELETE RESTRICT;

-- FK CONSTRAINT: cfa_release_admission_policy_fact cfa_release_admission_policy_fact_tenant_receipt_ref_fkey
ALTER TABLE ONLY public.cfa_release_admission_policy_fact
    ADD CONSTRAINT cfa_release_admission_policy_fact_tenant_receipt_ref_fkey FOREIGN KEY (tenant, receipt_ref) REFERENCES public.cfa_durable_content(tenant, digest) ON DELETE RESTRICT;

-- FK CONSTRAINT: cfa_release_admission_policy_fact cfa_release_admission_policy_fact_tenant_subject_ref_fkey
ALTER TABLE ONLY public.cfa_release_admission_policy_fact
    ADD CONSTRAINT cfa_release_admission_policy_fact_tenant_subject_ref_fkey FOREIGN KEY (tenant, subject_ref) REFERENCES public.cfa_durable_content(tenant, digest);

-- FK CONSTRAINT: cfa_release_admission_policy_head cfa_release_admission_policy__scope_id_execution_revision__fkey
ALTER TABLE ONLY public.cfa_release_admission_policy_head
    ADD CONSTRAINT cfa_release_admission_policy__scope_id_execution_revision__fkey FOREIGN KEY (scope_id, execution_revision, execution_ref) REFERENCES public.cfa_release_admission_policy_fact(scope_id, execution_revision, execution_ref);

-- FK CONSTRAINT: cfa_release_admission_policy_head cfa_release_admission_policy__scope_id_revision_policy_ref_fkey
ALTER TABLE ONLY public.cfa_release_admission_policy_head
    ADD CONSTRAINT cfa_release_admission_policy__scope_id_revision_policy_ref_fkey FOREIGN KEY (scope_id, revision, policy_ref) REFERENCES public.cfa_release_admission_policy_fact(scope_id, revision, policy_ref);

-- FK CONSTRAINT: cfa_release_admission_policy_head cfa_release_admission_policy_head_scope_id_fact_revision_fkey
ALTER TABLE ONLY public.cfa_release_admission_policy_head
    ADD CONSTRAINT cfa_release_admission_policy_head_scope_id_fact_revision_fkey FOREIGN KEY (scope_id, fact_revision) REFERENCES public.cfa_release_admission_policy_fact(scope_id, fact_revision);

-- FK CONSTRAINT: cfa_release_admission_policy_head cfa_release_admission_policy_head_scope_id_fkey
ALTER TABLE ONLY public.cfa_release_admission_policy_head
    ADD CONSTRAINT cfa_release_admission_policy_head_scope_id_fkey FOREIGN KEY (scope_id) REFERENCES public.cfa_durable_application_domain(scope_id);

-- FK CONSTRAINT: cfa_session_effect_item cfa_session_effect_item_snapshot_ref_fkey
ALTER TABLE ONLY public.cfa_session_effect_item
    ADD CONSTRAINT cfa_session_effect_item_snapshot_ref_fkey FOREIGN KEY (snapshot_ref) REFERENCES public.cfa_session_output_snapshot(snapshot_ref) ON DELETE CASCADE;

-- FK CONSTRAINT: cfa_session_effect_material cfa_session_effect_material_scope_id_session_id_turn_id_fkey
ALTER TABLE ONLY public.cfa_session_effect_material
    ADD CONSTRAINT cfa_session_effect_material_scope_id_session_id_turn_id_fkey FOREIGN KEY (scope_id, session_id, turn_id) REFERENCES public.cfa_durable_submission(scope_id, session_id, turn_id);

-- FK CONSTRAINT: cfa_session_effect_material cfa_session_effect_material_scope_ref_digest_fkey
ALTER TABLE ONLY public.cfa_session_effect_material
    ADD CONSTRAINT cfa_session_effect_material_scope_ref_digest_fkey FOREIGN KEY (scope_ref, digest) REFERENCES public.cfa_session_public_material(scope_ref, digest);

-- FK CONSTRAINT: cfa_session_output_item cfa_session_output_item_scope_ref_content_digest_fkey
ALTER TABLE ONLY public.cfa_session_output_item
    ADD CONSTRAINT cfa_session_output_item_scope_ref_content_digest_fkey FOREIGN KEY (scope_ref, content_digest) REFERENCES public.cfa_session_public_material(scope_ref, digest);

-- FK CONSTRAINT: cfa_session_output_item cfa_session_output_item_snapshot_ref_fkey
ALTER TABLE ONLY public.cfa_session_output_item
    ADD CONSTRAINT cfa_session_output_item_snapshot_ref_fkey FOREIGN KEY (snapshot_ref) REFERENCES public.cfa_session_output_snapshot(snapshot_ref) ON DELETE CASCADE;

-- FK CONSTRAINT: cfa_session_output_snapshot cfa_session_output_snapshot_parent_snapshot_ref_fkey
ALTER TABLE ONLY public.cfa_session_output_snapshot
    ADD CONSTRAINT cfa_session_output_snapshot_parent_snapshot_ref_fkey FOREIGN KEY (parent_snapshot_ref) REFERENCES public.cfa_session_view_snapshot(snapshot_ref) ON DELETE CASCADE;

-- FK CONSTRAINT: cfa_session_output_snapshot cfa_session_output_snapshot_scope_id_session_id_turn_id_fkey
ALTER TABLE ONLY public.cfa_session_output_snapshot
    ADD CONSTRAINT cfa_session_output_snapshot_scope_id_session_id_turn_id_fkey FOREIGN KEY (scope_id, session_id, turn_id) REFERENCES public.cfa_durable_submission(scope_id, session_id, turn_id);

-- FK CONSTRAINT: cfa_session_output_snapshot cfa_session_output_snapshot_scope_ref_fkey
ALTER TABLE ONLY public.cfa_session_output_snapshot
    ADD CONSTRAINT cfa_session_output_snapshot_scope_ref_fkey FOREIGN KEY (scope_ref) REFERENCES public.cfa_durable_scope_identity(scope_ref);

-- FK CONSTRAINT: cfa_session_public_material cfa_session_public_material_scope_ref_fkey
ALTER TABLE ONLY public.cfa_session_public_material
    ADD CONSTRAINT cfa_session_public_material_scope_ref_fkey FOREIGN KEY (scope_ref) REFERENCES public.cfa_durable_scope_identity(scope_ref);

-- FK CONSTRAINT: cfa_session_public_material cfa_session_public_material_tenant_digest_fkey
ALTER TABLE ONLY public.cfa_session_public_material
    ADD CONSTRAINT cfa_session_public_material_tenant_digest_fkey FOREIGN KEY (tenant, digest) REFERENCES public.cfa_durable_content(tenant, digest);

-- FK CONSTRAINT: cfa_session_view_page cfa_session_view_page_snapshot_ref_fkey
ALTER TABLE ONLY public.cfa_session_view_page
    ADD CONSTRAINT cfa_session_view_page_snapshot_ref_fkey FOREIGN KEY (snapshot_ref) REFERENCES public.cfa_session_view_snapshot(snapshot_ref) ON DELETE CASCADE;

-- FK CONSTRAINT: cfa_session_view_snapshot cfa_session_view_snapshot_scope_id_session_id_scope_ref_fkey
ALTER TABLE ONLY public.cfa_session_view_snapshot
    ADD CONSTRAINT cfa_session_view_snapshot_scope_id_session_id_scope_ref_fkey FOREIGN KEY (scope_id, session_id, scope_ref) REFERENCES public.cfa_durable_session_head(scope_id, session_id, command_scope_ref);

-- TRIGGER: cfa_durable_admission cfa_admission_configuration_committed
CREATE CONSTRAINT TRIGGER cfa_admission_configuration_committed AFTER INSERT OR UPDATE ON public.cfa_durable_admission DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_turn_configuration_committed();

-- TRIGGER: cfa_durable_admission cfa_admission_configuration_immutable
CREATE TRIGGER cfa_admission_configuration_immutable BEFORE UPDATE ON public.cfa_durable_admission FOR EACH ROW EXECUTE FUNCTION public.cfa_session_configuration_reference_immutable();

-- TRIGGER: cfa_durable_admission cfa_admission_execution_requirement
CREATE CONSTRAINT TRIGGER cfa_admission_execution_requirement AFTER INSERT ON public.cfa_durable_admission DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_admission_execution_requirement();

-- TRIGGER: cfa_durable_admission cfa_admission_publication_immutable
CREATE TRIGGER cfa_admission_publication_immutable BEFORE UPDATE ON public.cfa_durable_admission FOR EACH ROW EXECUTE FUNCTION public.cfa_turn_publication_immutable();

-- TRIGGER: cfa_durable_admission cfa_admission_publication_matches
CREATE CONSTRAINT TRIGGER cfa_admission_publication_matches AFTER INSERT OR UPDATE ON public.cfa_durable_admission DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_turn_publication_matches();

-- TRIGGER: cfa_durable_admission cfa_binding_pair
CREATE CONSTRAINT TRIGGER cfa_binding_pair AFTER INSERT OR UPDATE ON public.cfa_durable_admission DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_session_pair_constraint();

-- TRIGGER: cfa_durable_admission cfa_child_origin_guard
CREATE TRIGGER cfa_child_origin_guard BEFORE UPDATE ON public.cfa_durable_admission FOR EACH ROW EXECUTE FUNCTION public.cfa_child_origin_guard();

-- TRIGGER: cfa_durable_admission cfa_context_origin_guard
CREATE TRIGGER cfa_context_origin_guard BEFORE UPDATE ON public.cfa_durable_admission FOR EACH ROW EXECUTE FUNCTION public.cfa_context_origin_guard();

-- TRIGGER: cfa_durable_admission cfa_pause_admission_committed
CREATE CONSTRAINT TRIGGER cfa_pause_admission_committed AFTER INSERT ON public.cfa_durable_admission DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_pause_turn_committed();

-- TRIGGER: cfa_durable_admission cfa_pause_admission_writer
CREATE TRIGGER cfa_pause_admission_writer BEFORE INSERT OR UPDATE ON public.cfa_durable_admission FOR EACH ROW EXECUTE FUNCTION public.cfa_pause_writer_guard();

ALTER TABLE public.cfa_durable_admission ENABLE ALWAYS TRIGGER cfa_pause_admission_writer;

-- TRIGGER: cfa_durable_child_link cfa_child_link_guard
CREATE TRIGGER cfa_child_link_guard BEFORE DELETE OR UPDATE ON public.cfa_durable_child_link FOR EACH ROW EXECUTE FUNCTION public.cfa_child_projection_guard();

-- TRIGGER: cfa_durable_child_work cfa_child_cancellation_guard
CREATE TRIGGER cfa_child_cancellation_guard BEFORE UPDATE ON public.cfa_durable_child_work FOR EACH ROW EXECUTE FUNCTION public.cfa_child_cancellation_guard();

-- TRIGGER: cfa_durable_child_work cfa_child_cancellation_pair
CREATE CONSTRAINT TRIGGER cfa_child_cancellation_pair AFTER INSERT OR UPDATE ON public.cfa_durable_child_work DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_child_cancellation_pair();

-- TRIGGER: cfa_durable_child_work cfa_child_original_pair
CREATE CONSTRAINT TRIGGER cfa_child_original_pair AFTER INSERT ON public.cfa_durable_child_work DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_child_original_pair();

-- TRIGGER: cfa_durable_child_work cfa_child_work_guard
CREATE TRIGGER cfa_child_work_guard BEFORE DELETE OR UPDATE ON public.cfa_durable_child_work FOR EACH ROW EXECUTE FUNCTION public.cfa_child_projection_guard();

-- TRIGGER: cfa_durable_command cfa_child_command_projection
CREATE CONSTRAINT TRIGGER cfa_child_command_projection AFTER INSERT ON public.cfa_durable_command DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_child_command_projection();

-- TRIGGER: cfa_durable_command cfa_command_configuration_committed
CREATE CONSTRAINT TRIGGER cfa_command_configuration_committed AFTER INSERT ON public.cfa_durable_command DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_session_configuration_committed();

-- TRIGGER: cfa_durable_command cfa_command_configuration_immutable
CREATE TRIGGER cfa_command_configuration_immutable BEFORE UPDATE ON public.cfa_durable_command FOR EACH ROW EXECUTE FUNCTION public.cfa_session_configuration_reference_immutable();

-- TRIGGER: cfa_durable_command cfa_command_target
CREATE CONSTRAINT TRIGGER cfa_command_target AFTER INSERT ON public.cfa_durable_command DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_session_command_target();

-- TRIGGER: cfa_durable_command cfa_context_command_guard
CREATE TRIGGER cfa_context_command_guard BEFORE UPDATE ON public.cfa_durable_command FOR EACH ROW EXECUTE FUNCTION public.cfa_context_command_guard();

-- TRIGGER: cfa_durable_command cfa_context_pair_command
CREATE CONSTRAINT TRIGGER cfa_context_pair_command AFTER INSERT OR UPDATE ON public.cfa_durable_command DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_context_pair();

-- TRIGGER: cfa_durable_command cfa_control_claim_monotone
CREATE TRIGGER cfa_control_claim_monotone BEFORE UPDATE ON public.cfa_durable_command FOR EACH ROW EXECUTE FUNCTION public.cfa_control_claim_guard();

-- TRIGGER: cfa_durable_command cfa_fork_command_pair
CREATE CONSTRAINT TRIGGER cfa_fork_command_pair AFTER INSERT ON public.cfa_durable_command DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_fork_original_pair();

-- TRIGGER: cfa_durable_command cfa_interaction_pair_command
CREATE CONSTRAINT TRIGGER cfa_interaction_pair_command AFTER INSERT OR UPDATE ON public.cfa_durable_command DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_interaction_pair();

-- TRIGGER: cfa_durable_command cfa_memory_command_projection
CREATE CONSTRAINT TRIGGER cfa_memory_command_projection AFTER INSERT ON public.cfa_durable_command DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_memory_command_requires_projection();

-- TRIGGER: cfa_durable_command cfa_pause_command_committed
CREATE CONSTRAINT TRIGGER cfa_pause_command_committed AFTER INSERT OR UPDATE ON public.cfa_durable_command DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_pause_committed();

-- TRIGGER: cfa_durable_command cfa_pause_command_guard
CREATE TRIGGER cfa_pause_command_guard BEFORE UPDATE ON public.cfa_durable_command FOR EACH ROW EXECUTE FUNCTION public.cfa_pause_command_guard();

-- TRIGGER: cfa_durable_command cfa_pause_command_writer
CREATE TRIGGER cfa_pause_command_writer BEFORE INSERT OR UPDATE ON public.cfa_durable_command FOR EACH ROW EXECUTE FUNCTION public.cfa_pause_writer_guard();

ALTER TABLE public.cfa_durable_command ENABLE ALWAYS TRIGGER cfa_pause_command_writer;

-- TRIGGER: cfa_durable_command cfa_registered_command_write_protocol
CREATE TRIGGER cfa_registered_command_write_protocol BEFORE UPDATE ON public.cfa_durable_command FOR EACH ROW EXECUTE FUNCTION public.cfa_registered_command_write_protocol();

-- TRIGGER: cfa_durable_command cfa_session_command_immutable
CREATE TRIGGER cfa_session_command_immutable BEFORE UPDATE ON public.cfa_durable_command FOR EACH ROW EXECUTE FUNCTION public.cfa_session_command_guard();

-- TRIGGER: cfa_durable_context_adoption cfa_context_adoption_immutable
CREATE TRIGGER cfa_context_adoption_immutable BEFORE DELETE OR UPDATE ON public.cfa_durable_context_adoption FOR EACH ROW EXECUTE FUNCTION public.cfa_context_adoption_immutable();

-- TRIGGER: cfa_durable_context_adoption cfa_context_adoption_pair
CREATE CONSTRAINT TRIGGER cfa_context_adoption_pair AFTER INSERT ON public.cfa_durable_context_adoption DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_context_adoption_pair();

-- TRIGGER: cfa_durable_context_adoption cfa_context_adoption_revision_row
CREATE CONSTRAINT TRIGGER cfa_context_adoption_revision_row AFTER INSERT ON public.cfa_durable_context_adoption DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_context_adoption_revision();

-- TRIGGER: cfa_durable_context_adoption cfa_context_adoption_window
CREATE TRIGGER cfa_context_adoption_window BEFORE INSERT ON public.cfa_durable_context_adoption FOR EACH ROW EXECUTE FUNCTION public.cfa_context_adoption_window();

-- TRIGGER: cfa_durable_context_work cfa_context_counts_work
CREATE CONSTRAINT TRIGGER cfa_context_counts_work AFTER INSERT OR UPDATE ON public.cfa_durable_context_work DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_context_counts();

-- TRIGGER: cfa_durable_context_work cfa_context_pair_work
CREATE CONSTRAINT TRIGGER cfa_context_pair_work AFTER INSERT OR UPDATE ON public.cfa_durable_context_work DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_context_pair();

-- TRIGGER: cfa_durable_context_work cfa_context_prepare_window
CREATE TRIGGER cfa_context_prepare_window BEFORE INSERT ON public.cfa_durable_context_work FOR EACH ROW EXECUTE FUNCTION public.cfa_context_prepare_window();

-- TRIGGER: cfa_durable_context_work cfa_context_summary_identity_guard
CREATE TRIGGER cfa_context_summary_identity_guard BEFORE UPDATE ON public.cfa_durable_context_work FOR EACH ROW EXECUTE FUNCTION public.cfa_context_summary_identity_guard();

-- TRIGGER: cfa_durable_context_work cfa_context_work_guard
CREATE TRIGGER cfa_context_work_guard BEFORE UPDATE ON public.cfa_durable_context_work FOR EACH ROW EXECUTE FUNCTION public.cfa_context_work_guard();

-- TRIGGER: cfa_durable_fork_source_dependency cfa_fork_dependency_immutable
CREATE TRIGGER cfa_fork_dependency_immutable BEFORE DELETE OR UPDATE ON public.cfa_durable_fork_source_dependency FOR EACH ROW EXECUTE FUNCTION public.cfa_fork_immutable();

-- TRIGGER: cfa_durable_inbox cfa_child_inbox_immutable
CREATE TRIGGER cfa_child_inbox_immutable BEFORE UPDATE ON public.cfa_durable_inbox FOR EACH ROW EXECUTE FUNCTION public.cfa_child_inbox_guard();

-- TRIGGER: cfa_durable_inbox cfa_child_inbox_pair
CREATE CONSTRAINT TRIGGER cfa_child_inbox_pair AFTER INSERT OR UPDATE ON public.cfa_durable_inbox DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_child_inbox_pair();

-- TRIGGER: cfa_durable_inbox cfa_context_inbox_immutable
CREATE TRIGGER cfa_context_inbox_immutable BEFORE UPDATE ON public.cfa_durable_inbox FOR EACH ROW EXECUTE FUNCTION public.cfa_context_inbox_guard();

-- TRIGGER: cfa_durable_inbox cfa_context_inbox_pair
CREATE CONSTRAINT TRIGGER cfa_context_inbox_pair AFTER INSERT OR UPDATE ON public.cfa_durable_inbox DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_context_inbox_pair();

-- TRIGGER: cfa_durable_inbox cfa_interaction_monotone
CREATE TRIGGER cfa_interaction_monotone BEFORE UPDATE ON public.cfa_durable_inbox FOR EACH ROW EXECUTE FUNCTION public.cfa_interaction_guard();

-- TRIGGER: cfa_durable_inbox cfa_interaction_pair_inbox
CREATE CONSTRAINT TRIGGER cfa_interaction_pair_inbox AFTER INSERT OR UPDATE ON public.cfa_durable_inbox DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_interaction_pair();

-- TRIGGER: cfa_durable_memory_claim cfa_memory_claim_immutable
CREATE TRIGGER cfa_memory_claim_immutable BEFORE DELETE OR UPDATE ON public.cfa_durable_memory_claim FOR EACH ROW EXECUTE FUNCTION public.cfa_durable_fact_immutable();

-- TRIGGER: cfa_durable_memory_claim_head cfa_memory_claim_head_guard
CREATE TRIGGER cfa_memory_claim_head_guard BEFORE DELETE OR UPDATE ON public.cfa_durable_memory_claim_head FOR EACH ROW EXECUTE FUNCTION public.cfa_memory_projection_guard();

-- TRIGGER: cfa_durable_memory_event cfa_memory_event_immutable
CREATE TRIGGER cfa_memory_event_immutable BEFORE DELETE OR UPDATE ON public.cfa_durable_memory_event FOR EACH ROW EXECUTE FUNCTION public.cfa_durable_fact_immutable();

-- TRIGGER: cfa_durable_memory_event cfa_memory_original_command
CREATE CONSTRAINT TRIGGER cfa_memory_original_command AFTER INSERT ON public.cfa_durable_memory_event DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_memory_original_command_guard();

-- TRIGGER: cfa_durable_memory_scope cfa_memory_scope_guard
CREATE TRIGGER cfa_memory_scope_guard BEFORE DELETE OR UPDATE ON public.cfa_durable_memory_scope FOR EACH ROW EXECUTE FUNCTION public.cfa_memory_projection_guard();

-- TRIGGER: cfa_durable_memory_session cfa_memory_binding_original
CREATE TRIGGER cfa_memory_binding_original BEFORE INSERT ON public.cfa_durable_memory_session FOR EACH ROW EXECUTE FUNCTION public.cfa_memory_binding_guard();

-- TRIGGER: cfa_durable_memory_session cfa_memory_session_guard
CREATE TRIGGER cfa_memory_session_guard BEFORE DELETE OR UPDATE ON public.cfa_durable_memory_session FOR EACH ROW EXECUTE FUNCTION public.cfa_memory_projection_guard();

-- TRIGGER: cfa_durable_memory_source cfa_memory_source_guard
CREATE TRIGGER cfa_memory_source_guard BEFORE DELETE OR UPDATE ON public.cfa_durable_memory_source FOR EACH ROW EXECUTE FUNCTION public.cfa_memory_projection_guard();

-- TRIGGER: cfa_durable_memory_source_dependency cfa_memory_dependency_immutable
CREATE TRIGGER cfa_memory_dependency_immutable BEFORE DELETE OR UPDATE ON public.cfa_durable_memory_source_dependency FOR EACH ROW EXECUTE FUNCTION public.cfa_durable_fact_immutable();

-- TRIGGER: cfa_durable_memory_source_dependency cfa_memory_dependency_source
CREATE TRIGGER cfa_memory_dependency_source BEFORE INSERT ON public.cfa_durable_memory_source_dependency FOR EACH ROW EXECUTE FUNCTION public.cfa_memory_dependency_original();

-- TRIGGER: cfa_durable_receipt cfa_adopted_result_immutable
CREATE TRIGGER cfa_adopted_result_immutable BEFORE DELETE OR UPDATE ON public.cfa_durable_receipt FOR EACH ROW EXECUTE FUNCTION public.cfa_adopted_result_immutable();

-- TRIGGER: cfa_durable_scope_identity cfa_session_identity_immutable
CREATE TRIGGER cfa_session_identity_immutable BEFORE UPDATE ON public.cfa_durable_scope_identity FOR EACH ROW EXECUTE FUNCTION public.cfa_session_identity_guard();

-- TRIGGER: cfa_durable_session_effect_revision cfa_session_effect_append_only
CREATE TRIGGER cfa_session_effect_append_only BEFORE DELETE OR UPDATE ON public.cfa_durable_session_effect_revision FOR EACH ROW EXECUTE FUNCTION public.cfa_durable_fact_immutable();

-- TRIGGER: cfa_durable_session_fork cfa_fork_immutable
CREATE TRIGGER cfa_fork_immutable BEFORE DELETE OR UPDATE ON public.cfa_durable_session_fork FOR EACH ROW EXECUTE FUNCTION public.cfa_fork_immutable();

-- TRIGGER: cfa_durable_session_fork cfa_fork_pair
CREATE CONSTRAINT TRIGGER cfa_fork_pair AFTER INSERT ON public.cfa_durable_session_fork DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_fork_original_pair();

-- TRIGGER: cfa_durable_session_head cfa_child_head_guard
CREATE TRIGGER cfa_child_head_guard BEFORE UPDATE ON public.cfa_durable_session_head FOR EACH ROW EXECUTE FUNCTION public.cfa_child_head_guard();

-- TRIGGER: cfa_durable_session_head cfa_context_adoption_revision_head
CREATE CONSTRAINT TRIGGER cfa_context_adoption_revision_head AFTER INSERT OR UPDATE ON public.cfa_durable_session_head DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_context_adoption_revision();

-- TRIGGER: cfa_durable_session_head cfa_context_counts_head
CREATE CONSTRAINT TRIGGER cfa_context_counts_head AFTER INSERT OR UPDATE ON public.cfa_durable_session_head DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_context_counts();

-- TRIGGER: cfa_durable_session_head cfa_context_head_guard
CREATE TRIGGER cfa_context_head_guard BEFORE UPDATE ON public.cfa_durable_session_head FOR EACH ROW EXECUTE FUNCTION public.cfa_context_head_guard();

-- TRIGGER: cfa_durable_session_head cfa_execution_registration_immutable
CREATE TRIGGER cfa_execution_registration_immutable BEFORE UPDATE ON public.cfa_durable_session_head FOR EACH ROW EXECUTE FUNCTION public.cfa_execution_registration_immutable();

-- TRIGGER: cfa_durable_session_head cfa_execution_registration_root
CREATE CONSTRAINT TRIGGER cfa_execution_registration_root AFTER INSERT ON public.cfa_durable_session_head DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_execution_registration_root();

-- TRIGGER: cfa_durable_session_head cfa_pause_head_committed
CREATE CONSTRAINT TRIGGER cfa_pause_head_committed AFTER INSERT OR UPDATE ON public.cfa_durable_session_head DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_pause_committed();

-- TRIGGER: cfa_durable_session_head cfa_pause_head_guard
CREATE TRIGGER cfa_pause_head_guard BEFORE INSERT OR UPDATE ON public.cfa_durable_session_head FOR EACH ROW EXECUTE FUNCTION public.cfa_pause_head_guard();

-- TRIGGER: cfa_durable_session_head cfa_pause_head_writer
CREATE TRIGGER cfa_pause_head_writer BEFORE INSERT OR UPDATE ON public.cfa_durable_session_head FOR EACH ROW EXECUTE FUNCTION public.cfa_pause_writer_guard();

ALTER TABLE public.cfa_durable_session_head ENABLE ALWAYS TRIGGER cfa_pause_head_writer;

-- TRIGGER: cfa_durable_session_head cfa_session_binding_immutable
CREATE TRIGGER cfa_session_binding_immutable BEFORE UPDATE ON public.cfa_durable_session_head FOR EACH ROW EXECUTE FUNCTION public.cfa_session_binding_immutable();

-- TRIGGER: cfa_durable_session_head cfa_session_binding_root
CREATE CONSTRAINT TRIGGER cfa_session_binding_root AFTER INSERT ON public.cfa_durable_session_head DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_session_binding_root();

-- TRIGGER: cfa_durable_session_head cfa_session_configuration_committed
CREATE CONSTRAINT TRIGGER cfa_session_configuration_committed AFTER INSERT OR UPDATE ON public.cfa_durable_session_head DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_session_configuration_committed();

-- TRIGGER: cfa_durable_session_head cfa_session_configuration_guard
CREATE TRIGGER cfa_session_configuration_guard BEFORE INSERT OR UPDATE ON public.cfa_durable_session_head FOR EACH ROW EXECUTE FUNCTION public.cfa_session_configuration_guard();

-- TRIGGER: cfa_durable_session_head cfa_session_creation_policy_immutable
CREATE TRIGGER cfa_session_creation_policy_immutable BEFORE UPDATE ON public.cfa_durable_session_head FOR EACH ROW EXECUTE FUNCTION public.cfa_session_creation_policy_immutable();

-- TRIGGER: cfa_durable_session_head cfa_session_creation_policy_root
CREATE CONSTRAINT TRIGGER cfa_session_creation_policy_root AFTER INSERT ON public.cfa_durable_session_head DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_session_creation_policy_root();

-- TRIGGER: cfa_durable_session_head cfa_session_head_monotone
CREATE TRIGGER cfa_session_head_monotone BEFORE UPDATE ON public.cfa_durable_session_head FOR EACH ROW EXECUTE FUNCTION public.cfa_session_head_guard();

-- TRIGGER: cfa_durable_session_head cfa_session_observation_key_guard
CREATE TRIGGER cfa_session_observation_key_guard BEFORE UPDATE ON public.cfa_durable_session_head FOR EACH ROW EXECUTE FUNCTION public.cfa_session_observation_key_guard();

-- TRIGGER: cfa_durable_session_revision_fact cfa_session_revision_append_only
CREATE TRIGGER cfa_session_revision_append_only BEFORE DELETE OR UPDATE ON public.cfa_durable_session_revision_fact FOR EACH ROW EXECUTE FUNCTION public.cfa_durable_fact_immutable();

-- TRIGGER: cfa_durable_session_turn_effect cfa_session_turn_effect_append_only
CREATE TRIGGER cfa_session_turn_effect_append_only BEFORE DELETE OR UPDATE ON public.cfa_durable_session_turn_effect FOR EACH ROW EXECUTE FUNCTION public.cfa_durable_fact_immutable();

-- TRIGGER: cfa_durable_submission cfa_child_terminal_selection_guard
CREATE TRIGGER cfa_child_terminal_selection_guard BEFORE UPDATE ON public.cfa_durable_submission FOR EACH ROW EXECUTE FUNCTION public.cfa_child_terminal_selection_guard();

-- TRIGGER: cfa_durable_submission cfa_child_turn_guard
CREATE TRIGGER cfa_child_turn_guard BEFORE UPDATE ON public.cfa_durable_submission FOR EACH ROW EXECUTE FUNCTION public.cfa_child_turn_guard();

-- TRIGGER: cfa_durable_submission cfa_pause_submission_writer
CREATE TRIGGER cfa_pause_submission_writer BEFORE INSERT OR UPDATE ON public.cfa_durable_submission FOR EACH ROW EXECUTE FUNCTION public.cfa_pause_writer_guard();

ALTER TABLE public.cfa_durable_submission ENABLE ALWAYS TRIGGER cfa_pause_submission_writer;

-- TRIGGER: cfa_durable_submission cfa_pause_turn_committed
CREATE CONSTRAINT TRIGGER cfa_pause_turn_committed AFTER INSERT OR UPDATE ON public.cfa_durable_submission DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_pause_turn_committed();

-- TRIGGER: cfa_durable_submission cfa_session_turn_immutable
CREATE TRIGGER cfa_session_turn_immutable BEFORE UPDATE ON public.cfa_durable_submission FOR EACH ROW EXECUTE FUNCTION public.cfa_session_turn_guard();

-- TRIGGER: cfa_durable_submission cfa_submission_configuration_committed
CREATE CONSTRAINT TRIGGER cfa_submission_configuration_committed AFTER INSERT OR UPDATE ON public.cfa_durable_submission DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_turn_configuration_committed();

-- TRIGGER: cfa_durable_submission cfa_submission_configuration_cut
CREATE TRIGGER cfa_submission_configuration_cut BEFORE INSERT ON public.cfa_durable_submission FOR EACH ROW EXECUTE FUNCTION public.cfa_submission_configuration_cut();

-- TRIGGER: cfa_durable_submission cfa_submission_configuration_immutable
CREATE TRIGGER cfa_submission_configuration_immutable BEFORE UPDATE ON public.cfa_durable_submission FOR EACH ROW EXECUTE FUNCTION public.cfa_session_configuration_reference_immutable();

-- TRIGGER: cfa_durable_submission cfa_submission_publication_immutable
CREATE TRIGGER cfa_submission_publication_immutable BEFORE UPDATE ON public.cfa_durable_submission FOR EACH ROW EXECUTE FUNCTION public.cfa_turn_publication_immutable();

-- TRIGGER: cfa_durable_submission cfa_submission_publication_matches
CREATE CONSTRAINT TRIGGER cfa_submission_publication_matches AFTER INSERT OR UPDATE ON public.cfa_durable_submission DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_turn_publication_matches();

-- TRIGGER: cfa_durable_submission cfa_turn_pair
CREATE CONSTRAINT TRIGGER cfa_turn_pair AFTER INSERT OR UPDATE ON public.cfa_durable_submission DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_session_pair_constraint();

-- TRIGGER: cfa_release_admission_policy_fact cfa_release_policy_fact_committed
CREATE CONSTRAINT TRIGGER cfa_release_policy_fact_committed AFTER INSERT ON public.cfa_release_admission_policy_fact DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION public.cfa_release_policy_fact_committed();

-- TRIGGER: cfa_release_admission_policy_fact cfa_release_policy_fact_guard
CREATE TRIGGER cfa_release_policy_fact_guard BEFORE INSERT OR DELETE OR UPDATE ON public.cfa_release_admission_policy_fact FOR EACH ROW EXECUTE FUNCTION public.cfa_release_policy_fact_guard();

-- TRIGGER: cfa_release_admission_policy_head cfa_release_policy_head_guard
CREATE TRIGGER cfa_release_policy_head_guard BEFORE INSERT OR DELETE OR UPDATE ON public.cfa_release_admission_policy_head FOR EACH ROW EXECUTE FUNCTION public.cfa_release_policy_head_guard();

-- TRIGGER: cfa_session_effect_item cfa_effect_item_immutable
CREATE TRIGGER cfa_effect_item_immutable BEFORE UPDATE ON public.cfa_session_effect_item FOR EACH ROW EXECUTE FUNCTION public.cfa_durable_fact_immutable();

-- TRIGGER: cfa_session_effect_material cfa_effect_material_immutable
CREATE TRIGGER cfa_effect_material_immutable BEFORE DELETE OR UPDATE ON public.cfa_session_effect_material FOR EACH ROW EXECUTE FUNCTION public.cfa_durable_fact_immutable();

-- TRIGGER: cfa_session_output_item cfa_output_item_immutable
CREATE TRIGGER cfa_output_item_immutable BEFORE UPDATE ON public.cfa_session_output_item FOR EACH ROW EXECUTE FUNCTION public.cfa_durable_fact_immutable();

-- TRIGGER: cfa_session_public_material cfa_public_material_immutable
CREATE TRIGGER cfa_public_material_immutable BEFORE DELETE OR UPDATE ON public.cfa_session_public_material FOR EACH ROW EXECUTE FUNCTION public.cfa_durable_fact_immutable();

-- TRIGGER: cfa_session_view_page cfa_view_page_immutable
CREATE TRIGGER cfa_view_page_immutable BEFORE UPDATE ON public.cfa_session_view_page FOR EACH ROW EXECUTE FUNCTION public.cfa_durable_fact_immutable();
