package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j32_typed_overload_collection {
 public static Object run() { return
    typed(JavaTarget::getChildren).any(typed(JavaTarget.JavaChild::getNumber).gt(5));
 }
}
