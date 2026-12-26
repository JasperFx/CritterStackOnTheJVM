package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j28_same_reference_twice_is_one_object {
 public static Object run() { return
    sameLambda();
 }
 static Object sameLambda() { q.Paths.Getter<JavaTarget, Integer> a = one(); q.Paths.Getter<JavaTarget, Integer> b = one(); return "same object: " + (a == b) + ", same class: " + (a.getClass() == b.getClass()); }
 static q.Paths.Getter<JavaTarget, Integer> one() { return JavaTarget::getNumber; }
}
