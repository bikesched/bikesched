// SPDX-License-Identifier: Apache-2.0
package org.bikesched.job;

import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.bikesched.BikeschedException;
import org.jspecify.annotations.Nullable;

/**
 * Builds a one-off job with a concurrency key, obtained via {@link
 * JobBuilder#concurrencyKey(String, int)}, which describes the key. A recurring job cannot have
 * one: this builder has no {@code schedule(Recurrence)}; its handler can schedule a job with a key
 * instead.
 *
 * <p>Every {@code schedule} call stores a new job. Not thread-safe.
 *
 * @param <P> the payload type: {@code Object} for a job name given as a string, the payload class
 *     of a {@link TypedJob}
 */
public interface ConcurrencyKeyJobBuilder<P extends @Nullable Object>
    extends JobHandlerSettings<ConcurrencyKeyJobBuilder<P>, P> {

  /**
   * Continues with an idempotency key, see {@link JobBuilder#idempotencyKey(String)}.
   *
   * @param idempotencyKey the key, unique per job name, not blank, at most 500 characters
   * @return a builder with the settings made so far, scheduling the job unless the key is taken
   * @throws IllegalArgumentException if the key is blank or too long
   */
  IdempotentJobBuilder<P> idempotencyKey(String idempotencyKey);

  /**
   * Continues with storing the job in the caller's transaction, see {@link
   * JobBuilder#connection(Connection)} and {@link TransactionalJobBuilder#concurrencyKey(String,
   * int)}.
   *
   * @param connection the caller's connection, not in auto-commit mode
   * @return a builder with the settings made so far, storing the job on the connection
   */
  TransactionalJobBuilder<P> connection(Connection connection);

  /**
   * Schedules the job to run as soon as possible.
   *
   * @return the id of the scheduled job
   * @throws IllegalArgumentException if no handler is set nor registered for the job name and it is
   *     no {@linkplain org.bikesched.BikeschedBuilder#remoteJobNames(String...) remote job name}
   * @throws BikeschedException if the job cannot be stored, e.g. because the payload is not valid
   *     JSON
   * @throws IllegalStateException if the {@link org.bikesched.Bikesched} is closed
   */
  UUID schedule();

  /**
   * Schedules the job to run at or after the given time.
   *
   * @param at the earliest time the job may run
   * @return the id of the scheduled job
   * @throws IllegalArgumentException if no handler is set nor registered for the job name and it is
   *     no {@linkplain org.bikesched.BikeschedBuilder#remoteJobNames(String...) remote job name}
   * @throws BikeschedException if the job cannot be stored, e.g. because the payload is not valid
   *     JSON
   * @throws IllegalStateException if the {@link org.bikesched.Bikesched} is closed
   */
  UUID schedule(Instant at);

  /**
   * Schedules the job to run once the given delay has passed.
   *
   * @param delay how long to wait before the job may run, not negative
   * @return the id of the scheduled job
   * @throws IllegalArgumentException if the delay is negative or no handler is set nor registered
   *     for the job name and it is no {@linkplain
   *     org.bikesched.BikeschedBuilder#remoteJobNames(String...) remote job name}
   * @throws BikeschedException if the job cannot be stored, e.g. because the payload is not valid
   *     JSON
   * @throws IllegalStateException if the {@link org.bikesched.Bikesched} is closed
   */
  UUID schedule(Duration delay);
}
