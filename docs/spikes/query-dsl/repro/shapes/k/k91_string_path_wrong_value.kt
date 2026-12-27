package s
import q.*
import m.*
import m.Target
fun k91_string_path_wrong_value(): Any? =
    path(Target::class.java, "inner.number", Int::class.javaObjectType) gt "x"
