package s
import q.*
import m.*
import m.Target
fun k17_ref_is_one_of_wrong_type(): Any? =
    Target::number isOneOf listOf("a")
