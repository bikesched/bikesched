// SPDX-License-Identifier: Apache-2.0
package org.bikesched.job;

import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.bikesched.BikeschedException;
import org.jspecify.annotations.Nullable;

/**
 * Builds a job stored in the caller's transaction, obtained via {@link
 * JobBuilder#connection(Connection)}: the job becomes visible to the pollers only once the caller
 * commits, and disappears if the caller rolls back. bikesched does not commit, roll back or close
 * the connection, nor change its auto-commit mode.
 *
 * <p>Every {@code schedule} call stores a new job, unless the builder has an {@link
 * #idempotencyKey(String) idempotency key}. Not thread-safe.
 *
 * @param <P> the payload type: {@code Object} for a job name given as a string, the payload class
 *     of a {@link TypedJob}
 */
public interface TransactionalJobBuilder<P extends @Nullable Object>
    extends JobHandlerSettings<TransactionalJobBuilder<P>, P> {

  /**
   * Sets an idempotency key: while a job of this name has the key, scheduling returns that job's id
   * instead of storing another one, see {@link IdempotentJobBuilder}. If a concurrent transaction
   * stores a job with the same key, scheduling waits until that transaction ends; a job stored in a
   * transaction that rolls back leaves the key free.
   *
   * @param idempotencyKey the key, unique per job name, not blank, at most 500 characters
   * @return this builder
   * @throws IllegalArgumentException if the key is blank or too long
   */
  TransactionalJobBuilder<P> idempotencyKey(String idempotencyKey);

  /**
   * Limits how many jobs with the same key run at a time, in scheduling order, see {@link
   * JobBuilder#concurrencyKey(String, int)}.
   *
   * <p>The key stays locked until the caller's transaction ends. Until then, other transactions
   * scheduling or ending jobs of the key wait, so schedule these jobs last and commit soon: a
   * transaction that afterwards waits for one of them, e.g. by scheduling the same job without this
   * connection, blocks itself or deadlocks. The connection must not be in auto-commit mode and must
   * use the isolation level {@code READ COMMITTED}, PostgreSQL's default; {@code schedule} throws
   * an {@link IllegalArgumentException} otherwise.
   *
   * @param key the key, shared by jobs of any name, not blank, at most 500 characters
   * @param limit how many jobs of the key, including this one, may hold a slot, at least 1
   * @return this builder
   * @throws IllegalArgumentException if the key is blank or too long or the limit is below 1
   */
  TransactionalJobBuilder<P> concurrencyKey(String key, int limit);

  /**
   * Schedules the job to run as soon as possible once the caller's transaction commits.
   *
   * @return the id of the scheduled job, or of the existing job with the idempotency key
   * @throws IllegalArgumentException if no handler is set nor registered for the job name and it is
   *     no {@linkplain org.bikesched.BikeschedBuilder#remoteJobNames(String...) remote job name}
   * @throws BikeschedException if the job cannot be stored, e.g. because the payload is not valid
   *     JSON; PostgreSQL then aborts the caller's transaction, which has to be rolled back
   * @throws IllegalStateException if the {@link org.bikesched.Bikesched} is closed
   */
  UUID schedule();

  /**
   * Schedules the job to run at or after the given time, once the caller's transaction commits.
   *
   * @param at the earliest time the job may run
   * @return the id of the scheduled job, or of the existing job with the idempotency key
   * @throws IllegalArgumentException if no handler is set nor registered for the job name and it is
   *     no {@linkplain org.bikesched.BikeschedBuilder#remoteJobNames(String...) remote job name}
   * @throws BikeschedException if the job cannot be stored, e.g. because the payload is not valid
   *     JSON; PostgreSQL then aborts the caller's transaction, which has to be rolled back
   * @throws IllegalStateException if the {@link org.bikesched.Bikesched} is closed
   */
  UUID schedule(Instant at);

  /**
   * Schedules the job to run once the given delay has passed, once the caller's transaction
   * commits.
   *
   * @param delay how long to wait before the job may run, not negative
   * @return the id of the scheduled job, or of the existing job with the idempotency key
   * @throws IllegalArgumentException if the delay is negative or no handler is set nor registered
   *     for the job name and it is no {@linkplain
   *     org.bikesched.BikeschedBuilder#remoteJobNames(String...) remote job name}
   * @throws BikeschedException if the job cannot be stored, e.g. because the payload is not valid
   *     JSON; PostgreSQL then aborts the caller's transaction, which has to be rolled back
   * @throws IllegalStateException if the {@link org.bikesched.Bikesched} is closed
   */
  UUID schedule(Duration delay);
}
