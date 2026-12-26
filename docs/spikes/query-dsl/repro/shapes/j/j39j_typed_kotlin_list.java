package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j39j_typed_kotlin_list {
 public static Object run() { return
    typed(Target::getChildren).any(typed(Child::getNumber).gt(5));
 }
}
