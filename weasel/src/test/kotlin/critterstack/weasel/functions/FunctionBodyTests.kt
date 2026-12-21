package critterstack.weasel.functions

import critterstack.weasel.DbObjectName
import critterstack.weasel.schema.Migrator
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Port of Weasel.Postgresql.Tests `Functions/FunctionBodyTests`. */
class FunctionBodyTests {
    private val theFunctionBody = """
CREATE OR REPLACE FUNCTION public.mt_upsert_target(
    doc jsonb,
    docdotnettype character varying,
    docid uuid,
    docversion uuid)
  RETURNS uuid AS
§BODY§
DECLARE
  final_version uuid;
BEGIN
INSERT INTO public.mt_doc_target ("data", "mt_dotnet_type", "id", "mt_version", mt_last_modified) VALUES (doc, docDotNetType, docId, docVersion, transaction_timestamp())
  ON CONFLICT ON CONSTRAINT pk_mt_doc_target
  DO UPDATE SET "data" = doc, "mt_dotnet_type" = docDotNetType, "mt_version" = docVersion, mt_last_modified = transaction_timestamp();

  SELECT mt_version FROM public.mt_doc_target into final_version WHERE id = docId;
  RETURN final_version;
END;
§BODY§

""".replace('§', '$')

    private fun theBody() = FunctionBody(DbObjectName("public", "mt_upsert_target"), emptyList(), theFunctionBody)

    @Test
    fun derive_the_function_signature_from_the_body() {
        assertEquals("public.mt_upsert_target(jsonb, character varying, uuid, uuid)", Function.parseSignature(theBody().body))
    }

    @Test
    fun do_substitutions() {
        val func = theBody()
        assertEquals("*public*", func.buildTemplate("*" + Migrator.SCHEMA + "*"))
        assertEquals("*mt_upsert_target*", func.buildTemplate("*" + Migrator.FUNCTION + "*"))
        assertEquals("*" + Function.parseSignature(func.body) + "*", func.buildTemplate("*" + Migrator.SIGNATURE + "*"))
    }

    /** Not in Weasel's class: the substituted names are quoted like `quote_ident` (Weasel substituted them raw). */
    @Test
    fun substituted_names_are_quoted() {
        val func = FunctionBody(DbObjectName("Tenant One", "mt_upsert_target"), emptyList(), theFunctionBody)
        assertEquals("grant usage on schema \"Tenant One\"", func.buildTemplate("grant usage on schema %SCHEMA%"))
    }

    /** Not in Weasel's class: Weasel wrote `OWNER TO "<owner>"` by hand; the owner is an Identifier here. */
    @Test
    fun ownership_command() {
        assertEquals("ALTER FUNCTION public.mt_upsert_target(jsonb, character varying, uuid, uuid) OWNER TO \"Owner\"\"; drop role x; --\";",
            theBody().toOwnershipCommand("Owner\"; drop role x; --"))
        assertEquals("ALTER FUNCTION public.mt_upsert_target(jsonb, character varying, uuid, uuid) OWNER TO app_owner;",
            theBody().toOwnershipCommand("app_owner"))
    }
}
