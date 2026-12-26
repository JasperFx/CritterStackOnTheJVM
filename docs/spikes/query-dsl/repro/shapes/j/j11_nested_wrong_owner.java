package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j11_nested_wrong_owner {
 public static Object run() { return
    path(JavaTarget::getInner).then(JavaTarget.JavaChild::getNumber).gt(5);
 }
}
