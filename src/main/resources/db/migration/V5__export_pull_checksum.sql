-- Every pull is logged: what was served (checksum, rows) or why it was refused.
alter table export_pull add column sha256 varchar(64);
alter table export_pull add column outcome varchar(32) not null default 'served';
