// SPDX-License-Identifier: Apache-2.0
package org.bikesched.internal.database;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.bikesched.BikeschedException;
import org.bikesched.history.Actor;
import org.bikesched.history.ActorType;
import org.bikesched.history.JobAction;
import org.bikesched.history.StepAction;
import org.bikesched.internal.database.HistoryStore.Change;
import org.bikesched.internal.util.ValidationUtil;
import org.bikesched.job.JobState;
import org.bikesched.job.StepState;
import org.jspecify.annotations.Nullable;

/**
 * Concurrency keys of jobs: an unfinished job with a key holds a slot of it, unless it is {@code
 * HELD}. The first held job gets a slot once fewer jobs hold one than its own limit allows. Used by
 * {@link JobStore} in its own transactions.
 *
 * <p>Every transaction changing who holds a slot (a job scheduled, retried or ended, a held job
 * cancelled) first takes the key's advisory lock, then reads the key's jobs in statements of their
 * own, which under {@code READ COMMITTED} see what the earlier holders of the lock committed. Locks
 * are taken in one order: the row of an ending job, the key, held jobs.
 */
final class ConcurrencyStore {

  // With a snapshot older than the lock, a job could be held next to a slot freed meanwhile. Must
  // be the first statement of a transaction.
  private static final String READ_COMMITTED_SQL = "set transaction isolation level read committed";

  private static final String LOCK_KEY_SQL =
      "select pg_advisory_xact_lock(hashtextextended('bikesched-concurrency:' || ?, 0))";

  private static final String COUNT_SLOTS_SQL =
      """
            select count(*) from bikesched_jobs
             where concurrency_key = ? and finished_at is null and state <> 'HELD'""";

  private static final String FIND_PLACE_SQL =
      """
            select coalesce((select concurrency_position from bikesched_jobs
                              where concurrency_key = ? and state = 'HELD'
                              order by concurrency_position desc
                              limit 1), 0) as last_held,
                   (%s) as slots"""
          .formatted(COUNT_SLOTS_SQL);

  // Admits the first held job if its limit allows, due at the time it was scheduled for.
  private static final String ADMIT_SQL =
      """
            update bikesched_jobs set state = 'SCHEDULED', updated_at = now()
             where id = (select id from bikesched_jobs
                          where concurrency_key = ? and state = 'HELD'
                          order by concurrency_position
                          limit 1)
               and concurrency_limit > (%s)
            returning id, name, scheduled_at"""
          .formatted(COUNT_SLOTS_SQL);

  private static final String FIND_HELD_SQL =
      """
            select concurrency_key from bikesched_jobs
             where id = ? and state = 'HELD' and concurrency_key is not null""";

  // A retried job may have steps its earlier attempts left unfinished, e.g. an event wait. Runs
  // before CANCEL_HELD_SQL, as publishing an event locks steps before their job. The key is locked,
  // so the job is not admitted in between.
  private static final String CANCEL_STEPS_SQL =
      """
            update bikesched_steps set state = 'CANCELLED', locked_by_node_id = null, finished_at = now()
             where job_id = ? and state in ('WAITING', 'RUNNING')
               and exists (select 1 from bikesched_jobs where id = ? and state = 'HELD')
            returning id""";

  private static final String CANCEL_HELD_SQL =
      """
            update bikesched_jobs
               set state = 'CANCELLED', cancel_requested_at = now(), cancel_message = ?, last_error = ?,
                   finished_at = now(), updated_at = now()
             where id = ? and state = 'HELD'""";

  private final DatabaseAccess access;
  private final HistoryStore history;

  ConcurrencyStore(DatabaseAccess access, HistoryStore history) {
    this.access = access;
    this.history = history;
  }

  /**
   * Where a job starts.
   *
   * @param state {@code SCHEDULED}, or {@code HELD} until it gets a slot of its concurrency key
   * @param position its place among the held jobs of the key, {@code null} without a key
   */
  record Place(JobState state, @Nullable Long position) {

    /** The place of a job without a concurrency key. */
    static final Place WITHOUT_KEY = new Place(JobState.SCHEDULED, null);

    boolean isHeld() {
      return state == JobState.HELD;
    }
  }

