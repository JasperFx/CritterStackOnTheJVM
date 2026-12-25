package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j14_any_member_unchecked {
 public static Object run() { return
    path(JavaTarget::getChildren).anyOf(path(JavaTarget::getNumber).gt(5));
 }
}
