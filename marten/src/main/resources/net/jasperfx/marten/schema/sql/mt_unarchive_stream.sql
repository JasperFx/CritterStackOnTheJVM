
CREATE OR REPLACE FUNCTION {databaseSchema}.mt_unarchive_stream({argList}) RETURNS VOID LANGUAGE plpgsql AS
$function$
BEGIN
  update {databaseSchema}.mt_streams set is_archived = FALSE where id = streamid and is_archived = TRUE {tenantWhere};
  update {databaseSchema}.mt_events set is_archived = FALSE where stream_id = streamid and is_archived = TRUE {tenantWhere};
END;
$function$;

