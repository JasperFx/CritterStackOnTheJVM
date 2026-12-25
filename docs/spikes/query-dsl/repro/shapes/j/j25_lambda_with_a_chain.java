package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j25_lambda_with_a_chain {
 public static Object run() { return
    path((JavaTarget t) -> t.getInner().getNumber()).gt(5);
 }
}
