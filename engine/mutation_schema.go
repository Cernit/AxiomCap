package main

import (
	"context"
	"path/filepath"
	"strings"
)

type schemaRequest struct {
	ID       string `json:"operationId"`
	Expected string `json:"expectedRevision"`
}
type schemaTarget struct {
	schemaRequest
	Group *string `json:"groupId"`
}
type schemaImport struct {
	schemaRequest
	Files []string `json:"fileIds"`
}
type schemaGroup struct {
	ID       string `json:"groupId"`
	Name     string `json:"name"`
	Messages int    `json:"messages"`
	Methods  int    `json:"methods"`
}
type schemaCatalog struct {
	Revision string        `json:"revision"`
	Active   string        `json:"active"`
	Groups   []schemaGroup `json:"groups"`
}

func (p *remotePeer) listSchemas() (schemaCatalog, error) {
	if !p.permits("schema_list") {
		return schemaCatalog{}, errReadForbidden
	}
	if !filepath.IsAbs(p.schemaRoot) {
		return schemaCatalog{}, errNeedsDevice
	}
	list, err := p.reader.e.schemas.command(command{Op: "schemaPreview", Action: "list", Path: p.schemaRoot})
	if err != nil {
		return schemaCatalog{}, errStorage
	}
	out := schemaCatalog{list.Revision, list.Active, make([]schemaGroup, 0, len(list.Groups))}
	for _, g := range list.Groups {
		out.Groups = append(out.Groups, schemaGroup{g.ID, g.Name, g.Messages, g.Methods})
	}
	return out, nil
}

func (p *remotePeer) requestSchemaImport(ctx context.Context, q schemaImport) (mutationResult, error) {
	if len(q.Files) == 0 || len(q.Files) > 32 {
		return mutationResult{}, errReadInvalid
	}
	return p.requestSchema(ctx, "schema_import", q.schemaRequest, "", q.Files)
}

func (p *remotePeer) requestSchema(ctx context.Context, action string, q schemaRequest, group string, ids []string) (mutationResult, error) {
	if !p.permits(action) {
		return mutationResult{}, errReadForbidden
	}
	if !filepath.IsAbs(p.schemaRoot) {
		return mutationResult{}, errNeedsDevice
	}
	if q.Expected == "" || action == "schema_remove" && group == "" {
		return mutationResult{}, errReadInvalid
	}
	r := mutationResult{ID: q.ID, Action: action}
	return p.propose(ctx, r, []any{q, group, ids}, func() (mutationPlan, error) {
		current, err := p.listSchemas()
		if err != nil {
			return mutationPlan{}, err
		}
		if current.Revision != q.Expected {
			return mutationPlan{}, errReadRevision
		}
		var expires int64
		change := func(commit bool, digest string) (schemaList, error) {
			cmd := command{Op: "schemaPreview", Action: strings.TrimPrefix(action, "schema_"), Path: p.schemaRoot,
				ExpectedRevision: q.Expected, ID: group}
			if commit {
				cmd.Op, cmd.Token = "protoSchema", digest
			}
			seen := map[string]bool{}
			total := 0
			for _, id := range ids {
				if seen[id] {
					return schemaList{}, errReadInvalid
				}
				seen[id] = true
				f, until, err := p.uploaded(id, true)
				if err != nil {
					return schemaList{}, err
				}
				if !commit && (expires == 0 || until < expires) {
					expires = until
				}
				total += len(f.Data)
				if total > protoSetLimit {
					return schemaList{}, errReadInvalid
				}
				cmd.Files = append(cmd.Files, f)
			}
			list, err := p.reader.e.schemas.change(cmd, p)
			switch err {
			case nil, errReadRevision, errUnauthorized, errStorage:
				return list, err
			default:
				return schemaList{}, errReadInvalid
			}
		}
		next, err := change(false, "")
		if err != nil {
			return mutationPlan{}, err
		}
		var target schemaGroup
		for _, g := range current.Groups {
			if g.ID == group {
				target = g
			}
		}
		if action == "schema_import" {
			for _, g := range next.Groups {
				if g.ID == next.Active {
					target = schemaGroup{g.ID, g.Name, g.Messages, g.Methods}
				}
			}
		}
		return mutationPlan{
			deadline: expires,
			count:    len(next.Groups),
			detail: struct {
				Target schemaGroup `json:"target"`
				Active string      `json:"active"`
				Next   string      `json:"next"`
			}{target, current.Active, next.Active},
			commit: func() (mutationOutcome, error) {
				result, err := change(true, next.FileDigest)
				if err != nil {
					return mutationOutcome{}, err
				}
				p.releaseFiles(ids...)
				return mutationOutcome{Revision: result.Revision}, nil
			},
		}, nil
	})
}

type localSchemaReview struct {
	localConfirmation
	schemaList
}

// Android reads a fresh file selection on each pass. Do not keep sources
// or a compiled schema attached to an abandoned confirmation.
func (e *Engine) localSchema(cmd command) (any, error) {
	if !filepath.IsAbs(cmd.Path) || cmd.ExpectedRevision == "" {
		return nil, errReadInvalid
	}
	switch cmd.Action {
	case "import":
		if cmd.ID != "" || len(cmd.Files) == 0 || len(cmd.Files) > 32 {
			return nil, errReadInvalid
		}
	case "select", "remove":
		if len(cmd.Files) > 0 || cmd.Action == "remove" && cmd.ID == "" {
			return nil, errReadInvalid
		}
	default:
		return nil, errReadInvalid
	}
	action := "schema_" + cmd.Action
	digest := readDigest(cmd.Path, cmd.ID, cmd.ExpectedRevision, cmd.Files)
	if cmd.Op == "schemaChangePreview" {
		cmd.Op, cmd.Token = "schemaPreview", ""
		list, err := e.schemas.command(cmd)
		if err != nil {
			return nil, err
		}
		review, err := e.reviewLocal(mutationResult{Action: action, Count: len(list.Groups)}, digest, list.FileDigest)
		return localSchemaReview{review, list}, err
	}
	return e.commitLocal(cmd.Token, action, digest, func(check string, _ mutationResult) (mutationOutcome, error) {
		cmd.Op, cmd.Token = "protoSchema", check
		list, err := e.schemas.command(cmd)
		return mutationOutcome{Revision: list.Revision}, err
	})
}
