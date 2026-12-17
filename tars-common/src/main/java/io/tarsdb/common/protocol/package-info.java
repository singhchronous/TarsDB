/**
 * What clients and nodes say to each other (design 9.5, 11.1): requests, results, and their byte format.
 *
 * <p>It lives here, below both the client library and the node, so that neither depends on the other
 * (design 5.3, ADR 0041).
 */
package io.tarsdb.common.protocol;
