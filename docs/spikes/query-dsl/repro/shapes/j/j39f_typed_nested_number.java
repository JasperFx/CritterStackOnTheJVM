package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j39f_typed_nested_number {
 public static Object run() { return
    typed(JavaTarget::getInner).then(JavaTarget.JavaInner::getNumber).gt(5);
 }
}
