package dev.aicraft.v1;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** The integrated server publishes a read-only view to the client in the same process. */
public final class SessionFeed {
    public record Event(String kind, String text) {}
    public record Task(String id, String instruction, String state, boolean current) {}
    public record Machine(String id, String name, String state, boolean verified, boolean fault) {}
    public record Checkpoint(String id,String state) {}
    public record Snapshot(long revision, boolean available, List<Task> tasks, List<Event> events,
                           List<Machine> machines,List<Checkpoint> checkpoints) {}
    private record Entry(String task, Event event) {}

    private static final int LIMIT = 256;
    private static final ArrayDeque<Entry> events = new ArrayDeque<>(LIMIT);
    private static List<Task> tasks = List.of();
    private static List<Machine> machines = List.of();
    private static List<Checkpoint> checkpoints=List.of();
    private static volatile long revision;
    private static boolean available;

    private SessionFeed() {}

    static synchronized void publish(String task, String kind, String text) {
        String line = text.replace('\n', ' ').replace('\r', ' ').strip();
        if (line.length() > 240) line = line.substring(0, 239) + "…";
        events.addLast(new Entry(task, new Event(kind, line)));
        if (events.size() > LIMIT) events.removeFirst();
        revision++;
    }

    private static volatile String progress="";
    public static String progress(){return progress;}
    static synchronized void goal(List<Task> rows,String text) {
        progress=text;
        available = true;
        tasks = List.copyOf(rows);
        revision++;
    }

    public static long revision() { return revision; }

    static synchronized void machines(List<Machine> rows,List<Checkpoint> personal) {
        if (machines.equals(rows) && checkpoints.equals(personal)) return;
        machines = List.copyOf(rows);
        checkpoints=List.copyOf(personal);
        revision++;
    }

    public static synchronized Snapshot snapshot() {
        String current = !tasks.isEmpty() && tasks.getFirst().current() ? tasks.getFirst().id() : null;
        var recent = new ArrayList<Event>();
        for (var iterator = events.descendingIterator(); iterator.hasNext() && recent.size() < 12;) {
            var entry = iterator.next();
            if (current == null || current.equals(entry.task()) || entry.task() == null || entry.task().isEmpty()) {
                recent.add(entry.event());
            }
        }
        return new Snapshot(revision, available, tasks, List.copyOf(recent.reversed()), machines,checkpoints);
    }

    static synchronized void clear() {
        events.clear();progress="";
        available = false;
        tasks = List.of();
        machines = List.of();
        checkpoints=List.of();
        revision++;
    }
}
