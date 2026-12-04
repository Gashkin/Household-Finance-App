create table wealth_holdings (
    id varchar(36) primary key,
    owner_id varchar(36) not null references household_users(id),
    name varchar(100) not null check (trim(name) <> ''),
    kind varchar(16) not null check (kind in ('PROPERTY','PENSION','OTHER_ASSET','LIABILITY')),
    shared boolean not null default false,
    revision bigint not null check (revision > 0),
    slip_id varchar(36),
    check (slip_id is null or kind = 'PENSION'),
    foreign key (owner_id, slip_id) references payroll_slips(owner_id,id)
);
create table wealth_valuations (
    holding_id varchar(36) not null references wealth_holdings(id),
    revision bigint not null check (revision > 0),
    valued_on date not null,
    amount_minor bigint not null check (amount_minor between 0 and 1000000000000),
    evidence varchar(200) not null check (trim(evidence) <> ''),
    verified boolean not null,
    primary key (holding_id, revision)
);
