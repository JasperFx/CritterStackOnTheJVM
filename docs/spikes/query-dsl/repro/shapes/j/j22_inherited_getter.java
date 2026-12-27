package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j22_inherited_getter {
 public static Object run() { return
    new Query<JavaTarget.JavaSub>("q").where(path(JavaTarget.JavaSub::getNumber).gt(5));
 }
}
