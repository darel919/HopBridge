package com.github.darel919.hopbridge.proxy.masque

import com.github.darel919.hopbridge.hotspot.HotspotInterfaceBinding
import com.github.darel919.hopbridge.proxy.PeerAccessController
import com.github.darel919.hopbridge.proxy.PeerAccessDecision
import java.net.InetAddress

internal class MasqueProxyApprovalGate(
    override val generation: MasqueGeneration,
    private val binding: HotspotInterfaceBinding,
    private val access: PeerAccessController,
    private val requireGuestApproval: Boolean,
    private val isCurrent: () -> Boolean,
    private val isTrafficAllowed: () -> Boolean,
    private val onApprovalChanged: () -> Unit,
    private val onPeerOutsideSubnet: () -> Unit,
) : MasqueApprovalGate {
    override fun authorize(peer: InetAddress): MasqueAdmission {
        if (!binding.containsPeer(peer)) {
            onPeerOutsideSubnet()
            return MasqueAdmission.PeerRejected
        }
        if (!isTrafficAllowed()) return MasqueAdmission.Disabled
        return when (access.authorize(peer)) {
            PeerAccessDecision.Allowed, PeerAccessDecision.Approved -> MasqueAdmission.Approved(
                MasqueProxyPeerLease(
                    generation = generation,
                    peer = peer,
                    isPeerCurrent = {
                        isCurrent() && (!requireGuestApproval || access.state().peerApproved)
                    },
                    onComplete = {
                        access.complete(peer)
                        if (requireGuestApproval) onApprovalChanged()
                    },
                ),
            )
            PeerAccessDecision.PendingApproval -> {
                onApprovalChanged()
                MasqueAdmission.ApprovalPending
            }
            PeerAccessDecision.PeerNotAllowed -> MasqueAdmission.PeerRejected
        }
    }
}
