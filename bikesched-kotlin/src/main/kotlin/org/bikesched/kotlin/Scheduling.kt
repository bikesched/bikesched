// SPDX-License-Identifier: Apache-2.0
package org.bikesched.kotlin

import java.sql.Connection
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.toJavaDuration
import org.bikesched.Bikesched
import org.bikesched.history.Actor
import org.bikesched.job.FailedJob
import org.bikesched.job.Job
import org.bikesched.job.JobBuilder
import org.bikesched.job.JobFailureHandler
import org.bikesched.job.JobHandler
import org.bikesched.job.JobHandlerSettings
import org.bikesched.job.JobSettings
import org.bikesched.job.Recurrence
import org.bikesched.job.TypedJob
import org.bikesched.job.TypedJobFailureHandler
import org.bikesched.job.TypedJobHandler

// Kotlin-style entry points: one call with named arguments instead of a builder chain. They use
// the Java API underneath (registerJobHandler, newJob(...)...schedule(), newEvent(...).publish()).

/**
 * Registers the handler executing jobs of [name]. It runs with the [Job] as receiver and gets the
 * payload mapped to [T]:
 * ```
 * bikesched.handleJobs<SendMail>("send-mail") { mail ->
 *     val receipt = step<Receipt>("send") { mailer.send(mail) }
 * }
 * ```
 *
 * A job without payload fails with an [IllegalStateException] unless [T] is nullable.
 *
 * The handler may call suspending functions: like every handler lambda of this module it runs with
 * `runBlocking` on the job's own virtual thread, and the job's timeout cancels it. Blocking code
 * can be called directly: the timeout interrupts it on the job's thread, not on another dispatcher.
 *
 * @return this instance
 * @throws IllegalArgumentException if the name is blank or already has a handler
 */
public inline fun <reified T> Bikesched.handleJobs(
  name: String,
  noinline handler: suspend Job.(payload: T) -> Unit,
): Bikesched = registerJobHandler(name, typedJobHandler(name, T::class.java, null is T, handler))

/**
 * Registers the handler executing jobs of [name] that return a result, see
 * `Bikesched.registerResultJobHandler`: the lambda's value is stored as the job's result, as with
 * `Job.complete`, and parents read it typed with `awaitJob<R>` or a batch's `await()`:
 * ```
 * bikesched.handleResultJobs<Render, Image>("render-format") { render -> images.render(render) }
 * ```
 *
 * A name of its own rather than an overload of [handleJobs]: both would erase to the same
 * signature, and a result returned by a lambda written for [handleJobs] would be dropped silently.
 * A job without payload fails with an [IllegalStateException] unless [P] is nullable; `cancel` and
 * `fail` called by the handler still win over its result.
 *
 * @return this instance
 * @throws IllegalArgumentException if the name is blank or already has a handler
 */
public inline fun <reified P, R> Bikesched.handleResultJobs(
  name: String,
  noinline handler: suspend Job.(payload: P) -> R,
): Bikesched =
  registerJobHandler(
    name,
    typedJobHandler<P>(name, P::class.java, null is P) { payload ->
      val result = handler(payload)
      complete(if (result is Unit) null else result)
    },
  )

/**
 * Registers the handler executing jobs of [name] that need no payload. It runs with the [Job] as
 * receiver:
 * ```
 * bikesched.handleJobs("cleanup") { cleanup.run() }
 * ```
 *
 * @return this instance
 * @throws IllegalArgumentException if the name is blank or already has a handler
 */
public fun Bikesched.handleJobs(name: String, handler: suspend Job.() -> Unit): Bikesched =
  registerJobHandler(name, JobHandler { job -> blocking { job.handler() } })

