package s
import q.*
import m.*
import m.Target
fun k46_where_own_member_on_sub(): Any? =
    Query<Sub>().where(Sub::own eq "a")
