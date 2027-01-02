---
title: "70. Concurrency keys with whole jobs holding the slots"
weight: 70
---

# 70. Concurrency keys with whole jobs holding the slots

Date: 2027-01-02

## Status

Accepted

## Context

Jobs concerning the same thing (one account, one conversation) often must not run at the same time
and have to run in the order they were scheduled; others share a resource that allows only a few at
once. Handlers had to build this themselves with locks and `job.postpone(…)`, which costs a claim
per attempt and keeps no order ([ADR 0037](0037-job-postpone.md) left limits open). See [issue
128](https://github.com/bikesched/bikesched/issues/128).

Alternatives considered:

- A filter in the claim query: every claim of every job pays for it.
- Ordering by the scheduling time or the time-ordered id: two nodes can commit in the other order,
  so a later job could run before the earlier one is visible.
- A table with a row per key, holding its limit and last position, as sketched in the issue: the
  latest scheduling call could then change the limit for all jobs of the key. It needs a clean-up of
  unused keys and two more writes per job, and a job stored with an idempotency key before its key
  is locked can deadlock. Measured, admitting jobs up to a limit read from that table scanned all
  jobs once one key had a large backlog.

## Decision

`concurrencyKey(key, limit)` on the builders of one-off jobs limits the jobs of a key, with columns
of `bikesched_jobs` only (`concurrency_key`, `concurrency_limit`, `concurrency_position`):

- **Slots**: an unfinished job with a key holds a slot until it ends, also while it is delayed,
  sleeps, waits or is retried, unless it is `HELD`, the state batch items have ([ADR
  0066](0066-child-job-batches-with-held-items.md)). The claim query stays unchanged.
- **Limit**: each job follows its own. It is stored with a slot if no job of the key is held and
  fewer jobs than its limit hold a slot, otherwise `HELD` behind the last held one.
- **Handover**: when a job ends or a held one is cancelled, the same transaction admits the first
  held job while fewer jobs than that job's limit hold a slot.
- **Lock**: each of these transactions first takes a transaction-scoped advisory lock on the key, as
  event waits do, so positions follow the commit order. Lock order: the row of an ending job, the
  key, held jobs. With the key locked, a job with an idempotency key is looked up before it is
  inserted, as an insert would wait for the row of an existing job that is just ending.
- **Isolation**: seeing what the previous holder of the lock committed needs `READ COMMITTED`.
  bikesched sets it for its own transactions and rejects a caller's connection with a higher level.
- **Types**: `JobBuilder.concurrencyKey` continues with a `ConcurrencyKeyJobBuilder`, which has no
  `schedule(Recurrence)`: a pending occurrence would occupy a slot until it runs. Child jobs have no
  key: a child sharing its parent's key with a limit of 1 would deadlock.

## Consequences

- Jobs without a key behave as before, and a full key costs no polling.
- A changed limit applies to the jobs scheduled from then on, and jobs of one key with different
  limits each follow their own. An admin action could change the held jobs of a key later.
- Jobs of one key are scheduled and ended one transaction at a time. A caller's transaction keeps
  the key locked until it ends, which delays the end of other jobs and can deadlock with
  transactions locking the same keys, events or jobs in another order; the docs tell how to avoid
  it.
- Each admission counts the jobs holding a slot, so it gets slower with limits in the thousands.
- A job that never ends blocks its slot by design; timeouts and cancelling release it. The jobs of a
  dead node keep their slots, as they are released to run again.
- Not covered yet: the key in the admin UI and API, and slots held only while code runs (see
  `IDEAS.md`).
