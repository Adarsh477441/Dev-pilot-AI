package devPilot.backend.services.indexing;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Keeps embedding calls under the provider's requests-per-minute quota.
 *
 * <p>Free embedding tiers (for example Gemini) count every embedded text as one request and
 * allow only about 100 per minute. Without throttling, indexing fires batches as fast as it can,
 * gets HTTP 429, and the whole job fails. This class uses a sliding 60-second window, so the
 * limit is respected at any moment and not only on average.
 *
 * <p>Set {@code app.indexing.embeddings-per-minute=0} to disable throttling (paid tiers).
 */
@Component
public class EmbeddingRateLimiter {

    private static final long WINDOW_MS = 60_000L;
    private static final long SAFETY_MS = 50L;

    private final int limitPerMinute;
    private final Deque<Long> grants = new ArrayDeque<>();

    public EmbeddingRateLimiter(@Value("${app.indexing.embeddings-per-minute:80}") int limitPerMinute) {
        this.limitPerMinute = limitPerMinute;
    }

    /** Largest batch that can ever be granted at once (the per-minute limit, or unlimited when disabled). */
    public int maxBatchSize() {
        return limitPerMinute <= 0 ? Integer.MAX_VALUE : limitPerMinute;
    }

    /** Blocks until {@code count} more embeddings fit inside the current one-minute window. */
    public void acquire(int count) {
        if (limitPerMinute <= 0 || count <= 0) {
            return;
        }
        int needed = Math.min(count, limitPerMinute);

        while (true) {
            long waitMs;
            synchronized (this) {
                long now = System.currentTimeMillis();
                purgeExpired(now);

                if (grants.size() + needed <= limitPerMinute) {
                    for (int i = 0; i < needed; i++) {
                        grants.addLast(now);
                    }
                    return;
                }

                // Wait until enough of the oldest grants leave the window.
                int mustExpire = grants.size() + needed - limitPerMinute;
                waitMs = nth(mustExpire) + WINDOW_MS - now + SAFETY_MS;
            }
            sleep(Math.max(waitMs, SAFETY_MS));
        }
    }

    private void purgeExpired(long now) {
        while (!grants.isEmpty() && now - grants.peekFirst() >= WINDOW_MS) {
            grants.pollFirst();
        }
    }

    /** Timestamp of the n-th oldest grant (1-based). */
    private long nth(int n) {
        Iterator<Long> it = grants.iterator();
        long value = 0L;
        for (int i = 0; i < n && it.hasNext(); i++) {
            value = it.next();
        }
        return value;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for embedding quota", e);
        }
    }
}
