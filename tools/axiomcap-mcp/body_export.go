package main

import (
	"bufio"
	"compress/gzip"
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"

	"dev.axiomcap/remote"
	"github.com/google/jsonschema-go/jsonschema"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

type bodyExportInput struct {
	bodySelection
	Decompress bool `json:"decompress,omitempty" jsonschema:"Decompress complete gzip bodies by signature (64 MiB output limit). Default preserves retained bytes."`
}

func bodyExportSchema() *jsonschema.Schema {
	in, err := jsonschema.For[bodyExportInput](nil)
	if err != nil {
		panic(err)
	}
	rejectNulls(in)
	in.Properties["source"].Enum = enumValues(remote.ReadSources())
	in.Properties["version"].MinLength = new(1)
	in.Properties["direction"].Enum = []any{"request", "response"}
	for _, id := range in.Properties["ref"].Properties {
		id.MinLength = new(1)
	}
	return in
}

func addBodyExport(s *mcp.Server, p *phone) {
	mcp.AddTool(s, &mcp.Tool{
		Name: "records_body_export", InputSchema: bodyExportSchema(),
		Description: "With permission, save one retained body to a new temporary file on this computer via records_body. Returns path and metadata only. Check partial and incomplete.",
		Annotations: &mcp.ToolAnnotations{DestructiveHint: new(false)},
	}, func(ctx context.Context, _ *mcp.CallToolRequest, args bodyExportInput) (*mcp.CallToolResult, map[string]any, error) {
		out, err := p.exportBody(ctx, args)
		if err != nil {
			return toolFailure(err, false), nil, nil
		}
		return nil, out, nil
	})
}

// The CLI bypasses the SDK. Enforce the same selection and file policy here.
func (p *phone) exportBodyCLI(ctx context.Context, data []byte, out io.Writer) error {
	schema, err := bodyExportSchema().Resolve(nil)
	if err != nil {
		return err
	}
	var value any
	var args bodyExportInput
	if json.Unmarshal(data, &value) != nil || schema.Validate(value) != nil || json.Unmarshal(data, &args) != nil {
		return errors.New("invalid_argument")
	}
	result, err := p.exportBody(ctx, args)
	if err != nil {
		return err
	}
	return json.NewEncoder(out).Encode(result)
}

// Keep a single page in memory. Only this metadata can reach the receipt.
type bodyMetadata struct {
	Message    string `json:"message"`
	Retained   int    `json:"retainedBytes"`
	Size       int64  `json:"size"`
	Partial    bool   `json:"partial"`
	Incomplete bool   `json:"incomplete"`
	Decoded    bool   `json:"decoded"`
}

type bodyStream struct {
	ctx   context.Context
	phone *phone
	query bodyInput
	meta  bodyMetadata
	data  []byte
	err   error
}

func (r *bodyStream) next() error {
	if err := r.ctx.Err(); err != nil {
		return err
	}
	q := &r.query
	var page struct {
		sample
		bodyMetadata
		Offset   int    `json:"offset"`
		Bytes    int    `json:"bytes"`
		Next     *int   `json:"nextOffset"`
		Encoding string `json:"encoding"`
		Data     []byte `json:"data"` // encoding/json decodes standard Base64 per page.
	}
	// The first page may represent an empty body. Missing counts must not
	// be mistaken for a successful zero-byte export.
	page.Offset, page.Bytes, page.Retained, page.Size = -1, -1, -1, -1
	if err := r.phone.post(r.ctx, "records_body", q, &page); err != nil {
		return err
	}
	if page.sample != q.sample || q.Offset != 0 && page.bodyMetadata != r.meta {
		return errors.New("revision_conflict")
	}
	if q.Direction == "request" {
		if page.Message != "Request" && !(q.Actual && page.Message == "Sent") {
			return unavailable
		}
	} else if page.Message != "Response" && page.Message != "Delivered" {
		// A local response can have only a Delivered version.
		return unavailable
	}
	end := q.Offset + len(page.Data)
	if page.Offset != q.Offset || page.Encoding != "base64" || page.Data == nil || page.Size < 0 ||
		page.Bytes != len(page.Data) || page.Bytes > q.Limit || page.Retained > remote.MaxStoredBodyBytes ||
		end > page.Retained || (page.Bytes == 0 && page.Retained != 0) {
		return unavailable
	}
	if (end < page.Retained) != (page.Next != nil) || page.Next != nil && *page.Next != end {
		return unavailable
	}
	r.meta, r.data, q.Offset = page.bodyMetadata, page.Data, end
	return nil
}

func (r *bodyStream) Read(b []byte) (int, error) {
	if err := r.ctx.Err(); err != nil {
		return 0, err
	}
	if len(r.data) == 0 {
		if r.query.Offset == r.meta.Retained {
			return 0, io.EOF
		}
		if r.err = r.next(); r.err != nil {
			return 0, r.err
		}
	}
	n := copy(b, r.data)
	r.data = r.data[n:]
	return n, nil
}

func (p *phone) exportBody(ctx context.Context, args bodyExportInput) (map[string]any, error) {
	if p.pin != nil {
		bound, err := p.pin()
		if err != nil {
			return nil, err
		}
		p = bound
	}
	stream := &bodyStream{ctx: ctx, phone: p, query: bodyInput{
		bodySelection: args.bodySelection, Limit: remote.BodyPageBytes, Encoding: "base64",
	}}
	if err := stream.next(); err != nil {
		return nil, err
	}
	meta := stream.meta
	partial := meta.Partial || int64(meta.Retained) < meta.Size
	var src io.Reader = stream
	unzipped := false
	if args.Decompress && !meta.Decoded && !partial && meta.Retained >= 2 {
		reader := bufio.NewReader(stream)
		magic, err := reader.Peek(2)
		if err != nil {
			return nil, err
		}
		src = reader
		if magic[0] == 0x1f && magic[1] == 0x8b {
			// Decode the entire stream together, including the final checksum.
			z, err := gzip.NewReader(reader)
			if err != nil {
				if stream.err != nil {
					return nil, stream.err
				}
				return nil, errors.New("body_decode_failed")
			}
			defer z.Close()
			src, unzipped = z, true
		}
	}

	// Neither captured content nor tool arguments may select a filesystem path.
	dir, err := filepath.Abs(os.TempDir())
	if err != nil {
		return nil, errors.New("body_export_failed")
	}
	file, err := os.CreateTemp(dir, "axiomcap-body-*.bin")
	if err != nil {
		return nil, errors.New("body_export_failed")
	}
	keep := false
	defer func() {
		if !keep {
			os.Remove(file.Name())
		}
	}()
	written, copyErr := io.Copy(file, io.LimitReader(src, remote.MaxStoredBodyBytes+1))
	closeErr := file.Close()
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if stream.err != nil {
		return nil, stream.err
	}
	if written > remote.MaxStoredBodyBytes {
		return nil, errors.New("body_decode_limit")
	}
	if copyErr != nil {
		if _, local := errors.AsType[*os.PathError](copyErr); !local && unzipped {
			return nil, errors.New("body_decode_failed")
		}
		return nil, errors.New("body_export_failed")
	}
	if closeErr != nil {
		return nil, errors.New("body_export_failed")
	}
	keep = true
	return map[string]any{
		"path": file.Name(), "bytes": written, "message": meta.Message,
		"retainedBytes": meta.Retained, "size": meta.Size, "partial": partial,
		"incomplete": meta.Incomplete || partial, "decoded": meta.Decoded, "decompressed": unzipped,
	}, nil
}
