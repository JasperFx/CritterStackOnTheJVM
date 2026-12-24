package net.jasperfx.marten

/**
 * How the ids of an `int` or `long` id are drawn: Marten's `HiloSettings` (Weasel.Core.Sequences), with Marten's
 * three values and defaults. Immutable.
 *
 * An id is `hi * maxLo + lo`. The store reserves a `hi` (a block of [maxLo] ids) with one call to `mt_get_next_hi`
 * and then issues the block's ids from memory, so two stores drawing from one sequence never issue the same id,
 * **provided they use the same [maxLo]**: with different block sizes their ranges overlap. That holds between a
 * JVM store and a .NET store sharing the table as it does between two .NET stores.
 *
 * The store-wide settings are [StoreOptions.hiloSequenceDefaults]; a type's own
 * ([DocumentMapping.Builder.hiloSettings], [HiloSequence]) replace them as a whole, as in Marten.
 *
 * Binary compatibility (#10): a new setting is a new [Builder] member and a new property here.
 */
class HiloSettings private constructor(b: Builder) {
    /** How many ids one reserved block holds: Marten's `MaxLo`. 1000 by default. */
    val maxLo: Int = b.maxLo

    /**
     * The name the sequence's row is stored under in `mt_hilo`, or null for the document class's simple name, which
     * is what Marten stores a .NET type of the same name under: Marten's `SequenceName`.
     */
    val sequenceName: String? = b.sequenceName

    /**
     * How many times a reservation asks `mt_get_next_hi` again while it answers a negative number, before it fails
     * with a [HiloSequenceAdvanceToNextHiAttemptsExceededException]: Marten's `MaxAdvanceToNextHiAttempts`. 30 by
     * default. Marten 10.7's function never answers a negative number; the attempts are for a database that still
     * has the function of an older Marten.
     */
    val maxAdvanceToNextHiAttempts: Int = b.maxAdvanceToNextHiAttempts

    /** A builder holding these settings. */
    fun toBuilder(): Builder = Builder().maxLo(maxLo).sequenceName(sequenceName).maxAdvanceToNextHiAttempts(maxAdvanceToNextHiAttempts)

    override fun equals(other: Any?): Boolean =
        other is HiloSettings && other.maxLo == maxLo && other.sequenceName == sequenceName &&
            other.maxAdvanceToNextHiAttempts == maxAdvanceToNextHiAttempts

    override fun hashCode(): Int = (maxLo * 31 + (sequenceName?.hashCode() ?: 0)) * 31 + maxAdvanceToNextHiAttempts

    override fun toString(): String =
        "HiloSettings(maxLo=$maxLo, sequenceName=$sequenceName, maxAdvanceToNextHiAttempts=$maxAdvanceToNextHiAttempts)"

    /** Every setting starts at Marten's default. */
    class Builder {
        internal var maxLo: Int = DEFAULT_MAX_LO
        internal var sequenceName: String? = null
        internal var maxAdvanceToNextHiAttempts: Int = DEFAULT_MAX_ADVANCE_TO_NEXT_HI_ATTEMPTS

        fun maxLo(value: Int): Builder {
            require(value >= 1) { "maxLo must be at least 1" }
            maxLo = value
            return this
        }

        /** Null, or blank, for the default name. */
        fun sequenceName(value: String?): Builder {
            sequenceName = value?.takeIf { it.isNotBlank() }
            return this
        }

        fun maxAdvanceToNextHiAttempts(value: Int): Builder {
            require(value >= 1) { "maxAdvanceToNextHiAttempts must be at least 1" }
            maxAdvanceToNextHiAttempts = value
            return this
        }

        fun build(): HiloSettings = HiloSettings(this)
    }

    companion object {
        /** Marten's default `MaxLo`. */
        const val DEFAULT_MAX_LO: Int = 1000

        /** Marten's default `MaxAdvanceToNextHiAttempts`. */
        const val DEFAULT_MAX_ADVANCE_TO_NEXT_HI_ATTEMPTS: Int = 30

        @JvmStatic fun builder(): Builder = Builder()
    }
}

/**
 * A reservation gave up after [HiloSettings.maxAdvanceToNextHiAttempts] calls to `mt_get_next_hi` that each answered
 * a negative number: Weasel's `HiloSequenceAdvanceToNextHiAttemptsExceededException`, with its message.
 */
class HiloSequenceAdvanceToNextHiAttemptsExceededException :
    RuntimeException("Advance to next hilo sequence retry limit exceeded. Unable to secure next hi sequence")
