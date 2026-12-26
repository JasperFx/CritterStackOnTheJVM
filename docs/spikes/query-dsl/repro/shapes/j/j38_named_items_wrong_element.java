package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j38_named_items_wrong_element {
 public static Object run() { return
    items(JavaTarget::getChildren).any(number(JavaTarget::getNumber).gt(5));
 }
}
