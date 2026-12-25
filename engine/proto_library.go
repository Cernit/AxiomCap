package main

import (
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"maps"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"sync/atomic"
)

type protoLibrary struct {
	mu     sync.Mutex
	active atomic.Pointer[protoSchema]
}

type schemaInfo struct {
	ID, Name          string
	Messages, Methods int
}

type savedSchema struct {
	schemaInfo
	Data []byte
}

type schemaIndex struct {
	Active string
	Groups []savedSchema
}

type schemaList struct {
	Revision     string
	BaseRevision string `json:",omitempty"`
	FileDigest   string `json:",omitempty"`
	Active       string
	Groups       []schemaInfo
	Types        []string
}

const schemaStorageLimit = 8 << 20

func readSchemas(name string) (schemaIndex, error) {
	var index schemaIndex
	f, err := os.Open(name)
	if errors.Is(err, os.ErrNotExist) {
		return index, nil
	}
	if err != nil {
		return index, err
	}
	defer f.Close()
	// Includes Base64 expansion and metadata.
	raw, err := io.ReadAll(io.LimitReader(f, 12<<20))
	if err != nil || json.Unmarshal(raw, &index) != nil {
		return index, errors.New("本机 Protobuf 类型库损坏")
	}
	return index, nil
}

// Commit the complete catalog before publishing a new active schema. A
// failed import or storage error leaves both the old file and preview intact.
func saveSchemas(name string, index schemaIndex, peer *remotePeer) error {
	f, err := os.CreateTemp(filepath.Dir(name), ".schemas-")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	if err = json.NewEncoder(f).Encode(index); err == nil {
		err = f.Sync()
	}
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		return err
	}
	// A grant may be revoked while a large catalog is being written or
	// synced. The rename is the publication point, not the temporary write.
	if peer != nil && peer.revoked() {
		return errUnauthorized
	}
	return os.Rename(f.Name(), name)
}

func (l *protoLibrary) command(cmd command) (schemaList, error) {
	return l.change(cmd, nil)
}

func (index schemaIndex) revision() string {
	groups := make([]string, 0, len(index.Groups))
	for _, g := range index.Groups {
		groups = append(groups, readDigest(g.schemaInfo, fileDigest(g.Data)))
	}
	return readDigest(index.Active, groups)
}

// Validate previews with the same compiler and budget as a real change.
// Never publish or persist the tentative active types.
func (l *protoLibrary) change(cmd command, peer *remotePeer) (schemaList, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	var out schemaList
	name := filepath.Join(cmd.Path, "protobuf-schemas.json")
	index, err := readSchemas(name)
	if err != nil {
		return out, err
	}
	base := index.revision()
	if cmd.ExpectedRevision != "" && cmd.ExpectedRevision != base {
		return out, errReadRevision
	}
	preview := cmd.Op == "schemaPreview"
	var active *protoSchema
	switch cmd.Action {
	case "list":
		// A remote catalog read needs only metadata. Do not rebuild the
		// active decoder or publish any state on this path.
		if preview {
			out.Active, out.Revision, out.BaseRevision = index.Active, base, base
			for _, g := range index.Groups {
				out.Groups = append(out.Groups, g.schemaInfo)
			}
			return out, nil
		}
	case "import":
		out.FileDigest = readDigest(cmd.Files)
		if cmd.Token != "" && cmd.Token != out.FileDigest {
			return out, errReadRevision
		}
		data, s, err := importSchema(cmd.Files)
		if err != nil {
			return out, err
		}
		id := fmt.Sprintf("%x", sha256.Sum256(data))
		n := len(data)
		exists := false
		for _, group := range index.Groups {
			exists = exists || group.ID == id
			n += len(group.Data)
		}
		if !exists {
			if len(index.Groups) >= 16 || n > schemaStorageLimit {
				return out, errors.New("类型库最多保留 16 组、合计 8 MiB，请先移除不用的类型")
			}
			title := cmd.Files[0].Name
			if len(cmd.Files) > 1 {
				title += fmt.Sprintf(" 等 %d 个文件", len(cmd.Files))
			}
			info := schemaInfo{ID: id, Name: title, Messages: len(s.messages), Methods: len(s.methods)}
			index.Groups = append(index.Groups, savedSchema{info, data})
		}
		active, index.Active = s, id
	case "select":
		index.Active = cmd.ID
	case "remove":
		i := slices.IndexFunc(index.Groups, func(g savedSchema) bool { return g.ID == cmd.ID })
		if i < 0 {
			return out, errors.New("找不到该组类型")
		}
		index.Groups = slices.Delete(index.Groups, i, i+1)
		if index.Active == cmd.ID {
			index.Active = ""
		}
	default:
		return out, errors.New("不支持的类型库操作")
	}
	for _, g := range index.Groups {
		out.Groups = append(out.Groups, g.schemaInfo)
		if g.ID == index.Active && active == nil {
			active, err = loadSchema(g.Data)
			if err != nil {
				return out, err
			}
		}
	}
	if index.Active != "" && active == nil {
		return out, errors.New("找不到所选的类型")
	}
	out.Active = index.Active
	out.Revision = index.revision()
	if preview {
		out.BaseRevision = base
		return out, nil
	}
	if cmd.Action != "list" {
		if peer != nil && peer.revoked() {
			return out, errUnauthorized
		}
		if err := saveSchemas(name, index, peer); err != nil {
			if err == errUnauthorized {
				return out, err
			}
			return out, errStorage
		}
	}
	if active != nil {
		active.version = readDigest(index.Active)
		active.names = slices.Sorted(maps.Keys(active.messages))
		out.Types = slices.Clone(active.names)
	}
	l.active.Store(active)
	return out, nil
}
