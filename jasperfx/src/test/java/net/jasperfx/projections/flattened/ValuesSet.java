package net.jasperfx.projections.flattened;

import java.time.Instant;
import java.util.UUID;

/** EventSourcingTests/Projections/Flattened/ValuesSet.cs. Its members are read through getters. */
public class ValuesSet {
    private int a;
    private int b;
    private int c;
    private int d;
    private String name;
    private UUID guid = UUID.randomUUID();
    private Instant time = Instant.now();

    public ValuesSet() {
    }

    public ValuesSet(int a, int b, int c, int d) {
        this.a = a;
        this.b = b;
        this.c = c;
        this.d = d;
    }

    public int getA() { return a; }
    public int getB() { return b; }
    public int getC() { return c; }
    public int getD() { return d; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public UUID getGuid() { return guid; }
    public Instant getTime() { return time; }
}
