package remote

// PacketOptions belongs to one preflight or start, never the saved workspace.
// A missing switch inherits the phone's one-shot choice. Explicit false must
// survive both the MCP SDK's typed decode and the second marshal for HTTP.
type PacketOptions struct {
	Packets         *bool `json:"packets,omitempty" jsonschema:"Record raw TCP/UDP packets for this capture only. Requires VPN or Root transparent proxy and one app with an exclusive UID. Root must support dual-stack TCP and UDP via TUN at startup. Omit to use the phone's pending choice. False disables raw packets for this start."`
	ServerFirstPort *int  `json:"serverFirstPort,omitempty" jsonschema:"Optional TCP port for a known server-first protocol. Requires packets=true. Use 1-65535 except 53. Omit if unsure."`
}

func (o PacketOptions) Valid() bool {
	return o.ServerFirstPort == nil || o.Packets != nil && *o.Packets && ValidServerFirstPort(*o.ServerFirstPort)
}

func ValidServerFirstPort(port int) bool {
	return port >= 1 && port <= 65535 && port != 53
}
