package io.tarsdb.envreal;

import io.tarsdb.env.RandomSource;
import java.security.SecureRandom;
import java.util.SplittableRandom;

/**
 * {@link RandomSource} for a real node (design 5.2): a fast generator seeded once from the operating system's
 * secure randomness, so two nodes started at the same moment still pick different election timeouts. Used on
 * the event loop only, so it needs no locking.
 */
public final class SeededRandom implements RandomSource {

    private final SplittableRandom random = new SplittableRandom(new SecureRandom().nextLong());

    @Override
    public long nextLong() {
        return random.nextLong();
    }
}
