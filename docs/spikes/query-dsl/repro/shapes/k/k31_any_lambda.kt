package s
import q.*
import m.*
import m.Target
fun k31_any_lambda(): Any? =
    Target::children.any { Child::number gt 5 }
