package s
import q.*
import m.*
import m.Target
fun k45_where_base_member_on_sub(): Any? =
    Query<Sub>().where(Sub::baseNumber gt 5)
