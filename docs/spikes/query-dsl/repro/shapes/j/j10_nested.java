package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j10_nested {
 public static Object run() { return
    path(JavaTarget::getInner).then(JavaTarget.JavaInner::getNumber).gt(5);
 }
}
