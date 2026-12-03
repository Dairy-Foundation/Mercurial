package dev.frozenmilk.dairy.mercurial2.messaging

import dev.frozenmilk.dairy.mercurial2.processes.ExitReason
import dev.frozenmilk.dairy.mercurial2.processes.Process

/**
 * Runtime-only messages, carried on every process's control sink (slot 0).
 *
 * They are the only ways anything joins or leaves a process from outside its own code,
 * and they are applied in the receiving process's own context,
 * before anything else, at every drain point and at the start of every publish.
 */
internal sealed class ControlMessage

/**
 * A subscription joins its source's subscriber array.
 *
 * Sent to the source's owner by [dev.frozenmilk.dairy.mercurial2.processes.Scope.connect].
 */
internal class AddSub(val subscription: Subscription<*>) : ControlMessage()

/**
 * A subscription leaves its source's subscriber array, and then its port's list.
 *
 * Sent to the source's owner by [Subscription.disconnect],
 * and by a port's owner as it exits.
 */
internal class RemoveSub(val subscription: Subscription<*>) : ControlMessage()

/**
 * Exit with [ExitReason.Killed].
 */
internal object Kill : ControlMessage()

/**
 * A linked process exited, exit with the same reason.
 */
internal class LinkDown(val process: Process, val reason: ExitReason) : ControlMessage()
