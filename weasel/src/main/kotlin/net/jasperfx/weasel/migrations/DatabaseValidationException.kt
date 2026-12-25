package net.jasperfx.weasel.migrations

/** The database does not match the configuration: Weasel's `DatabaseValidationException`. */
class DatabaseValidationException : RuntimeException {
    constructor(ddl: String) : super("Configuration to Schema Validation Failed! These changes detected:\n\n$ddl")

    constructor(databaseName: String, ddl: String) :
        super("Configuration to Schema Validation for Database '$databaseName' Failed! These changes detected:\n\n$ddl")

    constructor(databaseName: String, inner: Throwable) :
        super("Configuration to Schema Validation for Database '$databaseName' Failed!", inner)

    /** Drift that cannot be applied incrementally (weasel#601): the refusal is kept as the cause. */
    constructor(databaseName: String, ddl: String, inner: Throwable) :
        super("Configuration to Schema Validation for Database '$databaseName' Failed! These changes detected:\n\n$ddl", inner)

    private var note: String? = null

    override val message: String
        get() = note?.let { super.message + System.lineSeparator() + System.lineSeparator() + it } ?: super.message.orEmpty()

    /**
     * Put [note] after the message, before the failure is thrown: what the caller knows about a difference beyond its
     * DDL (which setting of another store gives the form found, say). Answers this failure.
     */
    fun withNote(note: String): DatabaseValidationException {
        this.note = note
        return this
    }
}
