package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j12_any_static {
 public static Object run() { return
    any(JavaTarget::getChildren, path(JavaTarget.JavaChild::getNumber).gt(5));
 }
}
