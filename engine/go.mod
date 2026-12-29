module dev.axiomcap/engine

go 1.26.3

require (
	dev.axiomcap/remote v0.0.0
	github.com/andybalholm/brotli v1.3.0
	github.com/bufbuild/protocompile v0.14.1
	github.com/buke/quickjs-go v0.7.8
	github.com/gorilla/websocket v1.5.3
	github.com/klauspost/compress v1.21.0
	github.com/quic-go/quic-go v0.66.0
	github.com/refraction-networking/utls v1.8.2
	golang.org/x/net v0.65.0
	golang.org/x/sys v0.51.0
	google.golang.org/protobuf v1.36.11
	gvisor.dev/gvisor v0.0.0-20261005053113-a1873cad2d51
)

require (
	github.com/google/btree v1.1.2 // indirect
	github.com/quic-go/qpack v0.6.0 // indirect
	golang.org/x/crypto v0.61.0 // indirect
	golang.org/x/exp v0.0.0-20250711185948-6ae5c78190dc // indirect
	golang.org/x/sync v0.25.0 // indirect
	golang.org/x/text v0.45.0 // indirect
	golang.org/x/time v0.15.0 // indirect
)

replace dev.axiomcap/remote => ../remote
