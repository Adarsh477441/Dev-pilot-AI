package devPilot.backend.services.indexing;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Recognises "too many requests" failures from the embedding provider and works out how long to wait.
 */
final class RateLimitErrors {

    private static final Pattern RETRY_IN = Pattern.compile(
            "retry in ([0-9]+(?:\\.[0-9]+)?)\\s*s", Pattern.CASE_INSENSITIVE);

    private static final long DEFAULT_DELAY_MS = 30_000L;
    private static final long EXTRA_MS = 1_000L;
    /** Waits longer than this usually mean a daily quota, which retrying will not fix. */
    private static final long MAX_DELAY_MS = 300_000L;

    private RateLimitErrors() {
    }

    /**
     * @return milliseconds to wait before retrying, or -1 when the error is not a retryable rate limit
     */
    static long retryDelayMs(Throwable error) {
        boolean rateLimited = false;
        long suggestedMs = -1L;

        Throwable current = error;
        for (int depth = 0; current != null && depth < 10; depth++, current = current.getCause()) {
            String message = current.getMessage();
            if (message == null) {
                continue;
            }
            String lower = message.toLowerCase(Locale.ROOT);
            if (lower.contains("429")
                    || lower.contains("resource_exhausted")
                    || lower.contains("quota")
                    || lower.contains("rate limit")
                    || lower.contains("too many requests")) {
                rateLimited = true;
            }
            Matcher matcher = RETRY_IN.matcher(message);
            if (matcher.find()) {
                suggestedMs = (long) (Double.parseDouble(matcher.group(1)) * 1000.0);
            }
        }

        if (!rateLimited) {
            return -1L;
        }
        long delay = suggestedMs >= 0 ? suggestedMs + EXTRA_MS : DEFAULT_DELAY_MS;
        return delay > MAX_DELAY_MS ? -1L : delay;
    }
}
