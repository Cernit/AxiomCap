package inspect

// Window selects rows from a complete result. The zero value selects all
// rows for a local snapshot. Offset counts visible rows after filtering.
type Window struct {
	Offset, Limit int
	OnlyChanged   bool
}

func (w Window) bounds(n int) (int, int) {
	start := min(n, w.Offset)
	if w.Limit == 0 {
		return start, n
	}
	return start, min(n, start+w.Limit)
}

type Counts struct{ Total, Changed int }

func (c Counts) Visible(onlyChanged bool) int {
	if onlyChanged {
		return c.Changed
	}
	return c.Total
}

// Select also handles summary fields built by the record reader.
func (w Window) Select(d *Differences) Counts {
	counts := Counts{Total: len(d.Fields)}
	for i := range d.Fields {
		if d.Fields[i].Changed {
			if w.OnlyChanged {
				d.Fields[counts.Changed] = d.Fields[i]
			}
			counts.Changed++
		}
	}
	start, end := w.bounds(counts.Visible(w.OnlyChanged))
	d.Fields = d.Fields[start:end]
	return counts
}
