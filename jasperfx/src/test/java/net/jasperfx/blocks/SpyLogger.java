package net.jasperfx.blocks;

import java.util.List;
import java.util.ResourceBundle;
import java.util.concurrent.CopyOnWriteArrayList;

/** CoreTests' SpyLogger: keeps what was logged. */
final class SpyLogger implements System.Logger {
    record Entry(Level level, String message, Throwable thrown) { }

    final List<Entry> entries = new CopyOnWriteArrayList<>();

    List<String> messages(Level level) {
        return entries.stream().filter(entry -> entry.level() == level).map(Entry::message).toList();
    }

    boolean logged(Class<? extends Throwable> type) {
        return entries.stream().anyMatch(entry -> type.isInstance(entry.thrown()));
    }

    @Override public String getName() { return "spy"; }
    @Override public boolean isLoggable(Level level) { return true; }
    @Override public void log(Level level, ResourceBundle bundle, String msg, Throwable thrown) { entries.add(new Entry(level, msg, thrown)); }
    @Override public void log(Level level, ResourceBundle bundle, String format, Object... params) { entries.add(new Entry(level, format, null)); }
}
