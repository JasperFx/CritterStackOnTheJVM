package subjects.java;

public class NestedLedger {
    public java.util.UUID id;
    public long total;
    public NestedLedger() {}
    public void apply(NestedEvents.Booked e) { total += e.amount(); }
}
