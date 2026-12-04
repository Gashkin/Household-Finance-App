create table forecast_alternatives (
    id varchar(36) primary key,
    owner_id varchar(36) not null references household_users(id),
    name varchar(80) not null,
    basis varchar(8) not null check (basis in ('FORECAST', 'OUTLOOK')),
    revision bigint not null check (revision >= 1),
    payload clob not null,
    fingerprint varchar(64) not null
);
create index forecast_alternative_owner_name on forecast_alternatives(owner_id, name);
