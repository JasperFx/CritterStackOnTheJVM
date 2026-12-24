package net.jasperfx.marten.compliance.model

import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.ThreadLocalRandom

/**
 * The document `PatchingCompliance` patches: JasperFx.Events.ComplianceTests' `CompliancePatchingDocuments.cs`
 * (JasperFx 3.35.0), a stand-in for Marten's `Target`. A member has the C# member's name with a lower-case first
 * letter, so `Number` is `number` and `NumberByKey` is `numberByKey`; C#'s `decimal` is a `BigDecimal`.
 */
class CompliancePatchTarget(
    var id: UUID = EMPTY_GUID,
    var color: String = "",
    var number: Int = 0,
    var long: Long = 0,
    var double: Double = 0.0,
    var float: Float = 0f,
    var decimal: BigDecimal = BigDecimal.ZERO,
    var string: String? = null,
    var anotherString: String? = null,
    /** Left null by the tests that set it by its stored name. */
    var stringField: String? = null,
    var inner: CompliancePatchInner? = null,
    var numberArray: IntArray = IntArray(0),
    var words: MutableList<String> = ArrayList(),
    var children: Array<CompliancePatchChild> = emptyArray(),
    var nestedObject: CompliancePatchNested? = null,
    var numberByKey: MutableMap<String, Int> = HashMap(),
    var numberByGuidKey: MutableMap<UUID, Int> = HashMap(),
    var longByKey: MutableMap<String, Long> = HashMap(),
    var doubleByKey: MutableMap<String, Double> = HashMap(),
    var floatByKey: MutableMap<String, Float> = HashMap(),
    var decimalByKey: MutableMap<String, BigDecimal> = HashMap(),
    var childrenDictionary: MutableMap<String, CompliancePatchChild> = HashMap(),
) {
    companion object {
        /** C#'s `Random(deep)`: a target with its scalars filled, and with `deep` its nested members too. */
        @JvmStatic
        @JvmOverloads
        fun random(deep: Boolean = false): CompliancePatchTarget {
            val random = ThreadLocalRandom.current()
            val target = CompliancePatchTarget(
                id = UUID.randomUUID(),
                color = "Blue",
                number = random.nextInt(1, 100),
                long = random.nextLong(1, 100),
                string = "string-" + token(8),
                anotherString = "another-" + token(8),
                numberArray = intArrayOf(random.nextInt(0, 10), random.nextInt(10, 20), random.nextInt(20, 30)),
            )
            if (deep) {
                target.inner = CompliancePatchInner(number = random.nextInt(1, 100), string = "inner-string", anotherString = "inner-another")
                target.children = arrayOf(CompliancePatchChild.random(), CompliancePatchChild.random(), CompliancePatchChild.random())
                target.childrenDictionary["first"] = CompliancePatchChild.random()
                target.nestedObject = CompliancePatchNested(
                    children = arrayOf(CompliancePatchChild.random(), CompliancePatchChild.random(), CompliancePatchChild.random()))
            }
            return target
        }

        internal fun token(length: Int): String = UUID.randomUUID().toString().replace("-", "").substring(0, length)
    }
}

class CompliancePatchInner(
    var number: Int = 0,
    var string: String? = null,
    var anotherString: String? = null,
)

class CompliancePatchChild(
    var id: UUID = EMPTY_GUID,
    var name: String = "",
    var number: Int = 0,
) {
    companion object {
        @JvmStatic
        fun random(): CompliancePatchChild =
            CompliancePatchChild(id = UUID.randomUUID(), name = "child-" + CompliancePatchTarget.token(6), number = 1)
    }
}

class CompliancePatchNested(
    var children: Array<CompliancePatchChild> = emptyArray(),
)
