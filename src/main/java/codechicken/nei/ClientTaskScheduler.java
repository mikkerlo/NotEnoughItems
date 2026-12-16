package codechicken.nei;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Runs small client-side tasks a few ticks later, e.g. to look at a container again once the server answered a batch of
 * slot clicks.
 */
public class ClientTaskScheduler {

    private static class Task {

        int ticksLeft;
        final Runnable runnable;

        Task(int ticks, Runnable runnable) {
            this.ticksLeft = ticks;
            this.runnable = runnable;
        }
    }

    private static final List<Task> tasks = new ArrayList<>();

    private ClientTaskScheduler() {}

    public static void schedule(int ticks, Runnable runnable) {
        tasks.add(new Task(Math.max(1, ticks), runnable));
    }

    /** Called once per client tick. Tasks due in the same tick run in the order they were scheduled. */
    public static void tick() {
        if (tasks.isEmpty()) {
            return;
        }

        final List<Task> due = new ArrayList<>();
        final Iterator<Task> iterator = tasks.iterator();

        while (iterator.hasNext()) {
            final Task task = iterator.next();

            if (--task.ticksLeft <= 0) {
                iterator.remove();
                due.add(task);
            }
        }

        for (Task task : due) {
            try {
                task.runnable.run();
            } catch (RuntimeException e) {
                NEIClientConfig.logger.error("Scheduled NEI task failed", e);
            }
        }
    }
}
