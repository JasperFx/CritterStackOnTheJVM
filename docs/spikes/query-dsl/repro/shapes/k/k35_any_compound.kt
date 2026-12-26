package s
import q.*
import m.*
import m.Target
fun k35_any_compound(): Any? =
    Target::children any ((Child::number gt 5) and (Child::name eq "a"))