/**
 * Registers the failure handler of [name], see `Bikesched.registerJobFailureHandler`: it runs
 * before a job of the name ends `FAILED` or `COMPENSATION_FAILED`, with the [FailedJob] as receiver
 * and the payload mapped to [T]:
 * ```
 * bikesched.handleJobFailures<SendMail>("send-mail") { mail -> deadLetters.add(id(), mail, error()) }
 * ```
 *
 * A job without payload makes the failure handler fail (and run again) unless [T] is nullable.
 *
 * @return this instance
 * @throws IllegalArgumentException if the name is blank or already has a failure handler
 */
public inline fun <reified T> Bikesched.handleJobFailures(
  name: String,
  noinline handler: suspend FailedJob.(payload: T) -> Unit,
): Bikesched =
  registerJobFailureHandler(name, typedJobFailureHandler(name, T::class.java, null is T, handler))

/**
 * Registers the failure handler of [name] for jobs that need no payload, with the [FailedJob] as
 * receiver:
 * ```
 * bikesched.handleJobFailures("cleanup") { alerts.send("cleanup failed: ${error()}") }
 * ```
 *
 * @return this instance
 * @throws IllegalArgumentException if the name is blank or already has a failure handler
 */
public fun Bikesched.handleJobFailures(
  name: String,
  handler: suspend FailedJob.() -> Unit,
): Bikesched =
  registerJobFailureHandler(name, JobFailureHandler { failed -> blocking { failed.handler() } })

/**
 * Schedules a job without payload, see `Bikesched.newJob(String)`:
 * ```
 * bikesched.createJob(name = "cleanup", delay = 5.minutes)
 * bikesched.createJob(name = "cleanup", priority = 10) { cleanup.run() }
 * ```
 *
 * @param name the job name
 * @param at when the job is due; with neither [at] nor [delay] it is due right away
 * @param delay how long from now until the job is due
 * @param priority its priority, higher runs first; defaults to 0
 * @param maxAttempts its maximum number of attempts; defaults to 3
 * @param timeout the maximum duration of an attempt; defaults to the node's default
 * @param connection stores the job in the caller's transaction, see `JobBuilder.connection`
 * @param idempotencyKey while a job of this name has the key, returns its id instead of scheduling
 *   another one, see `JobBuilder.idempotencyKey`
 * @param concurrencyKey limits how many jobs with the same key run at a time, in scheduling order,
 *   see `JobBuilder.concurrencyKey` and, with a [connection],
 *   `TransactionalJobBuilder.concurrencyKey`
 * @param reference the external entity the job is about, e.g. an order id, see
 *   `JobSettings.reference`
 * @param actor the user scheduling the job, named on its history entry, see
 *   `JobHandlerSettings.actor`
 * @param onFailure handles failed jobs of this name, registered unless the name already has a
 *   failure handler, see [handleJobFailures]
 * @param handler executes jobs of this name, registered unless the name already has a handler
 * @return the job id, or the id of the existing job with the idempotency key
 * @throws IllegalArgumentException if both [at] and [delay] are set, the name has no handler and is
 *   no remote job name (`BikeschedBuilder.remoteJobNames`), or [onFailure] is set for a remote job
 *   name without a handler on this node
 */
public fun Bikesched.createJob(
  name: String,
  at: Instant? = null,
  delay: Duration? = null,
  priority: Int? = null,
  maxAttempts: Int? = null,
  timeout: Duration? = null,
  connection: Connection? = null,
  idempotencyKey: String? = null,
  concurrencyKey: ConcurrencyKey? = null,
  reference: String? = null,
  actor: Actor? = null,
  onFailure: (suspend FailedJob.() -> Unit)? = null,
  handler: (suspend Job.() -> Unit)? = null,
): UUID =
  scheduleJob(
    this,
    name,
    JobOptions(
      null,
      priority,
      maxAttempts,
      timeout,
      handler?.let { JobHandler { job -> blocking { job.it() } } },
      onFailure?.let { JobFailureHandler { failed -> blocking { failed.it() } } },
      reference,
      actor,
    ),
    at,
    delay,
    connection,
    idempotencyKey,
    concurrencyKey,
  )

