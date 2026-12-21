-- One row per SMS export pull: counts only, never member data.
create table export_pull (
    id           bigserial primary key,
    tenant_id    varchar(64)  not null,
    export_name  varchar(64)  not null,
    role         varchar(16)  not null,
    as_of        timestamp    not null,
    rows_out     integer      not null,
    excluded     varchar(1000) not null,
    pulled_at    timestamp    not null
);
create index export_pull_tenant on export_pull (tenant_id, pulled_at);
