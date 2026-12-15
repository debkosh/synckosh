package main

import (
	"bytes"
	"context"
	"database/sql"
	"embed"
	"encoding/json"
	"errors"
	"fmt"
	"html/template"
	"log"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/debkosh/signin"
	"github.com/debkosh/synckosh/server"
)

// Deletes are kept this long for devices that are away. A device away longer
// starts over from the server's copy.
const keepDeletes = 90 * 24 * time.Hour

//go:embed page.html
var pageHTML string

//go:embed page.css page.js icon.svg
var assets embed.FS

type app struct {
	auth    *signin.Handler
	buckets *Buckets
	sync    *server.Server
	url     string
	page    *template.Template

	exporting sync.Map // ids of buckets being exported now
}

type bucketKey struct{}

func newApp(db *sql.DB, users *signin.Users, auth *signin.Handler, baseURL string) *app {
	srv := server.New(&SyncStore{db: db}, func(r *http.Request) (string, error) {
		id, _ := r.Context().Value(bucketKey{}).(string)
		if id == "" {
			return "", errors.New("no bucket")
		}
		return id, nil
	})
	srv.CleanupAfter = keepDeletes
	return &app{
		auth: auth, buckets: &Buckets{db: db, users: users}, sync: srv, url: strings.TrimRight(baseURL, "/"),
		page: template.Must(template.New("page").Funcs(template.FuncMap{"size": size, "ago": ago, "day": day, "short": short}).Parse(pageHTML)),
	}
}

func (a *app) handler() http.Handler {
	mux := http.NewServeMux()
	a.auth.Mount(mux)
	mux.HandleFunc("/sync/", a.serveSync)
	mux.HandleFunc("GET /{$}", a.home)
	guard := http.NewCrossOriginProtection()
	act := func(pattern string, do func(http.ResponseWriter, *http.Request, signin.User) error) {
		mux.Handle(pattern, guard.Handler(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			r.Body = http.MaxBytesReader(w, r.Body, 64<<10)
			user, ok := a.auth.User(w, r)
			if !ok {
				http.Redirect(w, r, "/", http.StatusSeeOther)
				return
			}
			err := do(w, r, user)
			if errors.Is(err, signin.ErrNotFound) {
				http.NotFound(w, r)
			} else if err != nil {
				a.render(w, r, user, "", err.Error())
			}
		})))
	}
	act("POST /buckets", a.create)
	act("POST /buckets/{id}/token", a.rotate)
	act("POST /buckets/{id}/reset", a.back(a.buckets.Reset))
	act("POST /buckets/{id}/delete", a.back(a.buckets.Delete))
	act("POST /buckets/{id}/export", a.export)
	for _, name := range []string{"page.css", "page.js", "icon.svg"} {
		mux.HandleFunc("GET /"+name, func(w http.ResponseWriter, r *http.Request) { http.ServeFileFS(w, r, assets, name) })
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		h := w.Header()
		h.Set("X-Content-Type-Options", "nosniff")
		h.Set("Referrer-Policy", "same-origin")
		h.Set("Content-Security-Policy", "default-src 'none'; style-src 'self'; script-src 'self'; img-src 'self'; frame-ancestors 'none'; base-uri 'none'")
		mux.ServeHTTP(w, r)
	})
}

// serveSync finds the bucket from the token, in "Authorization: Bearer" on
// /sync/v1/... or in the path, /sync/<token>/v1/..., and hands the protocol
// the request without the token. Nothing else in a request names a bucket.
func (a *app) serveSync(w http.ResponseWriter, r *http.Request) {
	rest := strings.TrimPrefix(r.URL.Path, "/sync")
	token := bearer(r)
	if first, tail, _ := strings.Cut(strings.TrimPrefix(rest, "/"), "/"); first != "v1" {
		if token != "" && token != first {
			unauthorized(w)
			return
		}
		token, rest = first, "/"+tail
	}
	if token == "" {
		unauthorized(w)
		return
	}
	b, err := a.buckets.ByToken(r.Context(), token)
	if errors.Is(err, signin.ErrNotFound) {
		unauthorized(w)
		return
	}
	if err != nil {
		log.Printf("sync: find bucket: %v", err)
		http.Error(w, "server error", http.StatusInternalServerError)
		return
	}
	r2 := r.WithContext(context.WithValue(r.Context(), bucketKey{}, b.ID))
	r2.URL = &url.URL{Path: rest, RawQuery: r.URL.RawQuery}
	r2.RequestURI = ""
	a.sync.ServeHTTP(w, r2)
}

func bearer(r *http.Request) string {
	scheme, token, _ := strings.Cut(strings.TrimSpace(r.Header.Get("Authorization")), " ")
	if !strings.EqualFold(scheme, "bearer") {
		return ""
	}
	return strings.TrimSpace(token)
}

func unauthorized(w http.ResponseWriter) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(http.StatusUnauthorized)
	_, _ = w.Write([]byte(`{"error":"not signed in"}` + "\n"))
}

// cleanup removes old deletes once a day.
func (a *app) cleanup(ctx context.Context) {
	for t := time.NewTicker(24 * time.Hour); ; {
		select {
		case <-ctx.Done():
			t.Stop()
			return
		case <-t.C:
			if n, err := a.sync.Cleanup(); err != nil {
				log.Printf("cleanup: %v", err)
			} else if n > 0 {
				log.Printf("cleanup removed %d deleted items", n)
			}
		}
	}
}

type bucketView struct {
	Bucket
	Stats
	Server, Address string
	Fresh           bool
}

