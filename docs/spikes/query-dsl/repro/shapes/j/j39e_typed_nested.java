package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j39e_typed_nested {
 public static Object run() { return
    typed(JavaTarget::getInner).then(JavaTarget.JavaInner::getName).startsWith("A");
 }
}
