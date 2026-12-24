package com.talkback.core.ptt

import com.talkback.core.model.EndpointPriority
import com.talkback.core.model.normalized

object FloorPriorityPolicy {
    fun effectivePriority(
        registered: EndpointPriority?,
        claimed: EndpointPriority
    ): EndpointPriority = registered ?: claimed

    fun canPreempt(challenger: EndpointPriority, holder: EndpointPriority): Boolean =
        challenger.normalized() == EndpointPriority.DISPATCH &&
            holder.normalized() == EndpointPriority.NORMAL
}
