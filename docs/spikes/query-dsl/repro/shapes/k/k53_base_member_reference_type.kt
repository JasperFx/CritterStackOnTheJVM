package s
import q.*
import m.*
import m.Target
fun k53_base_member_reference_type(): Any? =
    (Sub::baseNumber gt 5).let { f: Filter<Sub> -> "Filter<Sub>: " + f }
