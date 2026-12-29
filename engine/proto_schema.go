package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"path"
	"slices"
	"strings"
	"time"
	"unicode/utf8"

	"dev.axiomcap/remote"
	"github.com/bufbuild/protocompile"
	"github.com/bufbuild/protocompile/ast"
	"github.com/bufbuild/protocompile/parser"
	"github.com/bufbuild/protocompile/reporter"
	"google.golang.org/protobuf/encoding/protowire"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/reflect/protodesc"
	"google.golang.org/protobuf/reflect/protoreflect"
	"google.golang.org/protobuf/reflect/protoregistry"
	"google.golang.org/protobuf/types/descriptorpb"
	"google.golang.org/protobuf/types/dynamicpb"
)

const (
	protoSourceLimit = remote.ProtoSourceBytes
	protoSetLimit    = remote.ProtoSetBytes
)

type schemaFile struct {
	Name string
	Data []byte
}

// Immutable after publication. Do not register user types globally, where
// they could affect other decoders or collide with another API version.
type protoSchema struct {
	version  string
	names    []string
	types    *dynamicpb.Types
	messages map[string]protoreflect.MessageDescriptor
	methods  map[string]protoreflect.MethodDescriptor
}

// Android's document picker only supplies leaf names. Recover a unique
// import path for each selected file, without granting filesystem access.
func compileSources(files []schemaFile) (*descriptorpb.FileDescriptorSet, error) {
	var total int
	input := make(map[string]string)
	imports := make(map[string]string)
	for _, file := range files {
		total += len(file.Data)
		if total > protoSourceLimit {
			return nil, errors.New(".proto 文件合计超过 512 KiB")
		}
		if !strings.HasSuffix(strings.ToLower(file.Name), ".proto") || !utf8.Valid(file.Data) {
			return nil, errors.New("请同时选择 UTF-8 编码的 .proto 文件，或单独选择一个 .protoset")
		}
		if _, exists := input[file.Name]; exists {
			return nil, errors.New("所选文件含重名文件，请改用包含依赖的 .protoset")
		}
		input[file.Name] = string(file.Data)
		if len(files) == 1 {
			continue
		}
		tree, err := parser.Parse(file.Name, bytes.NewReader(file.Data), reporter.NewHandler(nil))
		if err != nil {
			return nil, err
		}
		for _, decl := range tree.Decls {
			if imp, ok := decl.(*ast.ImportNode); ok {
				full := imp.Name.AsString()
				leaf := path.Base(full)
				if previous, exists := imports[leaf]; exists && previous != full {
					return nil, fmt.Errorf("依赖 %q 路径不唯一，请使用 .protoset", leaf)
				}
				imports[leaf] = full
			}
		}
	}
	sources := make(map[string]string)
	var roots []string
	for leaf, data := range input {
		name := leaf
		if full, ok := imports[leaf]; ok {
			name = full
		}
		sources[name] = data
		roots = append(roots, name)
	}
	slices.Sort(roots)
	compiler := protocompile.Compiler{
		Resolver: protocompile.WithStandardImports(&protocompile.SourceResolver{
			Accessor: protocompile.SourceAccessorFromMap(sources),
		}),
		MaxParallelism: 2,
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	compiled, err := compiler.Compile(ctx, roots...)
	if err != nil {
		return nil, err
	}
	set := &descriptorpb.FileDescriptorSet{}
	for _, f := range compiled {
		set.File = append(set.File, protodesc.ToFileDescriptorProto(f))
	}
	return set, nil
}

func importSchema(files []schemaFile) ([]byte, *protoSchema, error) {
	if len(files) == 0 || len(files) > 32 {
		return nil, nil, errors.New("一次可选择 1 至 32 个文件")
	}
	for _, f := range files {
		if len(f.Name) > 255 || f.Name != path.Base(f.Name) || strings.ContainsAny(f.Name, "\\\x00\r\n") || len(f.Data) == 0 {
			return nil, nil, errors.New("文件名无效或内容为空")
		}
	}
	var set descriptorpb.FileDescriptorSet
	if len(files) == 1 && strings.HasSuffix(strings.ToLower(files[0].Name), ".protoset") {
		if err := readDescriptorSet(files[0].Data, &set); err != nil {
			return nil, nil, err
		}
	} else {
		src, err := compileSources(files)
		if err != nil {
			return nil, nil, fmt.Errorf("编译失败，请同时选择所有依赖文件。%s", clipMessage(err.Error(), 480))
		}
		set.File = src.File
	}
	// Don't retain source comments, source locations or source files.
	for _, f := range set.File {
		f.SourceCodeInfo = nil
	}
	data, err := (proto.MarshalOptions{Deterministic: true}).Marshal(&set)
	if err != nil || len(data) > protoSetLimit {
		return nil, nil, errors.New("编译后的描述符无效或超过 2 MiB")
	}
	schema, err := loadSchema(data)
	return data, schema, err
}

func readDescriptorSet(data []byte, set *descriptorpb.FileDescriptorSet) error {
	if len(data) > protoSetLimit {
		return errors.New(".protoset 文件超过 2 MiB")
	}
	// Even a small file can contain a million zero-length descriptors.
	// Count nested records before the generated decoder allocates them.
	budget := 65536
	if !descriptorShape(data, set.ProtoReflect().Descriptor(), 0, &budget) {
		return errors.New("描述符结构无效或超出类型库预览上限")
	}
	opts := proto.UnmarshalOptions{RecursionLimit: 48, Resolver: new(protoregistry.Types)}
	if opts.Unmarshal(data, set) != nil || len(set.File) == 0 || len(set.File) > 256 {
		return errors.New("需要有效的 FileDescriptorSet，最多包含 256 个文件")
	}
	return nil
}

func descriptorShape(data []byte, desc protoreflect.MessageDescriptor, depth int, budget *int) bool {
	*budget--
	if depth >= 48 || *budget < 0 {
		return false
	}
	for len(data) > 0 {
		id, kind, n := protowire.ConsumeTag(data)
		if n < 0 || !id.IsValid() || kind == protowire.StartGroupType {
			return false
		}
		data = data[n:]
		if kind == protowire.BytesType {
			payload, size := protowire.ConsumeBytes(data)
			if size < 0 {
				return false
			}
			if f := desc.Fields().ByNumber(id); f != nil {
				if f.Message() != nil && !descriptorShape(payload, f.Message(), depth+1, budget) {
					return false
				}
				if (f.Name() == "name" || f.Name() == "package") && len(payload) > 512 {
					return false
				}
			}
			n = size
		} else {
			n = protowire.ConsumeFieldValue(id, kind, data)
			if n < 0 {
				return false
			}
		}
		data = data[n:]
	}
	return true
}

// Both formats go through the same linker, including after an app restart.
// Supply missing standard imports only. Never fetch user imports from disk.
func loadSchema(data []byte) (*protoSchema, error) {
	var set descriptorpb.FileDescriptorSet
	if err := readDescriptorSet(data, &set); err != nil {
		return nil, err
	}
	std := protocompile.WithStandardImports(protocompile.CompositeResolver{})
	present := make(map[string]bool)
	for i, f := range set.File {
		// ProtoJSON relies on the exact shape of well-known types. Never
		// interpret a user-supplied replacement as a standard definition.
		if f.GetPackage() == "google.protobuf" {
			r, err := std.FindFileByPath(f.GetName())
			if err != nil || r.Desc == nil {
				return nil, errors.New("自定义消息不能使用 google.protobuf 保留包名")
			}
			set.File[i] = protodesc.ToFileDescriptorProto(r.Desc)
		}
		present[f.GetName()] = true
	}
	for i := 0; i < len(set.File); i++ {
		for _, dep := range set.File[i].Dependency {
			if present[dep] {
				continue
			}
			r, err := std.FindFileByPath(dep)
			if err != nil || r.Desc == nil {
				return nil, fmt.Errorf("缺少依赖 %q，请使用 --include_imports 重新生成 .protoset", clipMessage(dep, 160))
			}
			set.File = append(set.File, protodesc.ToFileDescriptorProto(r.Desc))
			present[dep] = true
		}
	}
	files, err := protodesc.NewFiles(&set)
	if err != nil {
		return nil, fmt.Errorf("无法加载描述符。%s", clipMessage(err.Error(), 480))
	}
	s := &protoSchema{
		types:    dynamicpb.NewTypes(files),
		messages: make(map[string]protoreflect.MessageDescriptor),
		methods:  make(map[string]protoreflect.MethodDescriptor),
	}
	var collect func(protoreflect.MessageDescriptors)
	collect = func(list protoreflect.MessageDescriptors) {
		for i := 0; i < list.Len(); i++ {
			m := list.Get(i)
			if !m.IsMapEntry() {
				s.messages[string(m.FullName())] = m
				collect(m.Messages())
			}
		}
	}
	files.RangeFiles(func(file protoreflect.FileDescriptor) bool {
		if file.Package() != "google.protobuf" {
			collect(file.Messages())
		}
		for i := 0; i < file.Services().Len(); i++ {
			service := file.Services().Get(i)
			for j := 0; j < service.Methods().Len(); j++ {
				m := service.Methods().Get(j)
				s.methods["/"+string(service.FullName())+"/"+string(m.Name())] = m
			}
		}
		return true
	})
	if len(s.messages)+len(s.methods) == 0 {
		return nil, errors.New("未找到可用的消息类型或 RPC 方法")
	}
	if len(s.messages)+len(s.methods) > 4096 {
		return nil, errors.New("消息类型和 RPC 方法总数超过 4096")
	}
	return s, nil
}
