import java.nio.file.*;
import java.util.*;

public class Run {
    public static void main(String[] args) throws Exception {
        for (String lang : new String[] {"kotlin", "java"}) {
            System.out.println("== " + (lang.equals("kotlin") ? "Kotlin" : "Java"));
            String dir = lang.equals("kotlin") ? "k" : "j";
            String errors = Files.readString(Path.of("out/" + dir + ".errors.log"));
            for (String line : Files.readAllLines(Path.of("shapes/" + lang + ".txt"))) {
                String name = line.substring(0, line.indexOf('\t'));
                String expr = line.substring(line.indexOf('\t') + 1);
                String file = "shapes/" + dir + "/" + name + (lang.equals("kotlin") ? ".kt" : ".java");
                String result;
                int at = errors.indexOf(file);
                if (at >= 0) {
                    String rest = errors.substring(at);
                    String[] more = rest.split("\n");
                    StringBuilder message = new StringBuilder(more[0].substring(more[0].indexOf("error:") + 6).trim());
                    for (int i = 1; i < more.length; i++) {
                        String m = more[i].trim();
                        if (more[i].startsWith("shapes/") || m.matches("\\d+ errors?") || more[i].startsWith("Note:")) break;
                        if (m.startsWith("symbol:") || m.startsWith("location:") || m.startsWith("reason:") || m.contains("cannot be converted") || m.contains("is not compatible") || m.contains("both method")) message.append(" | ").append(m.replaceAll("\\s+", " "));
                    }
                    result = "DOES NOT COMPILE: " + message;
                } else {
                    try {
                        Object value;
                        if (lang.equals("kotlin")) {
                            String cls = "s." + Character.toUpperCase(name.charAt(0)) + name.substring(1) + "Kt";
                            value = Class.forName(cls).getMethod(name).invoke(null);
                        } else {
                            value = Class.forName("s." + name).getMethod("run").invoke(null);
                        }
                        result = String.valueOf(value);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        result = "COMPILES, FAILS AT RUN TIME: " + e.getCause();
                    }
                }
                System.out.println(name + " | " + expr + " | " + result);
            }
        }
        boolean reflect;
        try { Class.forName("kotlin.reflect.jvm.internal.KClassImpl"); reflect = true; } catch (ClassNotFoundException e) { reflect = false; }
        System.out.println("kotlin-reflect on the run-time class path: " + reflect);
    }
}
