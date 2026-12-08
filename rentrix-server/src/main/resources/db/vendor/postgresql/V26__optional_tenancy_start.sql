-- =============================================================================
-- A tenancy's dates are optional (landlord-adds-tenant LT-12, D-176): an owner
-- may add a tenant without a move-in date ("Dates not given"). Vendor files
-- (D-10), as V12: SQLite cannot drop NOT NULL in place.
-- =============================================================================
ALTER TABLE tenancies ALTER COLUMN start_date DROP NOT NULL;
