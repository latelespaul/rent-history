-- =============================================================================
-- An owner adds a tenant (landlord-adds-tenant S3, SYSTEM_DESIGN D-176).
-- Every field of the owner's add is optional, so the tenancy keeps what the
-- owner typed to find the tenant's account later, privately:
--   tenant_name         the owner's label for the tenant (owner and admins only)
--   invite_phone_hmac   HMAC-SHA256 of the E.164 phone with ID_HASH_KEY (D-101);
--                       the number itself is never stored
--   invite_phone_last4  the last 4 digits, so the owner sees +91 XXXXXX3210
--   link_refused_by     the account that answered "Not me": the contact is then
--                       frozen and the tenancy is never matched again (LT-4)
-- The two indexes serve the silent match on a verified email or phone (LT-3).
-- An owner's tenancy no longer waits for the tenant (LT-1): owner-started
-- PENDING_CONFIRMATION rows stand at once, one-sided and without confirmed_at;
-- their invite tokens stay usable (the claim accepts these rows).
-- start_date becomes nullable in V26 (vendor files). MySQL ignores the inline
-- REFERENCES, so db/vendor/mysql/V25_1__tenant_contact_fks.sql adds that FK.
-- Same portable subset as V1 (D-10).
-- =============================================================================
ALTER TABLE tenancies ADD COLUMN tenant_name VARCHAR(80);
ALTER TABLE tenancies ADD COLUMN invite_phone_hmac CHAR(64);
ALTER TABLE tenancies ADD COLUMN invite_phone_last4 VARCHAR(4);
ALTER TABLE tenancies ADD COLUMN link_refused_by BIGINT REFERENCES users (id);

CREATE INDEX ix_tenancies_invite_email ON tenancies (invite_email);
CREATE INDEX ix_tenancies_invite_phone ON tenancies (invite_phone_hmac);

UPDATE tenancies SET status = 'ENDED', ended_at = updated_at
WHERE status = 'PENDING_CONFIRMATION' AND initiated_by = 'LANDLORD' AND end_date IS NOT NULL;
UPDATE tenancies SET status = 'ACTIVE'
WHERE status = 'PENDING_CONFIRMATION' AND initiated_by = 'LANDLORD';
