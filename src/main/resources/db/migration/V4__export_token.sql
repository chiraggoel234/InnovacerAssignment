-- Every export token ever sent to a partner, and the golden record it was issued for.
-- After a merge the absorbed record's token resolves, through member_xref, to the surviving record.
create table export_token (
    tenant_id       varchar(64) not null,
    token           varchar(40) not null,
    golden_id       varchar(32) not null,
    first_issued_at timestamp   not null,
    primary key (tenant_id, token)
);
