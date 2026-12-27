package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j51_string_path_wrong_value {
 public static Object run() { return
    ApiKt.path(JavaTarget.class, "inner.number", Integer.class).eq("x");
 }
}
