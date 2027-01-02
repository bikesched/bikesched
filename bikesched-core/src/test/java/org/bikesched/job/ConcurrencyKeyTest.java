// SPDX-License-Identifier: Apache-2.0
package org.bikesched.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.bikesched.AbstractBikeschedTest;
import org.bikesched.Bikesched;
import org.bikesched.HistoryTesting;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Concurrency keys ({@link JobBuilder#concurrencyKey(String, int)}): at most {@code limit} jobs of
 * a key hold a slot, in scheduling order.
 */
class ConcurrencyKeyTest extends AbstractBikeschedTest {

  private static final Duration LATER = Duration.ofHours(1);

  private final String name = "concurrency-" + UUID.randomUUID();
  private final String key = "key-" + UUID.randomUUID();

  @AfterEach
  void deleteJobs() throws Exception {
    execute("delete from bikesched_jobs where name like '" + name + "%'");
  }

  @Test
  void jobsOfAKeyRunOneAfterAnotherInSchedulingOrderAcrossNamesAndNodes() throws Exception {
    Queue<String> started = new ConcurrentLinkedQueue<>();
    var running = new AtomicInteger();
    var overlapped = new AtomicBoolean();
    JobHandler handler =
        job -> {
          overlapped.compareAndSet(false, running.incrementAndGet() > 1);
          started.add(job.payload());
          Thread.sleep(5);
          running.decrementAndGet();
        };
    String other = name + "-other";
    try (Bikesched a = testNode("node-key-a").build();
        Bikesched b = testNode("node-key-b").build()) {
      for (Bikesched node : List.of(a, b)) {
        node.registerJobHandler(name, handler);
        node.registerJobHandler(other, handler);
      }
      List<String> scheduled = new ArrayList<>();
      for (int i = 0; i < 20; i++) {
        scheduled.add(String.valueOf(i));
        (i % 2 == 0 ? a : b)
            .newJob(i % 3 == 0 ? other : name)
            .payload(String.valueOf(i))
            .priority(i) // does not change the order within the key
            .concurrencyKey(key, 1)
            .schedule();
      }

      await().untilAsserted(() -> assertThat(succeeded()).isEqualTo(20));
      assertThat(started).containsExactlyElementsOf(scheduled);
      assertThat(overlapped).isFalse();
    }
  }

  @Test
  void concurrentlyScheduledAndEndingJobsNeverExceedTheLimitNorGetStuck() throws Exception {
    var running = new AtomicInteger();
    var most = new AtomicInteger();
    try (Bikesched a = testNode("node-key-limit-a").build();
        Bikesched b = testNode("node-key-limit-b").build()) {
      for (Bikesched node : List.of(a, b)) {
        node.registerJobHandler(
            name,
            job -> {
              most.accumulateAndGet(running.incrementAndGet(), Math::max);
              Thread.sleep(5);
              running.decrementAndGet();
            });
      }
      List<CompletableFuture<Void>> schedulers = new ArrayList<>();
      for (int t = 0; t < 4; t++) {
        Bikesched node = t % 2 == 0 ? a : b;
        schedulers.add(
            CompletableFuture.runAsync(
                () -> {
                  for (int i = 0; i < 25; i++) {
                    node.newJob(name).concurrencyKey(key, 3).schedule();
                  }
                }));
      }
      for (var scheduler : schedulers) {
        scheduler.get(30, TimeUnit.SECONDS);
      }

      await()
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(() -> assertThat(succeeded()).isEqualTo(100));
      assertThat(most).hasValueBetween(2, 3);
    }
  }

  @Test
  void aSleepingJobKeepsItsSlot() throws Exception {
    try (Bikesched bikesched = testNode("node-key-sleep").build()) {
      bikesched.registerJobHandler(name, job -> job.sleep("pause", LATER));
      UUID first = bikesched.newJob(name).concurrencyKey(key, 1).schedule();
      UUID second = bikesched.newJob(name).concurrencyKey(key, 1).schedule();

      awaitState(first, "WAITING");
      Thread.sleep(200);
      assertState(second, "HELD");
    }
  }

  @Test
  void aDelayedJobOccupiesItsSlotUntilItEnded() throws Exception {
    try (Bikesched bikesched = polling("node-key-delayed")) {
      UUID delayed = bikesched.newJob(name).concurrencyKey(key, 1).schedule(LATER);
      UUID next = bikesched.newJob(name).concurrencyKey(key, 1).schedule();
      UUID delayedToo = bikesched.newJob(name).concurrencyKey(key, 1).schedule(LATER);
      Thread.sleep(200);
      assertState(delayed, "SCHEDULED");
      assertState(next, "HELD");

      assertThat(bikesched.cancel(delayed)).isTrue();

      awaitState(next, "SUCCEEDED");
      assertState(delayed, "CANCELLED");
      awaitState(delayedToo, "SCHEDULED");
      assertThat(count("id = '" + delayedToo + "' and scheduled_at > now()"))
          .as("admitted at its own due time")
          .isOne();
    }
  }

  @Test
  void aFailedJobFreesItsSlotAndGoesToTheBackWhenRetried() throws Exception {
    try (Bikesched bikesched = testNode("node-key-retry").history(Duration.ofDays(1)).build()) {
      bikesched.registerJobHandler(
          name,
          job -> {
            if ("\"fail\"".equals(job.payload())) {
              throw new IllegalStateException("boom");
            }
          });
      UUID failing =
          bikesched
              .newJob(name)
              .payload("\"fail\"")
              .maxAttempts(1)
              .concurrencyKey(key, 1)
              .schedule();
      UUID delayed = bikesched.newJob(name).concurrencyKey(key, 1).schedule(LATER);
      awaitState(failing, "FAILED");
      awaitState(delayed, "SCHEDULED");

      assertThat(bikesched.retry(failing)).isTrue();

      assertState(failing, "HELD");
      bikesched.cancel(delayed);
      awaitState(failing, "FAILED");
      assertThat(HistoryTesting.actions(bikesched.findJobHistory(failing)))
          .containsSubsequence("SCHEDULED", "FAILED", "RETRIED", "ADMITTED", "CLAIMED", "FAILED");
      assertThat(HistoryTesting.actions(bikesched.findJobHistory(delayed)))
          .startsWith("HELD", "ADMITTED");

      assertThat(bikesched.retry(failing)).isTrue(); // the key is free: runs right away
      await()
          .untilAsserted(
              () ->
                  assertThat(HistoryTesting.actions(bikesched.findJobHistory(failing)))
                      .filteredOn("FAILED"::equals)
                      .hasSize(3));
    }
  }

  @Test
  void aCancelledHeldJobEndsRightAwayAndStartsNoOther() throws Exception {
    try (Bikesched bikesched = notPolling("node-key-cancel")) {
      UUID holder = bikesched.newJob(name).concurrencyKey(key, 1).schedule();
      UUID held = bikesched.newJob(name).concurrencyKey(key, 1).schedule();
      UUID last = bikesched.newJob(name).concurrencyKey(key, 1).schedule();

      assertThat(bikesched.cancel(held, "not needed")).isTrue();

      assertState(holder, "SCHEDULED");
      assertState(held, "CANCELLED");
      assertState(last, "HELD");
      assertThat(bikesched.cancel(held)).as("ended already").isFalse();
      bikesched.start();
      awaitState(last, "SUCCEEDED");
    }
  }

  @Test
  void eachJobFollowsTheLimitItWasScheduledWith() throws Exception {
    try (Bikesched bikesched = polling("node-key-limits")) {
      UUID first = bikesched.newJob(name).concurrencyKey(key, 1).schedule(LATER);
      UUID second = bikesched.newJob(name).concurrencyKey(key, 1).schedule(LATER);
      UUID third = bikesched.newJob(name).concurrencyKey(key, 3).schedule(LATER);
      UUID fourth = bikesched.newJob(name).concurrencyKey(key, 3).schedule(LATER);
      assertState(second, "HELD");
      assertState(third, "HELD"); // never ahead of the second

      bikesched.cancel(first);
      awaitState(first, "CANCELLED");
      assertState(second, "SCHEDULED");
      assertState(third, "SCHEDULED"); // one freed slot admits all its successors allow
      assertState(fourth, "SCHEDULED");

      UUID lowered = bikesched.newJob(name).concurrencyKey(key, 1).schedule(LATER);
      UUID last = bikesched.newJob(name).concurrencyKey(key, 4).schedule(LATER);
      assertState(last, "HELD");
      bikesched.cancel(lowered);
      assertState(last, "SCHEDULED"); // it was only waiting for the one before it
    }
  }

  @Test
  void anIdempotentDuplicateStoresNothing() throws Exception {
    try (Bikesched bikesched = notPolling("node-key-idempotent")) {
      UUID first = bikesched.newJob(name).concurrencyKey(key, 1).idempotencyKey("once").schedule();
      UUID held = bikesched.newJob(name).concurrencyKey(key, 1).schedule();

      assertThat(bikesched.newJob(name).idempotencyKey("once").concurrencyKey(key, 5).schedule())
          .isEqualTo(first);

      assertState(held, "HELD");
      assertThat(count("concurrency_key = '" + key + "'")).isEqualTo(2);
    }
  }

  @Test
  void aTransactionSchedulingAConcurrentIdempotentJobOfItsKeyDoesNotDeadlock() throws Exception {
    try (Bikesched bikesched = notPolling("node-key-idempotent-tx");
        Connection connection = dataSource.getConnection()) {
      connection.setAutoCommit(false);
      bikesched.newJob(name).connection(connection).concurrencyKey(key, 1).schedule();
      var concurrent =
          CompletableFuture.supplyAsync(
              () -> bikesched.newJob(name).concurrencyKey(key, 1).idempotencyKey("k").schedule());
      assertThatThrownBy(() -> concurrent.get(300, TimeUnit.MILLISECONDS))
          .isInstanceOf(TimeoutException.class);

      UUID own =
          bikesched
              .newJob(name)
              .connection(connection)
              .concurrencyKey(key, 1)
              .idempotencyKey("k")
              .schedule();
      connection.commit();

      assertThat(concurrent.get(10, TimeUnit.SECONDS)).isEqualTo(own);
    }
  }

  @Test
  void aDuplicateDoesNotWaitForTheExistingJobToEnd() throws Exception {
    try (Bikesched bikesched = notPolling("node-key-duplicate");
        Connection ending = dataSource.getConnection()) {
      UUID existing =
          bikesched.newJob(name).concurrencyKey(key, 1).idempotencyKey("once").schedule();
      // A node ending the job has changed its row and takes the key's lock next: a duplicate
      // waiting
      // for the row while holding the key would deadlock with it.
      ending.setAutoCommit(false);
      try (var statement = ending.createStatement()) {
        statement.execute(
            "update bikesched_jobs set state = 'CANCELLED', finished_at = now() where id = '"
                + existing
                + "'");
      }

      var duplicate =
          CompletableFuture.supplyAsync(
              () ->
                  bikesched.newJob(name).concurrencyKey(key, 1).idempotencyKey("once").schedule());

      assertThat(duplicate.get(5, TimeUnit.SECONDS)).isEqualTo(existing);
      ending.rollback();
    }
  }

  @Test
  void everyWayAJobEndsFreesItsSlot() throws Exception {
    String failing = name + "-failing";
    String compensated = name + "-compensated";
    String compensationFailed = name + "-compensation-failed";
    String cancelled = name + "-cancelled";
    String timedOut = name + "-timed-out";
    var release = new CountDownLatch(1);
    try (Bikesched bikesched =
        testNode("node-key-ends").hardTimeoutGrace(Duration.ofMillis(100)).build()) {
      bikesched.registerJobHandler(name, () -> {});
      bikesched.registerJobHandler(
          failing,
          job -> {
            throw new IllegalStateException("boom");
          });
      bikesched.registerJobFailureHandler(failing, failed -> {});
      bikesched.registerJobHandler(compensated, job -> failAfterStep(job, () -> {}));
      bikesched.registerJobHandler(
          compensationFailed,
          job ->
              failAfterStep(
                  job,
                  () -> {
                    throw new IllegalStateException("not undone");
                  }));
      bikesched.registerJobHandler(cancelled, job -> job.cancel("no"));
      bikesched.registerJobHandler(
          timedOut,
          job -> {
            while (release.getCount() > 0) {
              try {
                release.await();
              } catch (InterruptedException ignored) {
                // ignores its timeout
              }
            }
          });

      for (var end :
          Map.of(
                  failing, "FAILED",
                  compensated, "FAILED",
                  compensationFailed, "COMPENSATION_FAILED",
                  cancelled, "CANCELLED",
                  timedOut, "FAILED")
              .entrySet()) {
        UUID holder =
            bikesched
                .newJob(end.getKey())
                .maxAttempts(1)
                .timeout(Duration.ofMillis(500))
                .concurrencyKey(key, 1)
                .schedule();
        UUID next = bikesched.newJob(name).concurrencyKey(key, 1).schedule();
        awaitState(next, "SUCCEEDED");
        assertState(holder, end.getValue());
      }
    } finally {
      release.countDown();
    }
  }

  private static void failAfterStep(Job job, Compensation compensation) throws Exception {
    job.newStep("done", Void.class)
        .compensateWith((step, result) -> compensation.run())
        .run(step -> null);
    throw new IllegalStateException("boom");
  }

  private interface Compensation {
    void run() throws Exception;
  }

  @Test
  void cancellingAHeldRetriedJobCancelsItsUnfinishedSteps() throws Exception {
    try (Bikesched bikesched = notPolling("node-key-cancel-steps")) {
      UUID retried = bikesched.newJob(name).concurrencyKey(key, 1).schedule();
      // It failed while a step of it still waited.
      execute(
          "update bikesched_jobs set state = 'FAILED', attempts = 1, finished_at = now()"
              + " where id = '"
              + retried
              + "'");
      execute(
          "insert into bikesched_steps (id, job_id, name, type, state, event_name, event_key)"
              + " values (gen_random_uuid(), '"
              + retried
              + "', 'wait', 'EVENT_WAIT', 'WAITING', 'paid', '1')");
      bikesched.newJob(name).concurrencyKey(key, 1).schedule();
      bikesched.retry(retried);
      assertState(retried, "HELD");

      assertThat(bikesched.cancel(retried)).isTrue();

      assertState(retried, "CANCELLED");
      assertThat(countRows("bikesched_steps", "job_id = '" + retried + "' and state = 'CANCELLED'"))
          .isOne();
    }
  }

  @Test
  void aJobReleasedFromADeadNodeKeepsItsSlot() throws Exception {
    UUID dead = UUID.randomUUID();
    UUID orphan;
    UUID held;
    try (Bikesched bikesched = notPolling("node-key-dead-schedules")) {
      orphan = bikesched.newJob(name).concurrencyKey(key, 1).schedule();
      held = bikesched.newJob(name).concurrencyKey(key, 1).schedule();
    }
    execute(
        "insert into bikesched_nodes (id, name, last_heartbeat_at) values ('"
            + dead
            + "', 'node-key-dead', now() - interval '1 hour')");
    execute(
        "update bikesched_jobs set state = 'RUNNING', locked_by_node_id = '"
            + dead
            + "', lock_token = gen_random_uuid(), locked_at = now(),"
            + " scheduled_at = now() + interval '1 hour' where id = '"
            + orphan
            + "'");
    try (Bikesched bikesched =
        testNode("node-key-alive", Duration.ofMillis(50))
            .nodeTimeout(Duration.ofSeconds(1))
            .nodeCleanUpInterval(Duration.ofMillis(50))
            .build()) {
      bikesched.registerJobHandler(name, () -> {});
      awaitState(orphan, "SCHEDULED");
      assertState(held, "HELD");
      bikesched.cancel(orphan);
      awaitState(held, "SUCCEEDED");
    }
  }

  @Test
  void schedulingWaitsForACallersTransactionOfTheSameKey() throws Exception {
    try (Bikesched bikesched = notPolling("node-key-transaction");
        Connection connection = dataSource.getConnection()) {
      connection.setAutoCommit(false);
      UUID first = bikesched.newJob(name).connection(connection).concurrencyKey(key, 1).schedule();
      var second =
          CompletableFuture.supplyAsync(
              () -> bikesched.newJob(name).concurrencyKey(key, 1).schedule());
      assertThatThrownBy(() -> second.get(300, TimeUnit.MILLISECONDS))
          .isInstanceOf(TimeoutException.class);
      connection.commit();
      assertState(second.get(10, TimeUnit.SECONDS), "HELD");
      assertState(first, "SCHEDULED");

      UUID rolledBack =
          bikesched.newJob(name).concurrencyKey(key, 9).connection(connection).schedule();
      connection.rollback();
      assertThat(bikesched.findJob(rolledBack)).isEmpty();
      assertState(second.get(), "HELD");
    }
  }

  @Test
  void aDataSourceDefaultingToRepeatableReadWorks() throws Exception {
    var repeatableRead = new PGSimpleDataSource();
    repeatableRead.setUrl(POSTGRES.getJdbcUrl());
    repeatableRead.setUser(POSTGRES.getUsername());
    repeatableRead.setPassword(POSTGRES.getPassword());
    repeatableRead.setOptions("-c default_transaction_isolation=repeatable\\ read");
    try (Bikesched bikesched = testNode(repeatableRead, "node-key-repeatable-read").build()) {
      bikesched.registerJobHandler(name, () -> {});
      List<CompletableFuture<Void>> schedulers = new ArrayList<>();
      for (int t = 0; t < 4; t++) {
        schedulers.add(
            CompletableFuture.runAsync(
                () -> {
                  for (int i = 0; i < 10; i++) {
                    bikesched.newJob(name).concurrencyKey(key, 2).schedule();
                  }
                }));
      }
      for (var scheduler : schedulers) {
        scheduler.get(30, TimeUnit.SECONDS);
      }
      await().untilAsserted(() -> assertThat(succeeded()).isEqualTo(40));
    }
  }

  @Test
  void invalidKeysLimitsAndConnectionsAreRejected() throws Exception {
    try (Bikesched bikesched = notPolling("node-key-invalid");
        Connection connection = dataSource.getConnection()) {
      JobBuilder<Object> job = bikesched.newJob(name);
      assertThatThrownBy(() -> job.concurrencyKey(" ", 1))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("concurrency key must not be blank");
      assertThatThrownBy(() -> job.concurrencyKey(key, 0))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("limit must be >= 1: 0");
      assertThatThrownBy(() -> job.concurrencyKey(key, 1).connection(connection).schedule())
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("must not be in auto-commit mode");
      connection.setAutoCommit(false);
      connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
      assertThatThrownBy(() -> job.concurrencyKey(key, 1).connection(connection).schedule())
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("READ COMMITTED");
      assertThat(count("name = '" + name + "'")).isZero();
    }
  }

  private Bikesched polling(String nodeName) {
    Bikesched bikesched = testNode(nodeName).build();
    bikesched.registerJobHandler(name, () -> {});
    return bikesched;
  }

  private Bikesched notPolling(String nodeName) {
    Bikesched bikesched = testNode(nodeName).autoStartPolling(false).build();
    bikesched.registerJobHandler(name, () -> {});
    return bikesched;
  }

  private long succeeded() throws Exception {
    return count("name like '" + name + "%' and state = 'SUCCEEDED'");
  }

  private static void assertState(UUID jobId, String state) throws Exception {
    assertThat(count("id = '" + jobId + "' and state = '" + state + "'"))
        .as("job in state " + state)
        .isOne();
  }
}
