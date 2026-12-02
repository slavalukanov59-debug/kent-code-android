package ai.kent.code;

import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Two recent transient server errors temporarily suspend this account/model before another billable attempt. */
final class ProviderCircuit {
    static final ProviderCircuit SHARED = new ProviderCircuit(System::nanoTime);
    private static final long WINDOW = TimeUnit.SECONDS.toNanos(60);
    private static final long COOLDOWN = TimeUnit.SECONDS.toNanos(30);
    private final Map<String, Failure> recent = new LinkedHashMap<>();
    private final LongSupplier clock;
    private static final class Failure {
        final long last;
        final boolean open;
        Failure(long last, boolean open) { this.last = last; this.open = open; }
    }
    static final class Paused extends IOException {
        Paused(long seconds) { super("Сервер несколько раз вернул временную ошибку. Повторите запуск через " + seconds + " с."); }
    }
    ProviderCircuit(LongSupplier clock) { this.clock = clock; }

    private static String key(ConnectionProfile p, String model) { return p.id + "\n" + p.upstreams + "\n" + model; }

    synchronized void before(ConnectionProfile profile, String model) throws Paused {
        String key = key(profile,model);
        Failure state = recent.get(key);
        if (state == null) return;
        long age = clock.getAsLong() - state.last;
        if (age >= (state.open ? COOLDOWN : WINDOW)) recent.remove(key);
        else if (state.open) throw new Paused(1 + TimeUnit.NANOSECONDS.toSeconds(COOLDOWN - age - 1));
    }

    synchronized void observed(ConnectionProfile profile, String model, int status, boolean retryable) {
        String key = key(profile,model);
        if (status < 500 || !retryable) {
            recent.remove(key);
            return;
        }
        long now = clock.getAsLong();
        Failure prior = recent.remove(key);
        boolean open = prior != null && now - prior.last < (prior.open ? COOLDOWN : WINDOW);
        if (recent.size() >= 128) {
            Iterator<String> oldest = recent.keySet().iterator();
            oldest.next(); oldest.remove();
        }
        recent.put(key,new Failure(now,open));
    }
}
