package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j13_any_static_wrong_element {
 public static Object run() { return
    any(JavaTarget::getChildren, path(JavaTarget::getNumber).gt(5));
 }
}
