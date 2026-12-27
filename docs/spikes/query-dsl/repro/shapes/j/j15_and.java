package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j15_and {
 public static Object run() { return
    path(JavaTarget::getNumber).gt(5).and(path(JavaTarget::getName).eq("a"));
 }
}
