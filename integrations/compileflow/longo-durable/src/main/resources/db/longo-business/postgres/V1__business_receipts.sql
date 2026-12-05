-- Optional application-owned reference authority. Install in the business database,
-- not by the CompileFlow kernel migration runner. Retain receipts for the business key lifetime.
CREATE TABLE cfa_business_resource (
    scope varchar(256) NOT NULL,
    resource_key varchar(256) NOT NULL,
    PRIMARY KEY (scope, resource_key)
);
CREATE TABLE cfa_business_receipt (
    scope varchar(256) NOT NULL,
    business_key varchar(256) NOT NULL,
    resource_key varchar(256) NOT NULL,
    intent_digest char(64) NOT NULL CHECK (intent_digest ~ '^[0-9a-f]{64}$'),
    result_text text,
    receipt_json text,
    receipt_digest char(64) CHECK (receipt_digest ~ '^[0-9a-f]{64}$'),
    retry_until timestamptz,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (scope, business_key),
    FOREIGN KEY (scope, resource_key) REFERENCES cfa_business_resource(scope, resource_key),
    CHECK (result_text IS NULL OR octet_length(result_text) <= 1048576),
    CHECK ((receipt_json IS NULL) = (receipt_digest IS NULL)),
    CHECK (receipt_json IS NULL OR (result_text IS NOT NULL AND octet_length(receipt_json) <= 262144))
);
CREATE INDEX cfa_business_unresolved_resource ON cfa_business_receipt(scope, resource_key)
    WHERE result_text IS NULL;
CREATE FUNCTION cfa_business_receipt_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' OR NEW.scope IS DISTINCT FROM OLD.scope
       OR NEW.business_key IS DISTINCT FROM OLD.business_key
       OR NEW.resource_key IS DISTINCT FROM OLD.resource_key
       OR NEW.intent_digest IS DISTINCT FROM OLD.intent_digest
       OR NEW.created_at IS DISTINCT FROM OLD.created_at
       OR NEW.retry_until IS DISTINCT FROM OLD.retry_until
       OR (OLD.result_text IS NOT NULL AND (NEW.result_text IS DISTINCT FROM OLD.result_text
           OR NEW.receipt_json IS DISTINCT FROM OLD.receipt_json OR NEW.receipt_digest IS DISTINCT FROM OLD.receipt_digest)) THEN
        RAISE EXCEPTION 'business receipt identity and accepted result are immutable';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER cfa_business_receipt_guard BEFORE UPDATE OR DELETE ON cfa_business_receipt
    FOR EACH ROW EXECUTE FUNCTION cfa_business_receipt_immutable();
-- Independently verified, mutually exclusive terminal proofs from this business authority.
-- Read observations must not be inserted here. The first accepted receipt remains immutable.
CREATE TABLE cfa_business_result_proof (
    scope varchar(256) NOT NULL,
    business_key varchar(256) NOT NULL,
    proof_digest char(64) NOT NULL CHECK (proof_digest ~ '^[0-9a-f]{64}$'),
    result_text text NOT NULL CHECK (octet_length(result_text) <= 1048576),
    receipt_json text CHECK (receipt_json IS NULL OR octet_length(receipt_json) <= 262144),
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (scope, business_key, proof_digest),
    FOREIGN KEY (scope, business_key) REFERENCES cfa_business_receipt(scope, business_key)
);
CREATE FUNCTION cfa_business_proof_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'Business proofs are append-only'; END;
$$;
CREATE TRIGGER cfa_business_proof_guard BEFORE UPDATE OR DELETE ON cfa_business_result_proof
    FOR EACH ROW EXECUTE FUNCTION cfa_business_proof_immutable();
