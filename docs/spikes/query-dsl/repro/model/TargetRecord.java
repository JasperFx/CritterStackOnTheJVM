package m;
import java.util.List;
public record TargetRecord(int number, String name, InnerRecord inner, List<ChildRecord> children) {
    public record InnerRecord(int number, String name) {}
    public record ChildRecord(int number) {}
    public record SummaryRecord(String name, int number) {}
}
