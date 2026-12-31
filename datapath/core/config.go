package core

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"time"
)

const (
	DefaultPendingTCP     = 512
	DefaultActiveTCP      = 1024
	DefaultMaxUDPMappings = 2048
	DefaultDialTimeout    = 10 * time.Second
	DefaultUDPIdleTimeout = 60 * time.Second
	DefaultBufferSize     = 32 * 1024
	MaxDatagramSize       = 65535
)

var (
	ErrStaleEpoch        = errors.New("core: stale route epoch")
	ErrBlocked           = errors.New("core: route blocked")
	ErrInvalidEpoch      = errors.New("core: invalid route epoch")
	ErrUnboundHandle     = errors.New("core: unbound network handle not allowed")
	ErrPendingFull       = errors.New("core: pending TCP limit reached")
	ErrActiveFull        = errors.New("core: active TCP limit reached")
	ErrNoDialer          = errors.New("core: no dialer configured")
	ErrClosed            = errors.New("core: engine closed")
	ErrInvalidAddress    = errors.New("core: invalid UDP address")
	ErrDestinationDenied = errors.New("core: destination denied by policy")
	ErrUDPMappingClosed  = errors.New("core: UDP mapping closed")
)

type DialFunc func(ctx context.Context, network, address string, handle uint64, epoch int64) (net.Conn, error)

type ListenPacketFunc func(ctx context.Context, network string, handle uint64, epoch int64) (net.PacketConn, error)

type DestinationPolicy func(addr netip.Addr) bool

type Config struct {
	VPNRequired        bool
	PendingTCP         int
	ActiveTCP          int
	MaxUDPMappings     int
	DialTimeout        time.Duration
	UDPIdleTimeout     time.Duration
	BufferSize         int
	Dial               DialFunc
	ListenPacket       ListenPacketFunc
	DestinationAllowed DestinationPolicy
	Now                func() time.Time
}

func normalizeConfig(cfg Config) Config {
	if cfg.PendingTCP <= 0 {
		cfg.PendingTCP = DefaultPendingTCP
	}
	if cfg.ActiveTCP <= 0 {
		cfg.ActiveTCP = DefaultActiveTCP
	}
	if cfg.MaxUDPMappings <= 0 {
		cfg.MaxUDPMappings = DefaultMaxUDPMappings
	}
	if cfg.DialTimeout <= 0 {
		cfg.DialTimeout = DefaultDialTimeout
	}
	if cfg.UDPIdleTimeout <= 0 {
		cfg.UDPIdleTimeout = DefaultUDPIdleTimeout
	}
	if cfg.BufferSize <= 0 {
		cfg.BufferSize = DefaultBufferSize
	}
	if cfg.Now == nil {
		cfg.Now = time.Now
	}
	return cfg
}

type AddressFamily uint8

const (
	FamilyIPv4 AddressFamily = iota + 1
	FamilyIPv6
)

func familyOf(addr netip.Addr) AddressFamily {
	if addr.Is4() || addr.Is4In6() {
		return FamilyIPv4
	}
	return FamilyIPv6
}

func (f AddressFamily) network() string {
	if f == FamilyIPv4 {
		return "udp4"
	}
	return "udp6"
}

func sameAddrPort(a, b netip.AddrPort) bool {
	return a.Port() == b.Port() && a.Addr().Unmap().Compare(b.Addr().Unmap()) == 0
}

func validAddrPort(ap netip.AddrPort) bool {
	return ap.Addr().IsValid()
}
