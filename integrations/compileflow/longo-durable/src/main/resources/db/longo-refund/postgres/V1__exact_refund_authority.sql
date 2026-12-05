-- First-party bounded business adapter, installed only in the target business database.
-- It is independent of CF/Longo execution schemas. Bootstrap the authority guard and
-- initial administrator out of band. Application callers use the guarded adapter;
-- deployment must restrict direct table writes before advertising strong qualification.
CREATE SCHEMA cfa_refund;
CREATE DOMAIN cfa_refund.opaque AS text COLLATE "C"
    CHECK (length(VALUE) BETWEEN 1 AND 256 AND VALUE !~ '[^A-Za-z0-9._~-]');
CREATE DOMAIN cfa_refund.digest AS text COLLATE "C"
    CHECK (length(VALUE)=71 AND left(VALUE,7)='sha256:' AND substring(VALUE FROM 8) !~ '[^0-9a-f]');

CREATE TABLE cfa_refund.security_guard (
    authority_id cfa_refund.opaque NOT NULL,
    tenant_id cfa_refund.opaque NOT NULL,
    application_id cfa_refund.opaque NOT NULL,
    security_revision bigint NOT NULL CHECK (security_revision >= 0),
    PRIMARY KEY (authority_id,tenant_id,application_id)
);
CREATE TABLE cfa_refund.permission_grant (
    authority_id cfa_refund.opaque NOT NULL,
    tenant_id cfa_refund.opaque NOT NULL,
    application_id cfa_refund.opaque NOT NULL,
    issuer_id cfa_refund.opaque NOT NULL,
    subject_id cfa_refund.opaque NOT NULL,
    subject_kind text NOT NULL CHECK (subject_kind IN ('HUMAN','SERVICE')),
    action text NOT NULL CHECK (action IN ('TARGET_ADMIN','TARGET_EXECUTE','TARGET_RECONCILE',
        'TARGET_REGISTER_APPROVAL','REFUND_REQUEST','REFUND_APPROVE','REFUND_DISCLOSE')),
    account_id cfa_refund.opaque NOT NULL,
    currency text NOT NULL CHECK (currency='CNY'),
    amount_limit bigint CHECK (amount_limit > 0),
    enabled boolean NOT NULL,
    PRIMARY KEY (authority_id,tenant_id,application_id,issuer_id,subject_id,subject_kind,action,account_id,currency),
    FOREIGN KEY (authority_id,tenant_id,application_id) REFERENCES cfa_refund.security_guard,
    CHECK (action NOT IN ('REFUND_REQUEST','REFUND_APPROVE') OR amount_limit IS NOT NULL)
);
CREATE TABLE cfa_refund.refund_request (
    authority_id cfa_refund.opaque NOT NULL,
    tenant_id cfa_refund.opaque NOT NULL,
    application_id cfa_refund.opaque NOT NULL,
    operation_namespace cfa_refund.opaque NOT NULL,
    request_id cfa_refund.opaque NOT NULL,
    issuer_id cfa_refund.opaque NOT NULL,
    subject_id cfa_refund.opaque NOT NULL,
    subject_kind text NOT NULL CHECK (subject_kind IN ('HUMAN','SERVICE')),
    account_id cfa_refund.opaque NOT NULL,
    order_id cfa_refund.opaque NOT NULL,
    amount_minor bigint NOT NULL CHECK (amount_minor>0),
    currency text NOT NULL CHECK (currency='CNY'),
    expected_order_version bigint NOT NULL CHECK (expected_order_version>=0),
    PRIMARY KEY (authority_id,tenant_id,application_id,operation_namespace,request_id),
    FOREIGN KEY (authority_id,tenant_id,application_id) REFERENCES cfa_refund.security_guard
);
CREATE TABLE cfa_refund.approval_registry (
    authority_id cfa_refund.opaque NOT NULL,
    tenant_id cfa_refund.opaque NOT NULL,
    application_id cfa_refund.opaque NOT NULL,
    approval_ref cfa_refund.digest NOT NULL,
    prepared_ref cfa_refund.digest NOT NULL,
    approver_issuer cfa_refund.opaque NOT NULL,
    approver_subject cfa_refund.opaque NOT NULL,
    approver_kind text NOT NULL CHECK (approver_kind IN ('HUMAN','SERVICE')),
    wait_observed_at timestamptz(6) NOT NULL,
    expires_at timestamptz(6) NOT NULL,
    revoked_at timestamptz(6),
    source_authority_id cfa_refund.opaque NOT NULL,
    source_scope cfa_refund.opaque NOT NULL,
    source_command_id cfa_refund.opaque NOT NULL,
    approval_bytes bytea NOT NULL CHECK (octet_length(approval_bytes) BETWEEN 21 AND 266240),
    PRIMARY KEY (authority_id,tenant_id,application_id,approval_ref),
    FOREIGN KEY (authority_id,tenant_id,application_id) REFERENCES cfa_refund.security_guard
);
CREATE TABLE cfa_refund.orders (
    authority_id cfa_refund.opaque NOT NULL,
    tenant_id cfa_refund.opaque NOT NULL,
    application_id cfa_refund.opaque NOT NULL,
    account_id cfa_refund.opaque NOT NULL,
    order_id cfa_refund.opaque NOT NULL,
    currency text NOT NULL CHECK (currency='CNY'),
    refundable_minor bigint NOT NULL CHECK (refundable_minor>=0),
    version bigint NOT NULL CHECK (version>=0),
    PRIMARY KEY (authority_id,tenant_id,application_id,account_id,order_id),
    FOREIGN KEY (authority_id,tenant_id,application_id) REFERENCES cfa_refund.security_guard
);
CREATE TABLE cfa_refund.refund_receipt (
    authority_id cfa_refund.opaque NOT NULL,
    tenant_id cfa_refund.opaque NOT NULL,
    application_id cfa_refund.opaque NOT NULL,
    operation_namespace cfa_refund.opaque NOT NULL,
    business_key cfa_refund.opaque NOT NULL,
    account_id cfa_refund.opaque NOT NULL,
    resource_id cfa_refund.opaque NOT NULL,
    resource_namespace cfa_refund.opaque NOT NULL,
    intent_ref cfa_refund.digest NOT NULL,
    state text NOT NULL CHECK (state IN ('PREPARING','COMMITTED')),
    prepared_ref cfa_refund.digest,
    approval_ref cfa_refund.digest,
    dispatch_ref cfa_refund.digest,
    dispatch_bytes bytea CHECK (octet_length(dispatch_bytes) BETWEEN 21 AND 266240),
    result_ref cfa_refund.digest,
    result_bytes bytea CHECK (octet_length(result_bytes) BETWEEN 21 AND 266240),
    receipt_ref cfa_refund.digest,
    receipt_bytes bytea CHECK (octet_length(receipt_bytes) BETWEEN 21 AND 266240),
    PRIMARY KEY (authority_id,tenant_id,application_id,operation_namespace,business_key),
    FOREIGN KEY (authority_id,tenant_id,application_id) REFERENCES cfa_refund.security_guard,
    CHECK ((state='PREPARING' AND prepared_ref IS NULL AND approval_ref IS NULL AND dispatch_ref IS NULL
        AND dispatch_bytes IS NULL AND result_ref IS NULL AND result_bytes IS NULL AND receipt_ref IS NULL AND receipt_bytes IS NULL)
        OR (state='COMMITTED' AND prepared_ref IS NOT NULL AND approval_ref IS NOT NULL AND dispatch_ref IS NOT NULL
        AND dispatch_bytes IS NOT NULL AND result_ref IS NOT NULL AND result_bytes IS NOT NULL
        AND receipt_ref IS NOT NULL AND receipt_bytes IS NOT NULL))
);
CREATE TABLE cfa_refund.refund (
    authority_id cfa_refund.opaque NOT NULL,
    tenant_id cfa_refund.opaque NOT NULL,
    application_id cfa_refund.opaque NOT NULL,
    operation_namespace cfa_refund.opaque NOT NULL,
    business_key cfa_refund.opaque NOT NULL,
    account_id cfa_refund.opaque NOT NULL,
    order_id cfa_refund.opaque NOT NULL,
    refund_id cfa_refund.opaque NOT NULL,
    amount_minor bigint NOT NULL CHECK (amount_minor>0),
    currency text NOT NULL CHECK (currency='CNY'),
    prepared_ref cfa_refund.digest NOT NULL,
    approval_ref cfa_refund.digest NOT NULL,
    PRIMARY KEY (authority_id,tenant_id,application_id,operation_namespace,business_key),
    FOREIGN KEY (authority_id,tenant_id,application_id,operation_namespace,business_key)
        REFERENCES cfa_refund.refund_receipt,
    FOREIGN KEY (authority_id,tenant_id,application_id,account_id,order_id) REFERENCES cfa_refund.orders
);
CREATE FUNCTION cfa_refund.reject_changes() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'Original business facts are immutable'; END;
$$;
CREATE TRIGGER immutable_request BEFORE UPDATE OR DELETE ON cfa_refund.refund_request
    FOR EACH ROW EXECUTE FUNCTION cfa_refund.reject_changes();
