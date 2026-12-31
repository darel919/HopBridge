package core

import "sync/atomic"

type Stats struct {
	activeTCP             atomic.Int64
	pendingTCP            atomic.Int64
	udpMappings           atomic.Int64
	tcpDialAttempts       atomic.Int64
	tcpDialSuccess        atomic.Int64
	tcpDialFailures       atomic.Int64
	tcpRejectedPending    atomic.Int64
	tcpRejectedActive     atomic.Int64
	rejectedStaleEpoch    atomic.Int64
	rejectedBlocked       atomic.Int64
	rejectedUnbound       atomic.Int64
	rejectedClosed        atomic.Int64
	rejectedDestination   atomic.Int64
	tcpFlowsClosedByRoute atomic.Int64
	tcpBytesUp            atomic.Int64
	tcpBytesDown          atomic.Int64
	udpCreated            atomic.Int64
	udpExpired            atomic.Int64
	udpEvicted            atomic.Int64
	udpRejectedStale      atomic.Int64
	udpRejectedBlocked    atomic.Int64
	udpSentPackets        atomic.Int64
	udpSentBytes          atomic.Int64
	udpSendFailures       atomic.Int64
	udpReceivedPackets    atomic.Int64
	udpReceivedBytes      atomic.Int64
	udpDroppedWrongSource atomic.Int64
}

type Snapshot struct {
	ActiveTCP                int64
	PendingTCP               int64
	TCPDialAttempts          int64
	TCPDialSuccess           int64
	TCPDialFailures          int64
	TCPRejectedPending       int64
	TCPRejectedActive        int64
	RejectedStaleEpoch       int64
	RejectedBlocked          int64
	RejectedUnboundHandle    int64
	RejectedClosed           int64
	RejectedDestination      int64
	TCPFlowsClosedByRoute    int64
	TCPBytesClientToUpstream int64
	TCPBytesUpstreamToClient int64
	UDPMappings              int64
	UDPMappingsCreated       int64
	UDPMappingsExpired       int64
	UDPMappingsEvicted       int64
	UDPRejectedStaleEpoch    int64
	UDPRejectedBlocked       int64
	UDPSentPackets           int64
	UDPSentBytes             int64
	UDPSendFailures          int64
	UDPReceivedPackets       int64
	UDPReceivedBytes         int64
	UDPDroppedWrongSource    int64
}

func NewStats() *Stats {
	return &Stats{}
}

func (s *Stats) Snapshot() Snapshot {
	if s == nil {
		return Snapshot{}
	}
	return Snapshot{
		ActiveTCP:                s.activeTCP.Load(),
		PendingTCP:               s.pendingTCP.Load(),
		TCPDialAttempts:          s.tcpDialAttempts.Load(),
		TCPDialSuccess:           s.tcpDialSuccess.Load(),
		TCPDialFailures:          s.tcpDialFailures.Load(),
		TCPRejectedPending:       s.tcpRejectedPending.Load(),
		TCPRejectedActive:        s.tcpRejectedActive.Load(),
		RejectedStaleEpoch:       s.rejectedStaleEpoch.Load(),
		RejectedBlocked:          s.rejectedBlocked.Load(),
		RejectedUnboundHandle:    s.rejectedUnbound.Load(),
		RejectedClosed:           s.rejectedClosed.Load(),
		RejectedDestination:      s.rejectedDestination.Load(),
		TCPFlowsClosedByRoute:    s.tcpFlowsClosedByRoute.Load(),
		TCPBytesClientToUpstream: s.tcpBytesUp.Load(),
		TCPBytesUpstreamToClient: s.tcpBytesDown.Load(),
		UDPMappings:              s.udpMappings.Load(),
		UDPMappingsCreated:       s.udpCreated.Load(),
		UDPMappingsExpired:       s.udpExpired.Load(),
		UDPMappingsEvicted:       s.udpEvicted.Load(),
		UDPRejectedStaleEpoch:    s.udpRejectedStale.Load(),
		UDPRejectedBlocked:       s.udpRejectedBlocked.Load(),
		UDPSentPackets:           s.udpSentPackets.Load(),
		UDPSentBytes:             s.udpSentBytes.Load(),
		UDPSendFailures:          s.udpSendFailures.Load(),
		UDPReceivedPackets:       s.udpReceivedPackets.Load(),
		UDPReceivedBytes:         s.udpReceivedBytes.Load(),
		UDPDroppedWrongSource:    s.udpDroppedWrongSource.Load(),
	}
}

func (s *Stats) incPending() {
	if s != nil {
		s.pendingTCP.Add(1)
	}
}

func (s *Stats) decPending() {
	if s != nil {
		s.pendingTCP.Add(-1)
	}
}

func (s *Stats) incActive() {
	if s != nil {
		s.activeTCP.Add(1)
	}
}

func (s *Stats) decActive() {
	if s != nil {
		s.activeTCP.Add(-1)
	}
}

func (s *Stats) addDialAttempt() {
	if s != nil {
		s.tcpDialAttempts.Add(1)
	}
}

func (s *Stats) addDialSuccess() {
	if s != nil {
		s.tcpDialSuccess.Add(1)
	}
}

func (s *Stats) addDialFailure() {
	if s != nil {
		s.tcpDialFailures.Add(1)
	}
}

func (s *Stats) addRejectedPending() {
	if s != nil {
		s.tcpRejectedPending.Add(1)
	}
}

func (s *Stats) addRejectedActive() {
	if s != nil {
		s.tcpRejectedActive.Add(1)
	}
}

func (s *Stats) addRejectedDestination() {
	if s != nil {
		s.rejectedDestination.Add(1)
	}
}

func (s *Stats) addFlowsClosedByRoute(n int) {
	if s != nil && n > 0 {
		s.tcpFlowsClosedByRoute.Add(int64(n))
	}
}

func (s *Stats) setUDPMappings(n int) {
	if s != nil {
		s.udpMappings.Store(int64(n))
	}
}

func (s *Stats) addUDPCounts(created, expired, evicted int) {
	if s == nil {
		return
	}
	if created > 0 {
		s.udpCreated.Add(int64(created))
	}
	if expired > 0 {
		s.udpExpired.Add(int64(expired))
	}
	if evicted > 0 {
		s.udpEvicted.Add(int64(evicted))
	}
}
