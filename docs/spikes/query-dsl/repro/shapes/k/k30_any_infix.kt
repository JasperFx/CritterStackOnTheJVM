package s
import q.*
import m.*
import m.Target
fun k30_any_infix(): Any? =
    Target::children any (Child::number gt 5)
