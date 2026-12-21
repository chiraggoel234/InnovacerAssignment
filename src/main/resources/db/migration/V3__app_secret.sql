-- Service-generated secrets (e.g. the SMS export token key) when none is supplied by the environment.
create table app_secret (
    name       varchar(64)  primary key,
    secret_value varchar(128) not null,
    created_at timestamp    not null
);
