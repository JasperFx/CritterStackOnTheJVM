
CREATE OR REPLACE FUNCTION {databaseSchema}.mt_archive_stream({argList}) RETURNS VOID LANGUAGE plpgsql AS
$function$
BEGIN
  update {databaseSchema}.mt_streams set is_archived = TRUE where id = streamid {tenantWhere};
  update {databaseSchema}.mt_events set is_archived = TRUE where stream_id = streamid {tenantWhere};
END;
$function$;

