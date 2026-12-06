create table split_revisions (
    split_id varchar(36) not null,
    revision bigint not null check (revision > 0),
    payer_id varchar(36) not null references household_users(id),
    actor_id varchar(36) not null references household_users(id),
    operation_id varchar(36) not null,
    recorded_at timestamp(6) with time zone not null,
    payload clob not null,
    primary key (split_id, revision),
    unique (actor_id, operation_id)
);
