package remote

import (
	"os"
	"path/filepath"
)

// Replace one user-private state file without exposing a partially written
// trust list, including when the host or connector is stopped mid-write.
func Save(path string, data []byte) error {
	file, err := os.CreateTemp(filepath.Dir(path), ".axiom-*")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	if _, err = file.Write(data); err == nil {
		err = file.Sync()
	}
	if closeErr := file.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	return os.Rename(file.Name(), path)
}
