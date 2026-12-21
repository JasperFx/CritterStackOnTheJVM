package critterstack.events;

import java.util.List;

/** Stand-in for EventTests' Travel: an event carrying child values. */
public record Travel(int day, List<Movement> movements) {
    public record Movement(String direction, double distance) {}

    public static Travel random(int day) {
        return new Travel(day, List.of(new Movement("East", 3.5), new Movement("North", 2)));
    }
}
