package subjects.java;

import java.util.UUID;

/** Q2: a Java self-aggregating type with conventional methods, processed by KSP in a Gradle build. */
public class JavaLedger {
    public UUID id;
    public long balance;
    public int entries;

    public JavaLedger() {}

    public static JavaLedger create(Started e) {
        JavaLedger l = new JavaLedger();
        l.balance = e.opening();
        l.entries = 1;
        return l;
    }

    public void apply(Credited e) {
        balance += e.amount();
        entries++;
    }

    public boolean shouldDelete(Archived e) {
        return true;
    }
}
