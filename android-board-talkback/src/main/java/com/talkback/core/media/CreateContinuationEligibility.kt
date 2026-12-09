package com.talkback.core.media

/**
 * ADR-0061 I2: live fence evaluated at post-close drain time (not at enqueue).
 */
fun interface CreateContinuationEligibility {
    fun isEligible(sessionId: String?, moduleId: String): Boolean
}

/** Live fence for a participant accept queued while the previous peer engine is still releasing. */
fun interface AcceptContinuationEligibility {
    /** [acceptTicket] is the attempt captured when the request was queued, not whatever ticket is current. */
    fun isEligible(sessionId: String?, moduleId: String, acceptTicket: Long?): Boolean
}
