package m

@JvmInline value class TargetId(val value: java.util.UUID)
enum class Color { RED, GREEN }
data class Deeper(val level: Int)
data class Inner(val number: Int, val name: String, val deeper: Deeper?)
data class Child(val number: Int, val name: String)
open class Base(val baseNumber: Int)
class Sub(baseNumber: Int, val own: String) : Base(baseNumber)
class Target(
    val id: TargetId, val number: Int, val nullableNumber: Int?, val name: String, val nullableName: String?,
    val isOpen: Boolean, val URL: String, val color: Color, val inner: Inner, val innerOrNull: Inner?,
    val children: List<Child>, val childArray: Array<Child>, val childSet: Set<Child>, val tags: List<String>,
    val numbers: List<Int>, val long: Long, val amount: java.math.BigDecimal,
)
val Target.computed: Int get() = number * 2
data class Summary(val name: String, val number: Int)
