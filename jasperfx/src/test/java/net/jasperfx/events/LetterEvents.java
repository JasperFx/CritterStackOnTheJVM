package net.jasperfx.events;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** EventTests/Events.cs, {@code LetterEvents}: the A/B/C/D/E events a text spells, each in its envelope. */
public final class LetterEvents {
    private LetterEvents() {}

    public static List<Event<?>> toLetterEventsWithWrapper(String text) {
        var events = new ArrayList<Event<?>>();
        for (char character : text.toLowerCase(Locale.ROOT).toCharArray()) {
            switch (character) {
                case 'a' -> events.add(Event.of(new AEvent()));
                case 'b' -> events.add(Event.of(new BEvent()));
                case 'c' -> events.add(Event.of(new CEvent()));
                case 'd' -> events.add(Event.of(new DEvent()));
                case 'e' -> events.add(Event.of(new EEvent()));
                default -> { }
            }
        }
        return events;
    }

    // ---- EventTests/TestingSupport/LetterCounts.cs and EventSliceTests.cs

    public record User(String userName, String realName) {}

    public record Assigned(String userName) {}

    public record AssignedToUser(User user) {}

    public record MultipleAssigned(List<String> userNames) {}

    public record StringId(String value) {}

    public record GuidId(java.util.UUID value) {}

    public static final class LetterCounts {
        public User user;
        public int aCount;
        public int bCount;
        public int cCount;
        public int dCount;
    }

    /** EventTests/Events.cs, {@code SimpleAggregate}. */
    public static final class SimpleAggregate {
        public java.util.UUID id;
        public int version;
        public int aCount;
        public int bCount;
        public int cCount;
        public int dCount;
        public int eCount;
    }
}
