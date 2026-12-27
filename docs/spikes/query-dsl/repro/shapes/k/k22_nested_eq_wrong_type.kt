package s
import q.*
import m.*
import m.Target
fun k22_nested_eq_wrong_type(): Any? =
    Target::inner / Inner::number eq "x"
