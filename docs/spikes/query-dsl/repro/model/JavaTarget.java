package m;
import java.util.List;
public class JavaTarget {
    public int field;
    public int getNumber() { return 0; }
    public Integer getBoxed() { return 0; }
    public String getName() { return ""; }
    public boolean isOpen() { return false; }
    public JavaInner getInner() { return null; }
    public List<JavaChild> getChildren() { return List.of(); }
    public List<String> getTags() { return List.of(); }
    public static class JavaInner { public int getNumber() { return 0; } public String getName() { return ""; } }
    public static class JavaChild { public int getNumber() { return 0; } }
    public static class JavaSub extends JavaTarget { public String getOwn() { return ""; } }
}
