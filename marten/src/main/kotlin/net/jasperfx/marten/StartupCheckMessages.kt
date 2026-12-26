package net.jasperfx.marten

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.tags.TagTypeRegistration
import net.jasperfx.marten.events.schema.EventTagTables
import net.jasperfx.marten.events.schema.EventFunctions
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.functions.FunctionDelta
import net.jasperfx.weasel.schema.SchemaMigration
import net.jasperfx.weasel.schema.SchemaPatchDifference

/**
 * The text of a failed startup check ([StartupChecks]), and of what a store says about an append function in another
 * form than its own: which setting to change, and where. Kept apart from the code that reads the database, because
 * nothing here is SQL: these are messages for a person.
 */
internal object StartupCheckMessages {
    /** The message of check 1, or null when it passes. */
    fun sessionTimeout(findings: StartupChecks.Findings, options: StoreOptions): String? {
        if (!options.resilience.writeRetryRules.rules.retryDiedBeforeCommit) return null
        if (isSet(findings.idleInTransactionSessionTimeout) || isSet(findings.tcpUserTimeout)) return null
        return "Store '" + options.storeName + "' uses the default write retry rules (WriteRetryRuleSet.BEYOND_MARTEN), which retry a unit of " +
            "work whose connection died before its commit was sent. That is only safe when the server ends the abandoned " +
            "session and releases its locks, and neither setting that does so is on: idle_in_transaction_session_timeout is " +
            describe(findings.idleInTransactionSessionTimeout) + " on the server and tcp_user_timeout is " +
            describe(findings.tcpUserTimeout) + " on the connection. Set one of them for the role the store connects as " +
            "(idle_in_transaction_session_timeout = '30s', or tcp_user_timeout = '30s'; TCP keepalives do not help), or " +
            "choose Marten's own rules with resilience(r -> r.writeRetryRules(WriteRetryRuleSet.MARTEN_PARITY))."
    }

    /**
     * What the store knows about an `mt_quick_append_events` it found in another form than its own, for the message
     * of a failed assert; null when the function is missing or one of the forms found is the store's own.
     */
    fun otherForm(findings: StartupChecks.Findings, options: StoreOptions, expected: QuickAppendSignature): String? {
        if (findings.quickAppendForms.isEmpty()) return null
        if (findings.quickAppendForms.any { expected.matches(it) }) return null

        val found = findings.quickAppendForms.first()
        val function = DbObjectName(Identifier.of(options.events.databaseSchemaName), Identifier.of(EventFunctions.QUICK_APPEND))
        val message = StringBuilder()
        message.append("Store '").append(options.storeName).append("' found ").append(function.qualifiedName)
            .append(" in another form than its own: another store with different event settings shares this schema, ")
            .append("or this store's event settings changed.\n")
            .append("  found:    (").append(found.arguments).append(") returns ").append(found.result).append('\n')
            .append("  expected: (").append(expected.arguments).append(") returns ").append(expected.result).append('\n')
            .append("This store's migration replaces the function (an apply of its schema, or its first use of the event ")
            .append("storage unless it creates nothing), and a store that calls the form found then fails its appends until ")
            .append("it migrates the function back. If a .NET Marten store shares this database, give it the same event settings:\n")
        for (line in expected.dotnetSettingsFor(found, options.events)) message.append("  - ").append(line).append('\n')
        return message.toString().trimEnd()
    }

    /**
     * The forms of the append function a migration replaced, as the catalog printed them, when none of them is the
     * store's own; null when the migration did not replace the function, or replaced one with the store's own
     * parameters (a body that differed).
     */
    fun replacedForms(migration: SchemaMigration, options: StoreOptions, own: QuickAppendSignature): String? {
        val function = DbObjectName(Identifier.of(options.events.databaseSchemaName), Identifier.of(EventFunctions.QUICK_APPEND))
        val expected = own.arguments
        for (delta in migration.deltas) {
            if (delta !is FunctionDelta || delta.expected.identifier != function) continue
            val actual = delta.actual ?: return null
            if (delta.difference != SchemaPatchDifference.UPDATE || delta.expected.isRemoved) return null
            val forms = actual.dropStatements().mapNotNull(::argumentsOfDrop)
            if (forms.isEmpty() || forms.any { it == expected }) return null
            return forms.joinToString("; ")
        }
        return null
    }

    /** The parameter list of `drop function … name(parameters);`: what is inside the statement's last parentheses. */
    internal fun argumentsOfDrop(drop: String): String? {
        val close = drop.lastIndexOf(')')
        if (close < 0) return null
        var depth = 0
        for (i in close downTo 0) {
            when (drop[i]) {
                ')' -> depth++
                '(' -> if (--depth == 0) return drop.substring(i + 1, close)
            }
        }
        return null
    }

    /** A timeout setting is on unless it is missing or `0` (disabled). */
    private fun isSet(value: String?): Boolean = !value.isNullOrBlank() && value.trim() != "0"

    private fun describe(value: String?): String = if (value.isNullOrBlank()) "not available" else if (value.trim() == "0") "0 (disabled)" else value
}

/**
 * The parameters of `mt_quick_append_events` as `pg_get_function_identity_arguments` prints them, for a store's event
 * settings, and what a different list says about the .NET store that created it. The harness (#24) measured which of
 * Marten 10's settings change this function: the append mode (no `timestamps` parameter in Rich or Quick mode),
 * `EnableBigIntEvents` (`expected_version integer`, returning `integer[]`), the four `MetadataConfig` flags and the
 * event tag types, one `tag_<suffix>_values` parameter each in the order they were registered (#51).
 */
internal class QuickAppendSignature(val arguments: String, val result: String) {
    fun matches(form: StartupChecks.QuickAppendForm): Boolean = form.arguments == arguments && form.result == result

