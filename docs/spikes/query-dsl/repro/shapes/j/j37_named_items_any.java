package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j37_named_items_any {
 public static Object run() { return
    items(JavaTarget::getChildren).any(number(JavaTarget.JavaChild::getNumber).gt(5));
 }
}