CREATE TRIGGER immutable_refund BEFORE UPDATE OR DELETE ON cfa_refund.refund
    FOR EACH ROW EXECUTE FUNCTION cfa_refund.reject_changes();
CREATE FUNCTION cfa_refund.guard_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='DELETE' OR OLD.state='COMMITTED' OR
       (to_jsonb(OLD)-ARRAY['state','prepared_ref','approval_ref','dispatch_ref','dispatch_bytes',
        'result_ref','result_bytes','receipt_ref','receipt_bytes']) IS DISTINCT FROM
       (to_jsonb(NEW)-ARRAY['state','prepared_ref','approval_ref','dispatch_ref','dispatch_bytes',
        'result_ref','result_bytes','receipt_ref','receipt_bytes']) THEN
        RAISE EXCEPTION 'Original receipt identity or confirmed bytes cannot change';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER immutable_receipt BEFORE UPDATE OR DELETE ON cfa_refund.refund_receipt
    FOR EACH ROW EXECUTE FUNCTION cfa_refund.guard_receipt();
CREATE FUNCTION cfa_refund.require_committed_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM cfa_refund.refund_receipt WHERE authority_id=NEW.authority_id
        AND tenant_id=NEW.tenant_id AND application_id=NEW.application_id
        AND operation_namespace=NEW.operation_namespace AND business_key=NEW.business_key AND state<>'COMMITTED') THEN
        RAISE EXCEPTION 'PREPARING receipt may not survive its transaction';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER committed_receipt AFTER INSERT OR UPDATE ON cfa_refund.refund_receipt
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION cfa_refund.require_committed_receipt();
CREATE FUNCTION cfa_refund.guard_approval() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='DELETE' OR (to_jsonb(OLD)-'revoked_at') IS DISTINCT FROM (to_jsonb(NEW)-'revoked_at')
        OR OLD.revoked_at IS NOT NULL THEN
        RAISE EXCEPTION 'Original approval and revocation are immutable';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER immutable_approval BEFORE UPDATE OR DELETE ON cfa_refund.approval_registry
    FOR EACH ROW EXECUTE FUNCTION cfa_refund.guard_approval();
