// SPDX-License-Identifier: Apache-2.0
package org.bikesched.job;

/** The state of a job, see {@link JobInfo#state()}. */
public enum JobState {

  /** Waiting to run: due now or at its scheduled time, or to be retried. */
  SCHEDULED,

  /** Claimed and running on a node (also while it is being compensated). */
  RUNNING,

  /**
   * Waiting for an event, a child job or the end of a sleep, see {@link Job#waitForEvent(String,
   * String, String, Class)}, {@link Job#waitForJob(java.util.UUID, Class)} and {@link Job#sleep}.
   */
  WAITING,

  /** Completed successfully. */
  SUCCEEDED,

  /** Failed permanently: its last attempt failed. */
  FAILED,

  /** Cancelled by its handler or via {@code Bikesched.cancel}. */
  CANCELLED,

  /**
   * Cancelled or failed permanently; its completed steps are compensated before it ends, see {@link
   * Job#newStep(String, Class)}.
   */
  COMPENSATING,

  /** Compensating its steps failed permanently; needs manual attention. */
  COMPENSATION_FAILED,

  /**
   * Failed permanently (or its compensation did), its {@link JobFailureHandler failure handler}
   * runs before it ends {@code FAILED} or {@code COMPENSATION_FAILED}.
   */
  FAILING,

  /**
   * Waiting for its turn, stored but not claimed: an item of a job batch until the batch's {@link
   * JobBatchSettings#parallelism(int) parallelism} admits it, or a job with a {@link
   * JobBuilder#concurrencyKey(String, int) concurrency key} until it gets a slot.
   */
  HELD;

  /**
   * Returns whether a job in this state has ended, i.e. no longer runs.
   *
   * @return {@code true} for {@link #SUCCEEDED}, {@link #FAILED}, {@link #CANCELLED} and {@link
   *     #COMPENSATION_FAILED}
   */
  public boolean isEnded() {
    return this == SUCCEEDED || this == FAILED || this == CANCELLED || this == COMPENSATION_FAILED;
  }
}
