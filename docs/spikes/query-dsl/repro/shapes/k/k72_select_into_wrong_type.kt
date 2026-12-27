package s
import q.*
import m.*
import m.Target
fun k72_select_into_wrong_type(): Any? =
    Query<Target>().selectInto(Summary::class.java, Summary::name from Target::number)
