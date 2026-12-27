package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j18_record_nested {
 public static Object run() { return
    path(TargetRecord::inner).then(TargetRecord.InnerRecord::name).eq("a");
 }
}
