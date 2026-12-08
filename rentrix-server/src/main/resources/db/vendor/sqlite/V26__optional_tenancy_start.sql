-- =============================================================================
-- A tenancy's dates are optional (landlord-adds-tenant LT-12, D-176): an owner
-- may add a tenant without a move-in date, shown "Dates not given". The CHECK
-- ck_tenancies_dates already lets a NULL start through. SQLite cannot drop NOT
-- NULL in place, so tenancies is rebuilt as V12 did: foreign keys off, new
-- table, copy, drop, rename, indexes, foreign keys on. The columns are V12's
-- plus V25's tenant contact columns, unchanged but for start_date. Runs outside
-- Flyway's transaction (V26__optional_tenancy_start.sql.conf).
-- =============================================================================
PRAGMA foreign_keys = OFF;
SAVEPOINT optional_tenancy_start;

CREATE TABLE tenancies_v25 (
    id                      BIGINT            NOT NULL,
    public_id               CHAR(36)          NOT NULL,
    property_id             BIGINT            NOT NULL,
    landlord_id             BIGINT            NOT NULL,
    -- null while a landlord-initiated invite waits for a tenant without an account
    tenant_id               BIGINT,
    -- null when the owner did not give the move-in date (LT-12)
    start_date              DATE,
    end_date                DATE,
    -- null when the tenant did not share the rent
    initial_rent_inr        BIGINT,
    deposit_inr             BIGINT,
    deposit_refunded_inr    BIGINT,
    status                  VARCHAR(24)       NOT NULL,
    initiated_by            VARCHAR(16)       NOT NULL,
    invite_email            VARCHAR(320),
    decline_reason          VARCHAR(500),
    evidence_level          VARCHAR(16),
    confirmed_at            ${timestamp_type},
    ended_at                ${timestamp_type},
    voided_at               ${timestamp_type},
    void_reason             VARCHAR(500),
    created_at              ${timestamp_type} NOT NULL,
    updated_at              ${timestamp_type} NOT NULL,
    verification_status     VARCHAR(16),
    verification_decided_by BIGINT REFERENCES users (id),
    verification_decided_at ${timestamp_type},
    verification_reason     VARCHAR(1000),
    rent_visibility         VARCHAR(16)       DEFAULT 'OPEN' NOT NULL,
    tenant_name             VARCHAR(80),
    invite_phone_hmac       CHAR(64),
    invite_phone_last4      VARCHAR(4),
    link_refused_by         BIGINT REFERENCES users (id),
    CONSTRAINT pk_tenancies PRIMARY KEY (id),
    CONSTRAINT uq_tenancies_public_id UNIQUE (public_id),
    CONSTRAINT fk_tenancies_property FOREIGN KEY (property_id) REFERENCES properties (id),
    CONSTRAINT fk_tenancies_landlord FOREIGN KEY (landlord_id) REFERENCES users (id),
    CONSTRAINT fk_tenancies_tenant FOREIGN KEY (tenant_id) REFERENCES users (id),
    CONSTRAINT ck_tenancies_parties CHECK (tenant_id IS NULL OR tenant_id <> landlord_id),
    CONSTRAINT ck_tenancies_dates CHECK (end_date IS NULL OR end_date >= start_date),
    CONSTRAINT ck_tenancies_money CHECK (
        (initial_rent_inr IS NULL OR initial_rent_inr > 0)
        AND (deposit_inr IS NULL OR deposit_inr >= 0)
        AND (deposit_refunded_inr IS NULL OR deposit_refunded_inr >= 0))
);

INSERT INTO tenancies_v25 (id, public_id, property_id, landlord_id, tenant_id, start_date, end_date,
    initial_rent_inr, deposit_inr, deposit_refunded_inr, status, initiated_by, invite_email, decline_reason,
    evidence_level, confirmed_at, ended_at, voided_at, void_reason, created_at, updated_at, verification_status,
    verification_decided_by, verification_decided_at, verification_reason, rent_visibility, tenant_name, invite_phone_hmac, invite_phone_last4,
    link_refused_by)
SELECT id, public_id, property_id, landlord_id, tenant_id, start_date, end_date,
    initial_rent_inr, deposit_inr, deposit_refunded_inr, status, initiated_by, invite_email, decline_reason,
    evidence_level, confirmed_at, ended_at, voided_at, void_reason, created_at, updated_at, verification_status,
    verification_decided_by, verification_decided_at, verification_reason, rent_visibility, tenant_name, invite_phone_hmac, invite_phone_last4,
    link_refused_by
FROM tenancies;

DROP TABLE tenancies;
ALTER TABLE tenancies_v25 RENAME TO tenancies;

CREATE INDEX ix_tenancies_property_status ON tenancies (property_id, status);
CREATE INDEX ix_tenancies_tenant_status ON tenancies (tenant_id, status);
CREATE INDEX ix_tenancies_landlord_status ON tenancies (landlord_id, status);
CREATE INDEX ix_tenancies_pair ON tenancies (landlord_id, tenant_id, start_date);
CREATE INDEX ix_tenancies_verification ON tenancies (verification_status, created_at);
CREATE INDEX ix_tenancies_invite_email ON tenancies (invite_email);
CREATE INDEX ix_tenancies_invite_phone ON tenancies (invite_phone_hmac);

RELEASE optional_tenancy_start;
PRAGMA foreign_keys = ON;
