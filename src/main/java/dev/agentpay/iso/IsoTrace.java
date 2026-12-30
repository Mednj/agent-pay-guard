package dev.agentpay.iso;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/** The latest messages, for the dashboard. Card numbers are masked before they get here. */
public final class IsoTrace {
    private static final int SIZE = 30;

    public record Line(Instant at, boolean sent, String text) {}

    private final Deque<Line> lines = new ArrayDeque<>();
    private final Clock clock;

    public IsoTrace(Clock clock) {
        this.clock = clock;
    }

    synchronized void add(boolean sent, String text) {
        lines.addLast(new Line(clock.instant(), sent, text));
        if (lines.size() > SIZE) {
            lines.removeFirst();
        }
    }

    public synchronized List<Line> lines() {
        return List.copyOf(lines);
    }
}
