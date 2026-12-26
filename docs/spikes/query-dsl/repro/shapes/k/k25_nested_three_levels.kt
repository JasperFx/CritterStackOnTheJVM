package s
import q.*
import m.*
import m.Target
fun k25_nested_three_levels(): Any? =
    Target::inner / Inner::deeper / Deeper::level gt 5
