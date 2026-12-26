create table what_flyway_saw as
select count(*) as tables_found from information_schema.tables where table_schema = 'boot_after_flyway' and table_name like 'mt\_%';
