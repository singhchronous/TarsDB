/**
 * The {@link io.tarsdb.env.Env} interface: the only door from database logic to the outside world.
 *
 * <p>Design section 5.2. Two implementations exist: the real runtime ({@code tars-env-real}) and the
 * simulator ({@code tars-sim}). Core module: obeys the determinism rules of design section 5.4.
 */
package io.tarsdb.env;