/**
 * Schedules a job with a payload, mapped to JSON by the configured `JsonMapper`, see
 * `Bikesched.newJob(String)`:
 * ```
 * bikesched.createJob(name = "send-mail", payload = SendMail("a@b.de", "Hi"), delay = 5.minutes)
 * bikesched.createJob(name = "send-mail", payload = SendMail("a@b.de", "Hi")) { mail -> mailer.send(mail) }
 * ```
 *
 * The parameters are the same as for the job without payload; the [handler] and [onFailure] get the
 * payload as [T].
 *
 * @return the job id, or the id of the existing job with the idempotency key
 * @throws IllegalArgumentException if both [at] and [delay] are set, the name has no handler and is
 *   no remote job name (`BikeschedBuilder.remoteJobNames`), or [onFailure] is set for a remote job
 *   name without a handler on this node
 */
public inline fun <reified T : Any> Bikesched.createJob(
  name: String,
  payload: T,
  at: Instant? = null,
  delay: Duration? = null,
  priority: Int? = null,
  maxAttempts: Int? = null,
  timeout: Duration? = null,
  connection: Connection? = null,
  idempotencyKey: String? = null,
  concurrencyKey: ConcurrencyKey? = null,
  reference: String? = null,
  actor: Actor? = null,
  noinline onFailure: (suspend FailedJob.(payload: T) -> Unit)? = null,
  noinline handler: (suspend Job.(payload: T) -> Unit)? = null,
): UUID =
  scheduleJob(
    this,
    name,
    JobOptions(
      payload,
      priority,
      maxAttempts,
      timeout,
      handler?.let { typedJobHandler(name, T::class.java, false, it) },
      onFailure?.let { typedJobFailureHandler(name, T::class.java, false, it) },
      reference,
      actor,
    ),
    at,
    delay,
    connection,
    idempotencyKey,
    concurrencyKey,
  )

/**
 * Schedules a job of a [TypedJob], see `Bikesched.newJob(TypedJob)`:
 * ```
 * val sendMail = TypedJob.of("send-mail", SendMail::class.java)
 * bikesched.createJob(sendMail, SendMail("a@b.de", "Hi"), delay = 5.minutes)
 * ```
 *
 * The parameters are the same as for the job with a string name; the [handler] and [onFailure] get
 * the payload as [T].
 *
 * @return the job id, or the id of the existing job with the idempotency key
 * @throws IllegalArgumentException if both [at] and [delay] are set, the name has no handler and is
 *   no remote job name (`BikeschedBuilder.remoteJobNames`), or [onFailure] is set for a remote job
 *   name without a handler on this node
 */
public fun <T : Any> Bikesched.createJob(
  typedJob: TypedJob<T>,
  payload: T,
  at: Instant? = null,
  delay: Duration? = null,
  priority: Int? = null,
  maxAttempts: Int? = null,
  timeout: Duration? = null,
  connection: Connection? = null,
  idempotencyKey: String? = null,
  concurrencyKey: ConcurrencyKey? = null,
  reference: String? = null,
  actor: Actor? = null,
  onFailure: (suspend FailedJob.(payload: T) -> Unit)? = null,
  handler: (suspend Job.(payload: T) -> Unit)? = null,
): UUID {
  require(at == null || delay == null) { "at and delay are mutually exclusive" }
  var builder = newJob(typedJob).payload(payload)
  priority?.let { builder = builder.priority(it) }
  maxAttempts?.let { builder = builder.maxAttempts(it) }
  timeout?.let { builder = builder.timeout(it.toJavaDuration()) }
  reference?.let { builder = builder.reference(it) }
  actor?.let { builder = builder.actor(it) }
  handler?.let { h ->
    builder =
      builder.handler(
        TypedJobHandler<T> { job, p ->
          val payload = requirePayload(job.id(), typedJob, p)
          blocking { job.h(payload) }
        }
      )
  }
  onFailure?.let { h ->
    builder =
      builder.failureHandler(
        TypedJobFailureHandler<T> { failed, p ->
          val payload = requirePayload(failed.id(), typedJob, p)
          blocking { failed.h(payload) }
        }
      )
  }
  return scheduleOneOff(builder, at, delay, connection, idempotencyKey, concurrencyKey)
}

