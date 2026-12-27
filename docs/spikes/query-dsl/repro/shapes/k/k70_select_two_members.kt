package s
import q.*
import m.*
import m.Target
fun k70_select_two_members(): Any? =
    Query<Target>().select(Target::name, Target::number).let { r: List<Row2<String, Int>> -> "List<Row2<String, Int>>" }
