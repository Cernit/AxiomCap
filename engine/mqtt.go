package main

import (
	"bufio"
	"encoding/binary"
	"io"
	"unicode/utf8"
)

// Read only the CONNECT protocol name and level. The CONNECT payload, which
// can contain client credentials, is never retained.
func mqttProtocol(r *bufio.Reader) string {
	for i := 1; i <= 4; i++ {
		b, err := r.Peek(i + 1)
		if err != nil || b[0] != 0x10 {
			return ""
		}
		if b[i]&128 != 0 {
			continue
		}
		b, err = r.Peek(i + 8)
		if err != nil {
			return ""
		}
		switch string(b[i+1:]) {
		case "\x00\x04MQTT\x04":
			return "MQTT/3.1.1"
		case "\x00\x04MQTT\x05":
			return "MQTT/5.0"
		case "\x00\x06MQIsd":
			b, err = r.Peek(i + 10)
			if err == nil && string(b[i+1:]) == "\x00\x06MQIsdp\x03" {
				return "MQTT/3.1"
			}
		}
		return ""
	}
	return ""
}

func mqttLength(r io.Reader) (int64, error) {
	var b [1]byte
	var n int64
	for shift := 0; shift <= 21; shift += 7 {
		if _, err := io.ReadFull(r, b[:]); err != nil {
			return 0, err
		}
		n |= int64(b[0]&127) << shift
		if b[0]&128 == 0 {
			return n, nil
		}
	}
	return 0, errUnknownFrame
}

var mqttKinds = [...]string{"", "CONNECT", "CONNACK", "PUBLISH", "PUBACK", "PUBREC", "PUBREL", "PUBCOMP", "SUBSCRIBE", "SUBACK", "UNSUBSCRIBE", "UNSUBACK", "PINGREQ", "PINGRESP", "DISCONNECT", "AUTH"}

func mqttMessage(r *bufio.Reader, v5 bool) (StreamMessage, error) {
	var m StreamMessage
	flags, err := r.ReadByte()
	if err != nil {
		return m, err
	}
	kind := flags >> 4
	if kind == 0 || kind == 15 && !v5 {
		return m, errUnknownFrame
	}
	size, err := mqttLength(r)
	if err != nil {
		return m, err
	}
	m.Kind, m.Size = mqttKinds[kind], size
	packet := &io.LimitedReader{R: r, N: size}
	if kind == 3 {
		var b [2]byte
		if _, err = io.ReadFull(packet, b[:]); err != nil {
			return m, errUnknownFrame
		}
		topicLen := int(binary.BigEndian.Uint16(b[:]))
		if topicLen > 2048 || int64(topicLen) > packet.N {
			m.Partial = true
		} else {
			topic := make([]byte, topicLen)
			if _, err = io.ReadFull(packet, topic); err != nil || !utf8.Valid(topic) {
				return m, errUnknownFrame
			}
			m.Topic = string(topic)
			if flags&6 != 0 { // QoS 1 and 2 include a packet identifier.
				if _, err = io.ReadFull(packet, b[:]); err != nil {
					return m, errUnknownFrame
				}
			}
			if v5 {
				props, err := mqttLength(packet)
				if err != nil || props > packet.N {
					return m, errUnknownFrame
				}
				if _, err = io.CopyN(io.Discard, packet, props); err != nil {
					return m, err
				}
			}
			m.Size = packet.N
			m.Body, err = io.ReadAll(io.LimitReader(packet, bodyLimit))
			if err != nil {
				return m, err
			}
			m.Partial = packet.N != 0
		}
	}
	if _, err = io.CopyN(io.Discard, packet, packet.N); err != nil {
		return m, err
	}
	return m, nil
}

func (e *Engine) relayMQTT(dst io.Writer, src io.Reader, x Exchange, outgoing bool) {
	r := bufio.NewReader(io.TeeReader(src, dst))
	for {
		msg, err := mqttMessage(r, x.Protocol == "MQTT/5.0")
		if err != nil {
			if err == errUnknownFrame {
				_, _ = io.Copy(io.Discard, r)
			}
			return
		}
		msg.Outgoing = outgoing
		e.addMessage(x.ID, msg)
	}
}
