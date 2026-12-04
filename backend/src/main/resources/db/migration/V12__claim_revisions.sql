-- Each successful operation appends one complete claim revision. The current
-- revision and the allocation ledger can therefore be recovered together.
create table claim_revisions (
    owner_id varchar(36) not null references household_users(id),
    claim_id varchar(36) not null,
    revision bigint not null check (revision > 0),
    operation_id varchar(36) not null,
    recorded_at timestamp(6) with time zone not null,
    payload clob not null,
    primary key (owner_id, claim_id, revision),
    unique (owner_id, operation_id)
);

-- Both candidate selection and evidence revalidation exclude reversed activity.
create index ledger_entry_link_lookup on ledger_entries(linked_entry_id, link_type, status);
