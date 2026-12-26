create table what_flyway_saw as
select count(*) as tables_found from information_schema.tables
where (table_schema = 'modulith_order' and table_name like 'mt\_%') or (table_schema = 'modulith_order_publications' and table_name = 'event_publication');
