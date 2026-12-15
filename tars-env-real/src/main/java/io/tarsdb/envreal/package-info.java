/**
 * The real implementation of {@code Env}: real files with {@code FileChannel.force()}, TCP, the
 * system clock and threads.
 *
 * <p>Design sections 5.2, 5.7 and 11. Built in milestone 8. Not a core module: real I/O is allowed
 * here and only here.
 */
package io.tarsdb.envreal;
