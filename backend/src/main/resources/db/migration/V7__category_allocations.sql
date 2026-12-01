ALTER TABLE ledger_entries ADD COLUMN allocations VARCHAR(18000);
ALTER TABLE ledger_entries ADD COLUMN allocation_revision BIGINT DEFAULT 0 NOT NULL;