  /**
   * Runs the work in a transaction of its own that may take a key's lock: {@code READ COMMITTED}
   * whatever the connection's default is.
   */
  <T extends @Nullable Object> T inTransaction(
      Sql.Work<T> work, DatabaseAccess.SqlExceptionHandler onFailure) {
    return access.inTransaction(
        db -> {
          db.execute(READ_COMMITTED_SQL);
          return work.run(db);
        },
        onFailure);
  }

  /**
   * Locks the key until the transaction ends and returns the place of a job about to be stored in
   * it: at the back, or with a slot if no job is held and the limit allows it.
   */
  Place place(Sql db, ConcurrencyKey key) throws SQLException {
    db.execute(LOCK_KEY_SQL, key.key());
    return db.one(
            FIND_PLACE_SQL,
            row -> {
              long lastHeld = row.longValue("last_held");
              boolean free = lastHeld == 0 && row.longValue("slots") < key.limit();
              return new Place(free ? JobState.SCHEDULED : JobState.HELD, lastHeld + 1);
            },
            key.key(),
            key.key())
        .orElseThrow();
  }

  /**
   * After a job holding a slot of the key ended in the caller's transaction: locks the key and
   * gives the slot to the next held job.
   */
  void slotFreed(Sql db, UUID jobId, String key) throws SQLException {
    db.execute(LOCK_KEY_SQL, key);
    admit(db, key, jobId);
  }

  /**
   * Admits held jobs of the locked key in order while their limits allow it: usually one per freed
   * slot, more if the jobs have different limits.
   *
   * @param causedBy the job that made room
   */
  private void admit(Sql db, String key, UUID causedBy) throws SQLException {
    List<Change> changes = new ArrayList<>();
    Optional<Admitted> next = admitNext(db, key);
    while (next.isPresent()) {
      Admitted job = next.get();
      db.due(job.name(), job.scheduledAt());
      changes.add(
          Change.job(job.id(), JobAction.ADMITTED, JobState.SCHEDULED, 0, ActorType.NODE)
              .causedBy(causedBy)
              .dueAt(job.scheduledAt()));
      next = admitNext(db, key);
    }
    history.record(db, changes);
  }

  private static Optional<Admitted> admitNext(Sql db, String key) throws SQLException {
    return db.one(
        ADMIT_SQL,
        row -> new Admitted(row.uuid("id"), row.string("name"), row.instant("scheduled_at")),
        key,
        key);
  }

  /** A row of {@code ADMIT_SQL}. */
  private record Admitted(UUID id, String name, Instant scheduledAt) {}

  /**
   * Cancels a job held by its concurrency key, with its unfinished steps: it ends {@code CANCELLED}
   * right away. It held no slot, but the job behind it may have a higher limit and get one now.
   *
   * @param jobId the job
   * @param message why it is cancelled, may be {@code null}
   * @param actor the user cancelling it, {@code null} for the application
   * @return whether the job was held by a concurrency key
   */
  boolean cancelHeld(UUID jobId, @Nullable String message, @Nullable Actor actor) {
    return inTransaction(
        db -> {
          Optional<String> key = db.one(FIND_HELD_SQL, row -> row.string("concurrency_key"), jobId);
          if (key.isEmpty()) {
            return false;
          }
          db.execute(LOCK_KEY_SQL, key.get());
          BatchStore.lockWaitingBatches(db, jobId); // before their item steps
          List<Change> steps =
              db.list(
                  CANCEL_STEPS_SQL,
                  row ->
                      Change.step(
                              jobId,
                              row.uuid("id"),
                              StepAction.CANCELLED,
                              StepState.CANCELLED,
                              ActorType.APPLICATION)
                          .actor(actor),
                  jobId,
                  jobId);
          history.record(db, steps);
          String truncated = ValidationUtil.truncateMessage(message);
          if (db.update(CANCEL_HELD_SQL, truncated, truncated, jobId) == 0) {
            return false; // admitted or cancelled meanwhile
          }
          history.record(
              db,
              Change.job(jobId, JobAction.CANCELLED, JobState.CANCELLED, 0, ActorType.APPLICATION)
                  .actor(actor)
                  .message(message));
          admit(db, key.get(), jobId);
          return true;
        },
        e -> new BikeschedException("Cancelling bikesched job " + jobId + " failed", e));
  }
}
