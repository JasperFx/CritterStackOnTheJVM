package net.jasperfx.marten

/**
 * What a bulk insert does with a document whose id is already stored: Marten's `BulkInsertMode`
 * (`docs/marten/BULK_INSERT.md`).
 */
enum class BulkInsertMode {
    /**
     * The default, and the fastest: the documents are copied straight into their table. An id that is already
     * stored, or the same id twice in the call, fails the call, and nothing is written. Marten's `InsertsOnly`.
     */
    INSERTS_ONLY,

    /** A document whose id is already stored is left out, and the stored one stays as it is. Marten's `IgnoreDuplicates`. */
    IGNORE_DUPLICATES,

    /** A document whose id is already stored replaces the stored one. Marten's `OverwriteExisting`. */
    OVERWRITE_EXISTING,

    /**
     * A document whose id is already stored replaces the stored one only when its own version member holds the
     * stored version (the Guid version, or the numeric revision); otherwise the stored one stays, and nothing is
     * reported. A document whose id is not stored is inserted. A type with no version member overwrites nothing.
     * Marten's `OverwriteIfVersionMatches`.
     */
    OVERWRITE_IF_VERSION_MATCHES,
}
