package core_test

import (
	"testing"
	"time"

	"github.com/darel919/net2share/datapath/core"
)

func TestUDPTableLRUEvictsLeastRecent(t *testing.T) {
	clock := newFakeClock()
	stats := core.NewStats()
	table := core.NewUDPTable(2, 60*time.Second, clock.Now, stats)
	key1 := core.UDPKeyFor(addrPort("10.0.0.2", 53001), addrPort("8.8.8.8", 53), 1)
	key2 := core.UDPKeyFor(addrPort("10.0.0.2", 53002), addrPort("8.8.8.8", 53), 1)
	key3 := core.UDPKeyFor(addrPort("10.0.0.2", 53003), addrPort("8.8.8.8", 53), 1)
	conn1 := newFakePacketConn()
	conn2 := newFakePacketConn()
	conn3 := newFakePacketConn()

	if _, replaced := table.Put(key1, conn1, nil, nil); replaced {
		t.Fatal("first put reported replaced")
	}
	if _, replaced := table.Put(key2, conn2, nil, nil); replaced {
		t.Fatal("second put reported replaced")
	}
	if _, ok := table.Get(key1); !ok {
		t.Fatal("Get(key1) missed before eviction")
	}
	if _, replaced := table.Put(key3, conn3, nil, nil); replaced {
		t.Fatal("third put reported replaced")
	}
	if !conn2.isClosed.Load() {
		t.Fatal("LRU entry conn2 was not closed on eviction")
	}
	if conn1.isClosed.Load() || conn3.isClosed.Load() {
		t.Fatal("MRU entries were closed instead of LRU entry")
	}
	if table.Len() != 2 {
		t.Fatalf("table len = %d, want 2", table.Len())
	}
	if _, ok := table.Get(key2); ok {
		t.Fatal("Get(evicted key2) hit, want miss")
	}
	if got := stats.Snapshot().UDPMappingsEvicted; got != 1 {
		t.Fatalf("UDPMappingsEvicted = %d, want 1", got)
	}
	if got := stats.Snapshot().UDPMappings; got != 2 {
		t.Fatalf("UDPMappings gauge = %d, want 2", got)
	}
}

func TestUDPTableExpiryOnGetAndSweep(t *testing.T) {
	clock := newFakeClock()
	stats := core.NewStats()
	table := core.NewUDPTable(10, 60*time.Second, clock.Now, stats)
	key1 := core.UDPKeyFor(addrPort("10.0.0.2", 53001), addrPort("8.8.8.8", 53), 1)
	key2 := core.UDPKeyFor(addrPort("10.0.0.2", 53002), addrPort("8.8.8.8", 53), 1)
	conn1 := newFakePacketConn()
	conn2 := newFakePacketConn()
	_, _ = table.Put(key1, conn1, nil, nil)
	_, _ = table.Put(key2, conn2, nil, nil)

	clock.Advance(30 * time.Second)
	if _, ok := table.Get(key1); !ok {
		t.Fatal("Get(key1) missed before idle timeout")
	}

	clock.Advance(31 * time.Second)
	if _, ok := table.Get(key2); ok {
		t.Fatal("Get(key2) hit after idle timeout, want miss")
	}
	if !conn2.isClosed.Load() {
		t.Fatal("expired conn2 was not closed")
	}

	clock.Advance(31 * time.Second)
	if swept := table.SweepExpired(); swept != 1 {
		t.Fatalf("SweepExpired = %d, want 1", swept)
	}
	if !conn1.isClosed.Load() {
		t.Fatal("swept conn1 was not closed")
	}
	if table.Len() != 0 {
		t.Fatalf("table len = %d, want 0", table.Len())
	}
	if got := stats.Snapshot().UDPMappingsExpired; got != 2 {
		t.Fatalf("UDPMappingsExpired = %d, want 2", got)
	}
}

func TestUDPTableRetireEpoch(t *testing.T) {
	clock := newFakeClock()
	table := core.NewUDPTable(10, 60*time.Second, clock.Now, core.NewStats())
	key1 := core.UDPKeyFor(addrPort("10.0.0.2", 53001), addrPort("8.8.8.8", 53), 1)
	key2 := core.UDPKeyFor(addrPort("10.0.0.2", 53001), addrPort("8.8.8.8", 53), 2)
	conn1 := newFakePacketConn()
	conn2 := newFakePacketConn()
	_, _ = table.Put(key1, conn1, nil, nil)
	_, _ = table.Put(key2, conn2, nil, nil)

	if retired := table.RetireEpoch(1); retired != 1 {
		t.Fatalf("RetireEpoch(1) = %d, want 1", retired)
	}
	if !conn1.isClosed.Load() {
		t.Fatal("epoch1 conn was not closed")
	}
	if conn2.isClosed.Load() {
		t.Fatal("epoch2 conn was closed by epoch1 retire")
	}
	if _, ok := table.Get(key2); !ok {
		t.Fatal("Get(epoch2 key) missed after epoch1 retire")
	}
}

func TestUDPReplyPinning(t *testing.T) {
	table := core.NewUDPTable(4, time.Minute, nil, core.NewStats())
	conn := newFakePacketConn()
	key := core.UDPKeyFor(addrPort("10.0.0.2", 53000), addrPort("8.8.8.8", 443), 1)
	mapping, replaced := table.Put(key, conn, nil, nil)
	if mapping == nil {
		t.Fatal("Put returned nil mapping")
	}
	if replaced {
		t.Fatal("first Put reported replacement")
	}
	if mapping.AcceptReply(addrPort("9.9.9.9", 443)) {
		t.Fatal("reply from a different address was accepted")
	}
	if mapping.AcceptReply(addrPort("8.8.8.8", 53)) {
		t.Fatal("reply from the correct address but wrong port was accepted")
	}
	if !mapping.AcceptReply(addrPort("8.8.8.8", 443)) {
		t.Fatal("reply from the pinned destination was rejected")
	}
}
