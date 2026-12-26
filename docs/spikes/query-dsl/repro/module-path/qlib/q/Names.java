package q;
import java.io.*;
import java.lang.invoke.SerializedLambda;
public final class Names {
    public interface Getter<T, V> extends Serializable { V get(T instance); }
    public static <T, V> String memberOf(Getter<T, V> lambda) {
        String direct;
        try {
            var writeReplace = lambda.getClass().getDeclaredMethod("writeReplace");
            writeReplace.setAccessible(true);
            SerializedLambda s = (SerializedLambda) writeReplace.invoke(lambda);
            direct = s.getImplClass() + "#" + s.getImplMethodName();
        } catch (Exception e) { direct = "UNREADABLE (" + e.getClass().getSimpleName() + ")"; }
        String stream;
        try {
            SerializedLambda[] found = new SerializedLambda[1];
            try (var out = new ObjectOutputStream(OutputStream.nullOutputStream()) {
                { enableReplaceObject(true); }
                @Override protected Object replaceObject(Object o) { if (o instanceof SerializedLambda s) { found[0] = s; return null; } return o; }
            }) { out.writeObject(lambda); }
            stream = found[0].getImplClass() + "#" + found[0].getImplMethodName();
        } catch (Exception e) { stream = "UNREADABLE (" + e + ")"; }
        return "writeReplace by reflection: " + direct + " ; through ObjectOutputStream: " + stream;
    }
}
