create table payroll_slips (
    id varchar(36) primary key,
    owner_id varchar(36) not null references household_users(id),
    revision bigint not null check (revision > 0),
    job varchar_ignorecase(80) not null,
    frequency varchar(16) not null check (frequency in ('WEEKLY','FORTNIGHTLY','MONTHLY','OTHER')),
    reference varchar_ignorecase(80) not null,
    pay_date date not null,
    regular_run boolean not null,
    layout varchar(80) not null,
    regular_minor bigint, bonus_minor bigint, reimbursement_minor bigint, deductions_minor bigint,
    employee_minor bigint, employer_minor bigint, net_minor bigint, bik_minor bigint,
    receipt_id varchar(36) unique references ledger_entries(id),
    observed_date date, observed_description varchar(160), observed_minor bigint,
    original_type varchar(32), original_base64 clob,
    unique (owner_id,job,pay_date,reference),
    unique (owner_id,id),
    check ((receipt_id is null and observed_date is null and observed_description is null and observed_minor is null)
        or (receipt_id is not null and observed_date is not null and observed_description is not null and observed_minor > 0 and observed_minor is not null)),
    check ((original_type is null and original_base64 is null) or
        (original_type in ('application/pdf','image/png','image/jpeg') and original_type is not null and original_base64 is not null))
);

-- Approvals freeze their source values. Correcting a slip cannot rewrite an approved baseline.
create table payroll_baselines (
    id varchar(36) primary key,
    owner_id varchar(36) not null,
    slip_id varchar(36) not null,
    job varchar_ignorecase(80) not null,
    frequency varchar(16) not null check (frequency in ('WEEKLY','FORTNIGHTLY','MONTHLY')),
    regular_minor bigint not null check (regular_minor between 0 and 100000000000),
    pay_date date not null,
    approved_at timestamp(6) with time zone not null,
    foreign key (owner_id,slip_id) references payroll_slips(owner_id,id)
);
