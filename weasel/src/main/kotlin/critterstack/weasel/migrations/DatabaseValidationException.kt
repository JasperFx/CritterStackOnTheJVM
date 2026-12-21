package critterstack.weasel.migrations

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
}
