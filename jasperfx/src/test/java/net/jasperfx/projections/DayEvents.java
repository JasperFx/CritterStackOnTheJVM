package net.jasperfx.projections;

import java.util.List;

/** EventTests/TestingSupport: the trip events that a projection groups by day, and the document they build. */
public final class DayEvents {
    private DayEvents() {}

    public interface DayEvent { int day(); }

    public enum Direction { NORTH, SOUTH, EAST, WEST }

    public record TripStarted(int day) implements DayEvent {}

    public record TripEnded(int day, String state) implements DayEvent {}

    public record Movement(Direction direction, double distance) {}

    public record Stop(String state, int duration) {}

    public record Travel(int day, List<Movement> movements, List<Stop> stops) implements DayEvent {}

    /** EventTests/Projections/MultiStreamProjectionTests.cs, {@code Day}. */
    public static final class Day {
        public long version;
        public int id;
        public int started;
        public int ended;
        public int stops;
        public double north;
        public double east;
        public double west;
        public double south;
    }
}
