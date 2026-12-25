package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j16_and_other_root {
 public static Object run() { return
    path(JavaTarget::getNumber).gt(5).and(path(JavaTarget.JavaChild::getNumber).gt(5));
 }
}
