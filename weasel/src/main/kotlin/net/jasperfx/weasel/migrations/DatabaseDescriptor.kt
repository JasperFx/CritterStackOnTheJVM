package net.jasperfx.weasel.migrations

/**
 * What a database is, for diagnostics and monitoring: JasperFx's `DatabaseDescriptor`, reduced to what Weasel fills.
 * Never carries a password or a certificate.
 */
class DatabaseDescriptor @JvmOverloads constructor(
    var engine: String = "",
    var serverName: String = "",
    var databaseName: String = "",
    var subject: String = "",
    var identifier: String = "",
) {
    val tenantIds: MutableList<String> = ArrayList()

    /** Further connection properties (port, options), with anything sensitive left out. */
    val properties: MutableList<DescriptorProperty> = ArrayList()

    override fun toString(): String = "$engine://$serverName/$databaseName"
}

/** A named descriptor property. */
data class DescriptorProperty(val name: String, val value: String?)

/** A database's identity, server and name: JasperFx's `DatabaseId`. */
data class DatabaseId(val serverName: String, val databaseName: String) {
    val identity: String get() = "$serverName.$databaseName"

    override fun toString(): String = identity

    companion object {
        /** `server.database`, split at the first dot; null when there is none. JasperFx's `DatabaseId.TryParse`. */
        @JvmStatic
        fun tryParse(text: String?): DatabaseId? {
            if (text.isNullOrEmpty()) return null
            val dot = text.indexOf('.')
            if (dot <= 0 || dot == text.length - 1) return null
            return DatabaseId(text.substring(0, dot), text.substring(dot + 1))
        }
    }
}
