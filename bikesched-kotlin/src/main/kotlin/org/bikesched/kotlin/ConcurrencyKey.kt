// SPDX-License-Identifier: Apache-2.0
package org.bikesched.kotlin

/**
 * Limits how many jobs with the same key run at a time, in scheduling order, see
 * `JobBuilder.concurrencyKey`:
 * ```
 * bikesched.createJob("apply-change", change, concurrencyKey = ConcurrencyKey("account-$id", 1))
 * ```
 *
 * @property key the key, shared by jobs of any name, not blank, at most 500 characters
 * @property limit how many jobs of the key, including this one, may hold a slot, at least 1; use
 *   the same limit for all jobs of a key
 */
public data class ConcurrencyKey(val key: String, val limit: Int)
