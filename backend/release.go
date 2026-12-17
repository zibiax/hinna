package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"time"
)

// The public APK download. The GitHub repository is private, so its release files can't be
// linked to; the Android workflow uploads each tagged release here instead (admin token), and
// the website links to /download.

type releaseInfo struct {
	Version   string `json:"version"`
	File      string `json:"file"`
	Size      int64  `json:"size"`
	SHA256    string `json:"sha256"`
	Published string `json:"published"`
}

var versionRe = regexp.MustCompile(`^[0-9]+(\.[0-9]+){1,3}([-+][0-9A-Za-z.-]+)?$`)

func (s *Server) releaseDir() string {
	return filepath.Join(filepath.Dir(s.cfg.DBPath), "releases")
}

func (s *Server) latestRelease() (*releaseInfo, error) {
	b, err := os.ReadFile(filepath.Join(s.releaseDir(), "latest.json"))
	if err != nil {
		return nil, err
	}
	var ri releaseInfo
	return &ri, json.Unmarshal(b, &ri)
}

// POST /api/admin/release?version=0.2.0 with the APK as the request body
func (s *Server) adminUploadRelease(w http.ResponseWriter, r *http.Request) {
	version := strings.TrimPrefix(r.URL.Query().Get("version"), "v")
	if !versionRe.MatchString(version) {
		writeErr(w, 400, "version like 0.2.0 required")
		return
	}
	dir := s.releaseDir()
	if err := os.MkdirAll(dir, 0o755); err != nil {
		writeErr(w, 500, err.Error())
		return
	}
	tmp, err := os.CreateTemp(dir, "upload-*")
	if err != nil {
		writeErr(w, 500, err.Error())
		return
	}
	defer os.Remove(tmp.Name())
	h := sha256.New()
	n, err := io.Copy(io.MultiWriter(tmp, h), http.MaxBytesReader(w, r.Body, 200<<20))
	tmp.Close()
	if err != nil {
		writeErr(w, 400, "upload failed: "+err.Error())
		return
	}
	// An APK is a zip file
	head := make([]byte, 4)
	if f, err := os.Open(tmp.Name()); err == nil {
		io.ReadFull(f, head)
		f.Close()
	}
	if n < 1<<20 || !bytes.Equal(head, []byte("PK\x03\x04")) {
		writeErr(w, 400, "that doesn't look like an APK")
		return
	}
	name := "hinna-" + version + ".apk"
	if err := os.Rename(tmp.Name(), filepath.Join(dir, name)); err != nil {
		writeErr(w, 500, err.Error())
		return
	}
	ri := releaseInfo{Version: version, File: name, Size: n, SHA256: hex.EncodeToString(h.Sum(nil)), Published: time.Now().UTC().Format(time.RFC3339)}
	b, _ := json.MarshalIndent(ri, "", "  ")
	if err := os.WriteFile(filepath.Join(dir, "latest.json"), b, 0o644); err != nil {
		writeErr(w, 500, err.Error())
		return
	}
	// Keep the two newest APKs
	apks, _ := filepath.Glob(filepath.Join(dir, "hinna-*.apk"))
	sort.Slice(apks, func(i, j int) bool {
		a, _ := os.Stat(apks[i])
		b, _ := os.Stat(apks[j])
		return a.ModTime().After(b.ModTime())
	})
	for _, old := range apks[min(2, len(apks)):] {
		os.Remove(old)
	}
	writeJSON(w, 200, ri)
}

// GET /download: the latest APK
func (s *Server) download(w http.ResponseWriter, r *http.Request) {
	ri, err := s.latestRelease()
	if err != nil {
		writeErr(w, 404, "no release published yet")
		return
	}
	f, err := os.Open(filepath.Join(s.releaseDir(), ri.File))
	if err != nil {
		writeErr(w, 404, "no release published yet")
		return
	}
	defer f.Close()
	st, _ := f.Stat()
	w.Header().Set("Content-Type", "application/vnd.android.package-archive")
	w.Header().Set("Content-Disposition", fmt.Sprintf(`attachment; filename="%s"`, ri.File))
	w.Header().Set("Cache-Control", "no-cache")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	http.ServeContent(w, r, ri.File, st.ModTime(), f)
}

// GET /download/latest.json: version, size and checksum for the website
func (s *Server) downloadInfo(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-cache")
	ri, err := s.latestRelease()
	if err != nil {
		writeErr(w, 404, "no release published yet")
		return
	}
	writeJSON(w, 200, ri)
}
