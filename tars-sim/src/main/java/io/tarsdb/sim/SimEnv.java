package io.tarsdb.sim;

import io.tarsdb.env.Clock;
import io.tarsdb.env.Env;
import io.tarsdb.env.Network;
import io.tarsdb.env.RandomSource;
import io.tarsdb.env.Storage;
import io.tarsdb.env.TaskRunner;
import io.tarsdb.env.Timers;

/** The environment one simulated node runs in: every piece controlled by the simulator (design 5.2). */
public record SimEnv(
        Clock clock, Timers timers, RandomSource random, Storage storage, Network network, TaskRunner background)
        implements Env {}
