package main

import (
	"cmp"
	"fmt"
	"net/url"
	"slices"
	"strconv"
	"strings"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/reflect/protoreflect"
	"google.golang.org/protobuf/types/dynamicpb"
)

func rpcPath(target string) string {
	u, err := url.Parse(target)
	if err != nil {
		return ""
	}
	return u.EscapedPath()
}

func streamKind(m protoreflect.MethodDescriptor) string {
	switch {
	case m.IsStreamingClient() && m.IsStreamingServer():
		return "双向流"
	case m.IsStreamingClient():
		return "客户端流"
	case m.IsStreamingServer():
		return "服务端流"
	default:
		return "一元调用"
	}
}

// Resolve the type for this side of the call only. A manual choice is local
// to the detail UI and never changes the captured exchange or global schema.
func (s *protoSchema) decode(data []byte, target string, response bool, override string) protoView {
	if len(data) > decodedLimit {
		return protoView{Notice: "Protobuf 消息超过预览上限"}
	}
	if s == nil {
		return wireView(data, "")
	}
	var desc protoreflect.MessageDescriptor
	var view protoView
	if override != "" {
		desc = s.messages[override]
	} else if method := s.methods[rpcPath(target)]; method != nil {
		view.Method, view.Stream = string(method.FullName()), streamKind(method)
		desc = method.Input()
		if response {
			desc = method.Output()
		}
	}
	if desc == nil {
		return wireView(data, "未匹配到方法，可手动选择消息类型。")
	}

	msg := dynamicpb.NewMessage(desc)
	opts := proto.UnmarshalOptions{Resolver: s.types, RecursionLimit: 32}
	if err := opts.Unmarshal(data, msg); err != nil {
		return wireView(data, "无法按 "+string(desc.FullName())+" 解码，已回退到字段编号。")
	}
	tree := typedTree{}
	view.Type = string(desc.FullName())
	view.Fields = tree.message(msg, 0)
	view.Truncated, view.Unknown = tree.cut, tree.unknown
	// ProtoJSON has special handling for Any, recursively unpacking arbitrary
	// embedded payloads outside the tree budget. Keep those as type_url/value.
	if !tree.cut && !tree.anyMessage {
		encoder := protojson.MarshalOptions{Resolver: s.types, UseProtoNames: true, Indent: "  "}
		if encoded, err := encoder.Marshal(msg); err == nil && len(encoded) <= decodedLimit {
			view.JSON = string(encoded)
		}
	}
	return view
}

type typedTree struct {
	protoBudget
	unknown, anyMessage bool
}

func protoType(f protoreflect.FieldDescriptor) string {
	if f.Message() != nil {
		return string(f.Message().FullName())
	}
	if f.Enum() != nil {
		return string(f.Enum().FullName())
	}
	return f.Kind().String()
}

func (b *typedTree) message(m protoreflect.Message, depth int) []protoField {
	if depth > protoDepth {
		b.cut = true
		return nil
	}
	if m.Descriptor().FullName() == "google.protobuf.Any" {
		b.anyMessage = true
	}
	// Range only visits present fields, including extensions, in unspecified
	// order. Sort before allocating the shared budget among the children.
	var present []protoreflect.FieldDescriptor
	m.Range(func(f protoreflect.FieldDescriptor, _ protoreflect.Value) bool {
		present = append(present, f)
		return true
	})
	slices.SortFunc(present, func(a, b protoreflect.FieldDescriptor) int { return cmp.Compare(a.Number(), b.Number()) })
	var fields []protoField
	for _, f := range present {
		if !b.take() {
			break
		}
		v := m.Get(f)
		item := protoField{Name: f.TextName(), Number: int(f.Number()), Type: protoType(f)}
		switch {
		case f.IsList():
			list := v.List()
			item.Type = "repeated " + item.Type
			item.Value = fmt.Sprintf("%d 项", list.Len())
			for i := 0; i < list.Len() && b.take(); i++ {
				child := protoField{Name: fmt.Sprintf("[%d]", i), Type: protoType(f)}
				b.singular(&child, f, list.Get(i), depth)
				item.Children = append(item.Children, child)
			}
		case f.IsMap():
			entries := v.Map()
			item.Type = fmt.Sprintf("map<%s, %s>", protoType(f.MapKey()), protoType(f.MapValue()))
			item.Value = fmt.Sprintf("%d 项", entries.Len())
			var keys []protoreflect.MapKey
			entries.Range(func(k protoreflect.MapKey, _ protoreflect.Value) bool {
				keys = append(keys, k)
				return true
			})
			slices.SortFunc(keys, func(a, b protoreflect.MapKey) int { return strings.Compare(a.String(), b.String()) })
			for _, k := range keys {
				if !b.take() {
					break
				}
				name := k.String()
				if f.MapKey().Kind() == protoreflect.StringKind {
					name = strconv.Quote(clipMessage(name, 256))
				}
				child := protoField{Name: name, Type: protoType(f.MapValue())}
				b.singular(&child, f.MapValue(), entries.Get(k), depth)
				item.Children = append(item.Children, child)
			}
		default:
			b.singular(&item, f, v, depth)
		}
		fields = append(fields, item)
	}
	if extra := m.GetUnknown(); len(extra) > 0 {
		b.unknown = true
		unknown, _ := b.wire(extra, depth)
		fields = append(fields, unknown...)
	}
	return fields
}

func (b *typedTree) singular(item *protoField, f protoreflect.FieldDescriptor, v protoreflect.Value, depth int) {
	switch f.Kind() {
	case protoreflect.MessageKind, protoreflect.GroupKind:
		item.Children = b.message(v.Message(), depth+1)
		if len(item.Children) == 0 && !b.cut {
			item.Value = "{}"
		}
	case protoreflect.EnumKind:
		item.Value = strconv.Itoa(int(v.Enum()))
		if e := f.Enum().Values().ByNumber(v.Enum()); e != nil {
			item.Value = fmt.Sprintf("%s (%d)", e.Name(), v.Enum())
		}
	case protoreflect.BytesKind:
		item.Type = fmt.Sprintf("bytes[%d]", len(v.Bytes()))
		item.Value = protoHex(v.Bytes())
	case protoreflect.StringKind:
		item.Value = strconv.Quote(clipMessage(v.String(), 512))
	default:
		item.Value = v.String()
	}
}