    /** The .NET settings to change so that [found] becomes this signature, one line each. */
    fun dotnetSettingsFor(found: StartupChecks.QuickAppendForm, events: EventStoreOptions): List<String> {
        val lines = ArrayList<String>()
        val parameters = parse(found.arguments)
        val sendsTimestamps = events.appendMode == EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS
        if (parameters.containsKey("timestamps") != sendsTimestamps) {
            lines += if (sendsTimestamps) {
                "Events.AppendMode = EventAppendMode.QuickWithServerTimestamps, Marten 10's default (the function found takes no " +
                    "timestamps parameter, as Rich and Quick append create it)"
            } else {
                "Events.AppendMode = EventAppendMode.Quick (the function found takes a timestamps parameter, as " +
                    "QuickWithServerTimestamps creates it)"
            }
        }
        if (parameters["expected_version"] == "integer" || found.result == "integer[]") {
            lines += "Events.EnableBigIntEvents = true, Marten 10's default (the function found has expected_version integer " +
                "and returns " + found.result + ")"
        }
        val metadata = events.metadata
        val flags = ArrayList<String>()
        if (parameters.containsKey("correlation_ids") != metadata.correlationIdEnabled) flags += "CorrelationIdEnabled = " + metadata.correlationIdEnabled
        if (parameters.containsKey("causation_ids") != metadata.causationIdEnabled) flags += "CausationIdEnabled = " + metadata.causationIdEnabled
        if (parameters.containsKey("headers") != metadata.headersEnabled) flags += "HeadersEnabled = " + metadata.headersEnabled
        if (parameters.containsKey("user_names") != metadata.userNameEnabled) flags += "UserNameEnabled = " + metadata.userNameEnabled
        if (flags.isNotEmpty()) {
            lines += "Events.MetadataConfig: " + flags.joinToString(", ") + " (the event metadata settings must be the same in both stores)"
        }
        val streamType = parameters["stream"]
        val expectedStreamType = if (events.streamIdentity == StreamIdentity.AS_GUID) "uuid" else "character varying"
        if (streamType != null && streamType != expectedStreamType) {
            lines += "Events.StreamIdentity = StreamIdentity." + (if (events.streamIdentity == StreamIdentity.AS_GUID) "AsGuid" else "AsString") +
                " (the function found takes stream " + streamType + ")"
        }
        val foundTags = tagParametersOf(parameters)
        val ownTags = tagParametersOf(parse(arguments))
        if (foundTags != ownTags) {
            lines += "Events.RegisterTagType: the same event tag types in the same order (this store has " + describeTags(ownTags) +
                ", the function found " + describeTags(foundTags) + "). A strong-typed aggregate id and the type of a [DcbTag] member are " +
                "tag types by themselves unless Events.AutoDiscoverTagTypes is off, in the order each store finds them, so name every " +
                "tag type in both stores"
        }
        val unknown = parameters.keys.filter { it !in KNOWN_PARAMETERS && it !in foundTags }
        if (unknown.isNotEmpty()) {
            lines += "parameters this store does not send: " + unknown.joinToString(", ") + " (hstore tag storage, per-tenant " +
                "partitioning and strict stream identity are not supported on the JVM yet)"
        }
        if (lines.isEmpty()) lines += "the event settings that shape mt_quick_append_events (append mode, EnableBigIntEvents, MetadataConfig, tag types)"
        return lines
    }

    companion object {
        private val KNOWN_PARAMETERS = setOf(
            "stream", "stream_type", "tenantid", "event_ids", "event_types", "dotnet_types", "bodies", "bdatas",
            "causation_ids", "correlation_ids", "headers", "user_names", "timestamps", "expected_version",
        )

        /** The `tag_<suffix>_values` parameters, as the catalog prints them, in order. */
        private fun tagParametersOf(parameters: Map<String, String>): List<String> =
            parameters.keys.filter { it.trim('"').let { name -> name.startsWith("tag_") && name.endsWith("_values") } }

        private fun describeTags(parameters: List<String>): String = if (parameters.isEmpty()) "none" else parameters.joinToString(", ")

        fun expected(events: EventStoreOptions, tagTypes: List<TagTypeRegistration> = emptyList()): QuickAppendSignature {
            val arguments = StringBuilder("stream ")
                .append(if (events.streamIdentity == StreamIdentity.AS_GUID) "uuid" else "character varying")
                .append(", stream_type character varying, tenantid character varying, event_ids uuid[], ")
                .append("event_types character varying[], dotnet_types character varying[], bodies jsonb[], bdatas bytea[]")
            val metadata = events.metadata
            if (metadata.causationIdEnabled) arguments.append(", causation_ids character varying[]")
            if (metadata.correlationIdEnabled) arguments.append(", correlation_ids character varying[]")
            if (metadata.headersEnabled) arguments.append(", headers jsonb[]")
            if (metadata.userNameEnabled) arguments.append(", user_names character varying[]")
            if (events.appendMode == EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS) arguments.append(", timestamps timestamp with time zone[]")
            for (tag in tagTypes) arguments.append(", ").append(EventTagTables.parameterName(tag).sql).append(" character varying[]")
            arguments.append(", expected_version bigint")
            return QuickAppendSignature(arguments.toString(), "bigint[]")
        }

        /** `name type, name type` into name → type, in order. */
        fun parse(arguments: String): Map<String, String> {
            val parameters = LinkedHashMap<String, String>()
            for (part in arguments.split(',')) {
                val text = part.trim()
                if (text.isEmpty()) continue
                val space = text.indexOf(' ')
                if (space < 0) parameters[text] = "" else parameters[text.substring(0, space)] = text.substring(space + 1).trim()
            }
            return parameters
        }
    }
}
