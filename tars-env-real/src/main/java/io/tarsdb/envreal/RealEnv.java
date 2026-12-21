package io.tarsdb.envreal;

import io.tarsdb.env.Clock;
import io.tarsdb.env.Env;
import io.tarsdb.env.Network;
import io.tarsdb.env.RandomSource;
import io.tarsdb.env.Storage;
import io.tarsdb.env.TaskRunner;
import io.tarsdb.env.Timers;

/**
 * The real {@link Env} of one node (design 5.2): the parts made elsewhere, put together. The server builds
 * it; the core sees only the interface.
 */
public record RealEnv(
        Clock clock, Timers timers, RandomSource random, Storage storage, Network network, TaskRunner background)
        implements Env {}