// ProjectB opens Project B's sync settings with the address filled in.
func (b bucketView) ProjectB() template.URL {
	return template.URL("project-b://sync?address=" + url.QueryEscape(b.Address))
}

func (a *app) home(w http.ResponseWriter, r *http.Request) {
	user, _ := a.auth.User(w, r)
	a.render(w, r, user, r.URL.Query().Get("new"), r.URL.Query().Get("login_error"))
}

func (a *app) render(w http.ResponseWriter, r *http.Request, user signin.User, fresh, problem string) {
	view := struct {
		User    signin.User
		Buckets []bucketView
		Problem string
		Host    string
	}{User: user, Problem: problem, Host: r.Host}
	if user.ID != "" {
		list, err := a.buckets.List(r.Context(), user.ID)
		var stats map[string]Stats
		if err == nil {
			stats, err = a.buckets.StatsFor(r.Context(), user.ID)
		}
		if err != nil {
			log.Printf("list buckets: %v", err)
			http.Error(w, "could not load your buckets", http.StatusInternalServerError)
			return
		}
		for _, b := range list {
			v := bucketView{Bucket: b, Stats: stats[b.ID], Server: a.url + "/sync", Fresh: b.ID == fresh}
			if b.Token != "" {
				v.Address = v.Server + "/" + b.Token
			}
			view.Buckets = append(view.Buckets, v)
		}
	}
	var out bytes.Buffer
	if err := a.page.Execute(&out, view); err != nil {
		log.Printf("page: %v", err)
		http.Error(w, "server error", http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store") // the page holds tokens
	_, _ = w.Write(out.Bytes())
}

func (a *app) create(w http.ResponseWriter, r *http.Request, user signin.User) error {
	b, err := a.buckets.Create(r.Context(), user.ID, r.PostFormValue("name"))
	if err == nil {
		http.Redirect(w, r, "/?new="+b.ID, http.StatusSeeOther)
	}
	return err
}

func (a *app) rotate(w http.ResponseWriter, r *http.Request, user signin.User) error {
	b, err := a.buckets.Rotate(r.Context(), user.ID, r.PathValue("id"))
	if err == nil {
		http.Redirect(w, r, "/?new="+b.ID, http.StatusSeeOther)
	}
	return err
}

func (a *app) back(do func(ctx context.Context, userID, id string) error) func(http.ResponseWriter, *http.Request, signin.User) error {
	return func(w http.ResponseWriter, r *http.Request, user signin.User) error {
		err := do(r.Context(), user.ID, r.PathValue("id"))
		if err == nil {
			http.Redirect(w, r, "/", http.StatusSeeOther)
		}
		return err
	}
}

// export streams what the server holds for a bucket as JSON lines: a manifest,
// then each item, still sealed. The token is not in it.
func (a *app) export(w http.ResponseWriter, r *http.Request, user signin.User) error {
	id := r.PathValue("id")
	if _, busy := a.exporting.LoadOrStore(id, true); busy {
		return errors.New("this bucket is being exported already")
	}
	defer a.exporting.Delete(id)
	now, begun := time.Now().UTC(), false
	enc := json.NewEncoder(w)
	err := a.buckets.WriteExport(r.Context(), user.ID, id,
		func(ex Export) error {
			begun = true
			w.Header().Set("Content-Type", "application/x-ndjson")
			w.Header().Set("Content-Disposition", `attachment; filename="`+exportName(ex.Bucket.Name, now)+`"`)
			w.Header().Set("Cache-Control", "no-store")
			return enc.Encode(map[string]any{
				"format": "synckosh-export", "protocol": 1, "bucket": ex.Bucket.Name,
				"created_at": ex.Bucket.CreatedAt.UTC().Format(time.RFC3339), "exported_at": now.Format(time.RFC3339),
				"items": ex.Items, "bytes": ex.Bytes, "newest": ex.Newest,
			})
		},
		func(raw []byte) error {
			_, err := w.Write(append(raw, '\n'))
			return err
		})
	if err != nil && begun {
		log.Printf("export bucket %s: %v", id, err) // the download just ends
		return nil
	}
	return err
}

// exportName keeps the letters, digits, "-" and "_" of a bucket's name.
func exportName(bucket string, at time.Time) string {
	name := strings.Map(func(c rune) rune {
		switch {
		case c >= 'a' && c <= 'z', c >= 'A' && c <= 'Z', c >= '0' && c <= '9', c == '-', c == '_':
			return c
		case c == ' ':
			return '-'
		}
		return -1
	}, bucket)
	if name == "" {
		name = "bucket"
	}
	return name + "-" + at.Format("2006-01-02") + ".synckosh.jsonl"
}

func size(n int64) string {
	switch {
	case n < 1<<10:
		return fmt.Sprintf("%d B", n)
	case n < 1<<20:
		return fmt.Sprintf("%d KB", (n+1<<9)>>10)
	}
	return fmt.Sprintf("%.1f MB", float64(n)/(1<<20))
}

func ago(ms int64) string {
	d := time.Since(time.UnixMilli(ms))
	unit := func(n int, one string) string {
		if n != 1 {
			one += "s"
		}
		return fmt.Sprintf("%d %s ago", n, one)
	}
	switch {
	case d < time.Minute:
		return "just now"
	case d < time.Hour:
		return unit(int(d/time.Minute), "minute")
	case d < 24*time.Hour:
		return unit(int(d/time.Hour), "hour")
	}
	return unit(int(d/(24*time.Hour)), "day")
}

func day(t time.Time) string { return t.Format("2 Jan 2006") }

// short is an id's end: time-ordered ids share their start.
func short(id string) string {
	if len(id) > 14 {
		return "…" + id[len(id)-8:]
	}
	return id
}
