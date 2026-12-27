package s
import q.*
import m.*
import m.Target
fun k44_where_other_root(): Any? =
    Query<Target>().where(Child::number gt 5)
