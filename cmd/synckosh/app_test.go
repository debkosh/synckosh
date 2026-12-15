package main

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"regexp"
	"strings"
	"testing"

	"github.com/debkosh/signin"
	"github.com/debkosh/synckosh"
	"github.com/debkosh/synckosh/bolt"
	"github.com/debkosh/synckosh/client"
	"github.com/debkosh/synckosh/server"
	"github.com/debkosh/synckosh/server/storetest"
)

func TestStoreContract(t *testing.T) {
	storetest.Run(t, func(t *testing.T) server.Store {
		db, _, err := openDB(context.Background(), filepath.Join(t.TempDir(), "s.db"))
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { db.Close() })
		return &SyncStore{db: db}
	})
}

type site struct {
	t     *testing.T
	url   string
	users *signin.Users
}

func newSite(t *testing.T) *site {
	t.Helper()
	db, users, err := openDB(context.Background(), filepath.Join(t.TempDir(), "s.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	auth, err := signin.New(signin.Config{Name: "synckosh", Users: users, Secret: "s", Log: t.Logf})
	if err != nil {
		t.Fatal(err)
	}
	ts := httptest.NewUnstartedServer(nil)
	base := "http://" + ts.Listener.Addr().String()
	ts.Config.Handler = newApp(db, users, auth, base).handler()
	ts.Start()
	t.Cleanup(ts.Close)
	return &site{t: t, url: base, users: users}
}

// person is a browser signed in as a user made on the command line.
func (s *site) person(name string) *http.Client {
	s.t.Helper()
	if err := signin.UserCommand(context.Background(), s.users, []string{"add", name}, strings.NewReader("long enough\n"), io.Discard); err != nil {
		s.t.Fatal(err)
	}
	jar, _ := cookiejar.New(nil)
	c := &http.Client{Jar: jar}
	if page := s.post(c, "/auth/local", url.Values{"username": {name}, "password": {"long enough"}}); !strings.Contains(page, "Your buckets") {
		s.t.Fatalf("%s did not sign in:\n%s", name, page)
	}
	return c
}

func (s *site) post(c *http.Client, path string, form url.Values) string {
	s.t.Helper()
	res, err := c.PostForm(s.url+path, form)
	if err != nil {
		s.t.Fatal(err)
	}
	defer res.Body.Close()
	b, _ := io.ReadAll(res.Body)
	return string(b)
}

var (
	addressRE = regexp.MustCompile(`data-secret="(http[^"]+/sync/[a-z2-7]{32})"`)
	idRE      = regexp.MustCompile(`/buckets/(syn_[a-z2-7]+)/delete`)
)

func device(t *testing.T, address string, make bool) *client.Replica {
	t.Helper()
	c := &client.Client{URL: address}
	open := client.Join
	var key *synckosh.DataKey
	var err error
	if make {
		key, err = client.Create(context.Background(), c, "a long enough passphrase", "Main")
	} else {
		key, err = open(context.Background(), c, "a long enough passphrase")
	}
	if err != nil {
		t.Fatal(err)
	}
	local, err := bolt.OpenLocal(filepath.Join(t.TempDir(), "d.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { local.Close() })
	r, err := client.Open(client.Config{Client: c, Local: local, Key: key})
	if err != nil {
		t.Fatal(err)
	}
	return r
}

func TestTwoDevicesSyncThroughABucketMadeOnThePage(t *testing.T) {
	ctx := context.Background()
	s := newSite(t)
	asha := s.person("asha")
	page := s.post(asha, "/buckets", url.Values{"name": {"Browser"}})
	m := addressRE.FindStringSubmatch(page)
	if m == nil || !strings.Contains(page, `class="fresh"`) {
		t.Fatalf("no new bucket on the page:\n%s", page)
	}
	address, id := m[1], idRE.FindStringSubmatch(page)[1]

	mac := device(t, address, true)
	if _, err := mac.Put(synckosh.Item{Collection: "bookmarks", Datatype: "bookmark", GUID: synckosh.NewGUID(),
		Private: json.RawMessage(`{"url":"https://go.dev/"}`)}); err != nil {
		t.Fatal(err)
	}
	if err := mac.Sync(ctx); err != nil {
		t.Fatal(err)
	}
	phone := device(t, address, false)
	if err := phone.Sync(ctx); err != nil {
		t.Fatal(err)
	}
	if got, err := phone.Items("bookmarks"); err != nil || len(got) != 1 || !strings.Contains(string(got[0].Private), "go.dev") {
		t.Fatalf("phone has %+v %v", got, err)
	}

	if out := s.post(asha, "/buckets/"+id+"/export", nil); !strings.Contains(out, `"synckosh-export"`) || strings.Contains(out, "go.dev") {
		t.Fatalf("export should hold sealed items only:\n%s", out)
	}

	// Someone else can do nothing to it.
	ben := s.person("ben")
	for _, do := range []string{"token", "reset", "delete", "export"} {
		if out := s.post(ben, "/buckets/"+id+"/"+do, nil); !strings.Contains(out, "404") {
			t.Fatalf("another user's %s: %s", do, out)
		}
	}
	if err := mac.Sync(ctx); err != nil {
		t.Fatalf("after another user's tries: %v", err)
	}

	page = s.post(asha, "/buckets/"+id+"/token", nil)
	if next := addressRE.FindStringSubmatch(page); next == nil || next[1] == address {
		t.Fatal("no new address")
	}
	if err := mac.Sync(ctx); err == nil {
		t.Fatal("the old address still works")
	}
}

func TestFormsFromAnotherSiteAreRefused(t *testing.T) {
	s := newSite(t)
	asha := s.person("asha")
	req, _ := http.NewRequest("POST", s.url+"/buckets", strings.NewReader("name=x"))
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.Header.Set("Origin", "https://evil.example")
	res, err := asha.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	if res.StatusCode != http.StatusForbidden {
		t.Fatalf("status %d", res.StatusCode)
	}
}
