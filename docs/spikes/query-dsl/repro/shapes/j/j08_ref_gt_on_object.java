package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j08_ref_gt_on_object {
 public static Object run() { return
    path(JavaTarget::getInner).gt(new JavaTarget.JavaInner());
 }
}
