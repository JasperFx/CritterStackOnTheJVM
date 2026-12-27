package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j23_inherited_getter_explicit_root {
 public static Object run() { return
    new Query<JavaTarget.JavaSub>("q").where(Paths.<JavaTarget.JavaSub, Integer>path(JavaTarget.JavaSub::getNumber).gt(5));
 }
}
