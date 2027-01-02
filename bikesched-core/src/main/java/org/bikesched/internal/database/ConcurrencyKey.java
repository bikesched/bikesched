// SPDX-License-Identifier: Apache-2.0
package org.bikesched.internal.database;

/**
 * The concurrency key of a job to be scheduled.
 *
 * @param key the key, shared by jobs of any name
 * @param limit the job gets a slot once fewer jobs of the key hold one
 */
public record ConcurrencyKey(String key, int limit) {}
