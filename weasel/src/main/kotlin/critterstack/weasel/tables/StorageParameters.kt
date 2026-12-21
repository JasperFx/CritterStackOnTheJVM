package critterstack.weasel.tables

/**
 * PLACEHOLDER for the port of Weasel's table storage parameters (`Table.StorageParameters.cs`: `WITH (…)`), issue #5.
 * [clause] is appended right after the closing parenthesis of CREATE TABLE.
 */
open class StorageParameters {
    /** `" WITH (name = value, …)"`, or empty. */
    open fun clause(): String = ""
}
