package s;
import q.*;
import m.*;
import static q.Paths.*;
public class j39h_typed_record {
 public static Object run() { return
    typed(TargetRecord::inner).then(TargetRecord.InnerRecord::number).gt(5);
 }
}
