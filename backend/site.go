package main

import (
	"embed"
	"io/fs"
	"net/http"
	"strings"
)

// The public front page (web/), embedded in the binary so the image stays one file.
//
//go:embed web
var webFiles embed.FS

func site() http.Handler {
	root, _ := fs.Sub(webFiles, "web")
	files := http.FileServer(http.FS(root))
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.HasPrefix(r.URL.Path, "/api/") {
			writeErr(w, 404, "not found")
			return
		}
		h := w.Header()
		h.Set("X-Content-Type-Options", "nosniff")
		h.Set("Referrer-Policy", "no-referrer")
		h.Set("Content-Security-Policy", "default-src 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; script-src 'self' 'unsafe-inline'; frame-ancestors 'none'")
		if strings.HasSuffix(r.URL.Path, ".ttf") {
			h.Set("Cache-Control", "public, max-age=2592000")
		} else {
			h.Set("Cache-Control", "public, max-age=600")
		}
		files.ServeHTTP(w, r)
	})
}
