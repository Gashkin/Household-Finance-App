-- Store reviewed labels only, scoped to the editor who taught the layout.
create table payroll_layouts (
    owner_id varchar(36) not null references household_users(id),
    layout_name varchar(80) not null,
    field_name varchar(32) not null,
    label varchar(64) not null,
    primary key (owner_id, layout_name, field_name)
);
