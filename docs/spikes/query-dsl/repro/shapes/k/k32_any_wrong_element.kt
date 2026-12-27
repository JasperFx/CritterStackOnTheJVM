package s
import q.*
import m.*
import m.Target
fun k32_any_wrong_element(): Any? =
    Target::children any (Target::number gt 5)