/**
 * Registers a recurring job without payload, see `JobBuilder.schedule(Recurrence)`:
 * ```
 * bikesched.createRecurringJob(name = "cleanup", recurrence = every(1.hours)) { cleanup.run() }
 * ```
 *
 * @param name the job name; one recurring job per name
 * @param recurrence when it runs, e.g. [every] or `Recurrence.daily(...)`
 * @param firstRun when the first occurrence runs; with neither [firstRun] nor [delay] the
 *   recurrence's next run from now
 * @param delay how long from now until the first occurrence runs
 * @param priority the priority of its occurrences, higher runs first; defaults to 0
 * @param maxAttempts the maximum number of attempts per occurrence; defaults to 3
 * @param timeout the maximum duration of an attempt; defaults to the node's default
 * @param reference the reference of every occurrence, see `JobSettings.reference`
 * @param actor the user registering the recurring job, named on the history entry of the occurrence
 *   it creates or moves, see `JobHandlerSettings.actor`
 * @param onFailure handles failed occurrences, registered unless the name already has a failure
 *   handler, see [handleJobFailures]
 * @param handler executes jobs of this name, registered unless the name already has a handler
 * @return the id of the pending occurrence
 * @throws IllegalArgumentException if both [firstRun] and [delay] are set, or the name has no
 *   handler
 */
public fun Bikesched.createRecurringJob(
  name: String,
  recurrence: Recurrence,
  firstRun: Instant? = null,
  delay: Duration? = null,
  priority: Int? = null,
  maxAttempts: Int? = null,
  timeout: Duration? = null,
  reference: String? = null,
  actor: Actor? = null,
  onFailure: (suspend FailedJob.() -> Unit)? = null,
  handler: (suspend Job.() -> Unit)? = null,
): UUID =
  registerRecurringJob(
    this,
    name,
    recurrence,
    JobOptions(
      null,
      priority,
      maxAttempts,
      timeout,
      handler?.let { JobHandler { job -> blocking { job.it() } } },
      onFailure?.let { JobFailureHandler { failed -> blocking { failed.it() } } },
      reference,
      actor,
    ),
    firstRun,
    delay,
  )

/**
 * Registers a recurring job with a payload (the same for every occurrence), see
 * `JobBuilder.schedule(Recurrence)`:
 * ```
 * bikesched.createRecurringJob(name = "report", recurrence = every(1.days), payload = Report("sales")) {
 *     report -> reports.send(report)
 * }
 * ```
 *
 * The parameters are the same as for the recurring job without payload; the [handler] and
 * [onFailure] get the payload as [T].
 *
 * @return the id of the pending occurrence
 * @throws IllegalArgumentException if both [firstRun] and [delay] are set, or the name has no
 *   handler
 */
public inline fun <reified T : Any> Bikesched.createRecurringJob(
  name: String,
  recurrence: Recurrence,
  payload: T,
  firstRun: Instant? = null,
  delay: Duration? = null,
  priority: Int? = null,
  maxAttempts: Int? = null,
  timeout: Duration? = null,
  reference: String? = null,
  actor: Actor? = null,
  noinline onFailure: (suspend FailedJob.(payload: T) -> Unit)? = null,
  noinline handler: (suspend Job.(payload: T) -> Unit)? = null,
): UUID =
  registerRecurringJob(
    this,
    name,
    recurrence,
    JobOptions(
      payload,
      priority,
      maxAttempts,
      timeout,
      handler?.let { typedJobHandler(name, T::class.java, false, it) },
      onFailure?.let { typedJobFailureHandler(name, T::class.java, false, it) },
      reference,
      actor,
    ),
    firstRun,
    delay,
  )

