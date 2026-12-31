# net2share datapath

Userspace transport core for the experimental Shizuku transparent-tethering backend (see `../Net2Share-Shizuku-Implementation-PRD.md`).

## Layout

- `core/` — pure-Go, dependency-free datapath logic:
  - `gate.go` — route-generation fencing, blocked/active state, flow closer registry.
  - `engine.go` — bounded TCP/UDP flow admission, per-flow epoch validation, stats.
  - `relay.go` — bidirectional TCP relay with half-close propagation and bounded buffers.
  - `udp.go` — datagram mapping table with LRU cap, idle expiry, epoch retirement, and reply-source pinning.
  - `stats.go` — atomic counters.
  - `config.go` — tunables (512 pending / 1024 active TCP, 2048 UDP mappings, 10 s dial, 60 s UDP idle).

The gVisor fd-NIC glue and the gomobile/JNI package are the next milestone and are intentionally absent. There is no Android socket binding code yet; `Dial`/`ListenPacket` are injected, and the default host build never opens an unbound socket.

## Commands

```sh
go test -race -count=1 ./core/...
go vet ./...
gofmt -l .
```

CI runs the same checks plus a `go mod tidy` diff gate (`.github/workflows/datapath.yml`).

## Status

Library core only. It is not shipped in the APK, performs no TUN I/O, and proves no leak protection on its own. The Android integration (test TUN, `android_setsocknetwork` binding, privileged lifecycle) is tracked under milestones M3–M5 of the PRD and requires physical-device verification.
