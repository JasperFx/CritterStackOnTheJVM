package s
import q.*
import m.*
import m.Target
fun k71_select_into(): Any? =
    Query<Target>().selectInto(Summary::class.java, Summary::name from Target::name, Summary::number from Target::number).let { "List<Summary>" }
