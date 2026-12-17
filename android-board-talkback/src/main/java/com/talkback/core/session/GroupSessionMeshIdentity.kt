package com.talkback.core.session

/**
 * Group mesh authority identity (ADR-0053 E2), orthogonal to foreground audio suspend.
 * A foreground-suspended session may still hold a valid channel bootstrap identity.
 */
fun TalkbackSession.isGroupMeshIdentityValid(): Boolean =
    accepted && when (disposition) {
        SessionDisposition.ACTIVE,
        SessionDisposition.SUSPENDED,
        SessionDisposition.RESUMING -> true
        else -> false
    }