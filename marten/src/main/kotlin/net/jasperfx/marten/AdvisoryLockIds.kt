package net.jasperfx.marten

/**
 * The advisory lock ids a store takes. PostgreSQL's advisory locks are per database, so two stores in one database
 * that used one id would wait on each other; these ids are derived from the store's name instead, the same in every
 * process, so every replica of one store still meets on one lock. Nothing here is kept: an id is a pure function of
 * its inputs, which is what lets several stores live in one JVM without a registry.
 */
object AdvisoryLockIds {
    /** Marten's `ApplyChangesLockId`: what a .NET store holds while it applies its schema. */
    const val MARTEN_APPLY_CHANGES: Int = 4004

    /**
     * The schema-migration lock of the store named [storeName]: [MARTEN_APPLY_CHANGES] for the default name, so a
     * default JVM store and a default .NET store migrating one schema take turns; a derived id for any other.
     */
    @JvmStatic
    fun forStoreName(storeName: String): Int =
        if (storeName == StoreOptions.DEFAULT_STORE_NAME) MARTEN_APPLY_CHANGES else derive("apply-changes", storeName)

    /**
     * An id for [purpose] in the store named [storeName]: FNV-1a over both, moved into the upper half of the positive
     * integers, where it cannot meet Marten's small fixed ids (4004, and the daemon's). Two names can collide, as any
     * 30-bit hash can; a collision costs waiting, never correctness, and `applyChangesLockId` overrides it.
     */
    @JvmStatic
    fun derive(purpose: String, storeName: String): Int {
        var hash = FNV_OFFSET
        for (b in purpose.toByteArray(Charsets.UTF_8)) hash = (hash xor (b.toInt() and 0xff)) * FNV_PRIME
        hash = (hash xor SEPARATOR) * FNV_PRIME
        for (b in storeName.toByteArray(Charsets.UTF_8)) hash = (hash xor (b.toInt() and 0xff)) * FNV_PRIME
        return DERIVED_BASE or (hash and DERIVED_MASK)
    }

    private const val FNV_OFFSET: Int = -0x7ee3623b // 0x811c9dc5
    private const val FNV_PRIME: Int = 0x01000193
    private const val SEPARATOR: Int = 0x1f
    private const val DERIVED_BASE: Int = 0x40000000
    private const val DERIVED_MASK: Int = 0x3fffffff
}