/**
 * Publishes an event to the steps waiting for it, see `Bikesched.newEvent(String, String)`:
 * ```
 * bikesched.publishEvent(name = "payment-received", key = order.id, payload = payment)
 * ```
 *
 * @param name the event name
 * @param key identifies the event instance waited for, e.g. an order id
 * @param payload the payload, mapped to JSON by the configured `JsonMapper`; may be `null`
 * @param retention how long steps starting to wait later still receive it, see
 *   `EventBuilder.retention`; defaults to the node's `eventRetention`; `Duration.ZERO` delivers it
 *   only to the steps waiting now
 * @param connection publishes the event in the caller's transaction, see `EventBuilder.connection`
 * @param idempotencyKey while an event with the same name, key and idempotency key is kept, returns
 *   its id instead of publishing again, see `NodeEventBuilder.idempotencyKey`
 * @param reference the external entity the event is about, e.g. a payment id, see
 *   `EventBuilder.reference`
 * @param actor the user publishing the event, named on its history entry, see
 *   `NodeEventBuilder.actor`
 * @return the id of the published event, or of the earlier one with the idempotency key
 */
public fun Bikesched.publishEvent(
  name: String,
  key: String,
  payload: Any? = null,
  retention: Duration? = null,
  connection: Connection? = null,
  idempotencyKey: String? = null,
  reference: String? = null,
  actor: Actor? = null,
): UUID {
  val event = newEvent(name, key)
  payload?.let(event::payload)
  retention?.let { event.retention(it.toJavaDuration()) }
  connection?.let(event::connection)
  idempotencyKey?.let(event::idempotencyKey)
  reference?.let(event::reference)
  actor?.let(event::actor)
  return event.publish()
}

/**
 * Publishes an event exactly once as a durable step of this job, see `Job.newEvent(String,
 * String)`. The event has this job's reference unless [reference] is given.
 *
 * @return the id of the published event, the same on every run of the job
 */
public fun Job.publishEvent(
  name: String,
  key: String,
  payload: Any? = null,
  retention: Duration? = null,
  stepName: String? = null,
  reference: String? = null,
): UUID {
  val event = newEvent(name, key)
  payload?.let(event::payload)
  retention?.let { event.retention(it.toJavaDuration()) }
  stepName?.let(event::stepName)
  reference?.let(event::reference)
  return event.publish()
}

/** The options shared by all job builders; `null` keeps the builder's default. */
@PublishedApi
internal class JobOptions(
  private val payload: Any?,
  private val priority: Int?,
  private val maxAttempts: Int?,
  private val timeout: Duration?,
  private val handler: JobHandler?,
  private val failureHandler: JobFailureHandler? = null,
  private val reference: String? = null,
  private val actor: Actor? = null,
) {

  fun <B : JobHandlerSettings<B, Any>> applyTo(builder: B): B {
    var b = applySettingsTo(builder)
    handler?.let { b = b.handler(it) }
    failureHandler?.let { b = b.failureHandler(it) }
    actor?.let { b = b.actor(it) }
    return b
  }

  /** Applies all options but the handlers, for child jobs, which have none. */
  fun <B : JobSettings<B, Any>> applySettingsTo(builder: B): B {
    var b = builder
    payload?.let { b = b.payload(it) }
    priority?.let { b = b.priority(it) }
    maxAttempts?.let { b = b.maxAttempts(it) }
    timeout?.let { b = b.timeout(it.toJavaDuration()) }
    reference?.let { b = b.reference(it) }
    return b
  }
}

@PublishedApi
internal fun scheduleJob(
  bikesched: Bikesched,
  name: String,
  options: JobOptions,
  at: Instant?,
  delay: Duration?,
  connection: Connection?,
  idempotencyKey: String?,
  concurrencyKey: ConcurrencyKey?,
): UUID {
  require(at == null || delay == null) { "at and delay are mutually exclusive" }
  return scheduleOneOff(
    options.applyTo(bikesched.newJob(name)),
    at,
    delay,
    connection,
    idempotencyKey,
    concurrencyKey,
  )
}

/** Schedules a one-off job, in the caller's transaction and with the keys if given. */
private fun <P> scheduleOneOff(
  builder: JobBuilder<P>,
  at: Instant?,
  delay: Duration?,
  connection: Connection?,
  idempotencyKey: String?,
  concurrencyKey: ConcurrencyKey?,
): UUID {
  if (connection != null) {
    var transactional = builder.connection(connection)
    idempotencyKey?.let { transactional = transactional.idempotencyKey(it) }
    concurrencyKey?.let { transactional = transactional.concurrencyKey(it.key, it.limit) }
    return when {
      at != null -> transactional.schedule(at)
      delay != null -> transactional.schedule(delay.toJavaDuration())
      else -> transactional.schedule()
    }
  }
  if (idempotencyKey != null) {
    var idempotent = builder.idempotencyKey(idempotencyKey)
    concurrencyKey?.let { idempotent = idempotent.concurrencyKey(it.key, it.limit) }
    return when {
      at != null -> idempotent.schedule(at)
      delay != null -> idempotent.schedule(delay.toJavaDuration())
      else -> idempotent.schedule()
    }
  }
  if (concurrencyKey != null) {
    val limited = builder.concurrencyKey(concurrencyKey.key, concurrencyKey.limit)
    return when {
      at != null -> limited.schedule(at)
      delay != null -> limited.schedule(delay.toJavaDuration())
      else -> limited.schedule()
    }
  }
  return when {
    at != null -> builder.schedule(at)
    delay != null -> builder.schedule(delay.toJavaDuration())
    else -> builder.schedule()
  }
}

@PublishedApi
internal fun registerRecurringJob(
  bikesched: Bikesched,
  name: String,
  recurrence: Recurrence,
  options: JobOptions,
  firstRun: Instant?,
  delay: Duration?,
): UUID {
  require(firstRun == null || delay == null) { "firstRun and delay are mutually exclusive" }
  val builder = options.applyTo(bikesched.newJob(name))
  return when {
    firstRun != null -> builder.schedule(recurrence, firstRun)
    delay != null -> builder.schedule(recurrence, delay.toJavaDuration())
    else -> builder.schedule(recurrence)
  }
}

/**
 * Maps the payload to [payloadType] and runs the typed failure [handler] with the failed job as
 * receiver.
 */
@PublishedApi
internal fun <T> typedJobFailureHandler(
  name: String,
  payloadType: Class<*>,
  nullable: Boolean,
  handler: suspend FailedJob.(T) -> Unit,
): JobFailureHandler = JobFailureHandler { failed ->
  val payload = failed.payload(payloadType)
  if (payload == null && !nullable) {
    throw IllegalStateException("Job ${failed.id()} ($name) has no payload")
  }
  @Suppress("UNCHECKED_CAST") val typed = payload as T
  blocking { failed.handler(typed) }
}

/** Returns the [payload] of a job of the non-null payload type of [typedJob]. */
private fun <T : Any> requirePayload(jobId: UUID, typedJob: TypedJob<T>, payload: T?): T =
  payload ?: throw IllegalStateException("Job $jobId (${typedJob.name()}) has no payload")

/** Maps the payload to [payloadType] and runs the typed [handler] with the job as receiver. */
@PublishedApi
internal fun <T> typedJobHandler(
  name: String,
  payloadType: Class<*>,
  nullable: Boolean,
  handler: suspend Job.(T) -> Unit,
): JobHandler = JobHandler { job ->
  val payload = job.payload(payloadType)
  if (payload == null && !nullable) {
    throw IllegalStateException("Job ${job.id()} ($name) has no payload")
  }
  @Suppress("UNCHECKED_CAST") val typed = payload as T
  blocking { job.handler(typed) }
}
