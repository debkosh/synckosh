// Command synckosh is a synckosh server to run as it is: people sign in, make
// buckets for their devices, and the devices sync at /sync.
package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"flag"
	"fmt"
	"log"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"github.com/debkosh/signin"
)

const usage = `synckosh: a small sync server that can't read what it keeps.

  synckosh serve [--addr 127.0.0.1:8484] [--url https://sync.example.com]
` + signin.UserUsage + `
  backup FILE               copy the database, while the server runs

Everything takes --data DIR (default ~/.synckosh, or $SYNCKOSH_DATA), where the
database and the session key are. Flags come before names.

Sign-in is with local users, and with any OpenID Connect provider named by
OIDC_ISSUER_URL, OIDC_CLIENT_ID and OIDC_CLIENT_SECRET.
Register <url>/auth/callback there.
`

func main() {
	log.SetFlags(log.LstdFlags)
	if err := run(os.Args[1:]); err != nil {
		fmt.Fprintln(os.Stderr, "synckosh:", err)
		os.Exit(1)
	}
}

func run(args []string) error {
	if len(args) == 0 || args[0] == "help" || args[0] == "-h" || args[0] == "--help" {
		fmt.Print(usage)
		return nil
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	fs := flag.NewFlagSet(args[0], flag.ContinueOnError)
	data := fs.String("data", defaultData(), "where the database and the session key are")
	var addr, base *string
	if args[0] == "serve" {
		addr = fs.String("addr", "127.0.0.1:8484", "address to listen on")
		base = fs.String("url", os.Getenv("SYNCKOSH_URL"), "the address people use, default http://<addr>")
	}
	if err := fs.Parse(args[1:]); err != nil {
		return err
	}
	if args[0] != "serve" && args[0] != "user" && args[0] != "backup" {
		return fmt.Errorf("no command %q; see synckosh help", args[0])
	}
	db, users, err := openDB(ctx, filepath.Join(*data, "synckosh.db"))
	if err != nil {
		return err
	}
	defer db.Close()
	switch args[0] {
	case "user":
		return signin.UserCommand(ctx, users, fs.Args(), os.Stdin, os.Stdout)
	case "backup":
		if fs.NArg() != 1 {
			return errors.New("usage: synckosh backup FILE")
		}
		_, err := db.ExecContext(ctx, `VACUUM INTO ?`, fs.Arg(0))
		return err
	}
	if *base == "" {
		*base = "http://" + *addr
	}
	secret, err := sessionKey(*data)
	if err != nil {
		return err
	}
	auth, err := signin.New(signin.Config{Name: "synckosh", Users: users, Secret: secret, SessionTTL: 30 * 24 * time.Hour})
	if err != nil {
		return err
	}
	if cfg, ok, err := signin.OIDCFromEnv(*base); err != nil {
		return err
	} else if ok {
		p, err := signin.NewProvider(ctx, cfg)
		if err != nil {
			return err
		}
		auth.SetProvider(p, signin.DefaultProviderID)
	}
	app := newApp(db, users, auth, *base)
	go app.cleanup(ctx)
	srv := &http.Server{Addr: *addr, Handler: app.handler(), ReadHeaderTimeout: 10 * time.Second}
	done := make(chan error, 1)
	go func() { done <- srv.ListenAndServe() }()
	log.Printf("synckosh is at %s", *base)
	select {
	case err := <-done:
		return err
	case <-ctx.Done():
		end, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		return srv.Shutdown(end)
	}
}

func defaultData() string {
	if d := os.Getenv("SYNCKOSH_DATA"); d != "" {
		return d
	}
	home, err := os.UserHomeDir()
	if err != nil {
		return "synckosh-data"
	}
	return filepath.Join(home, ".synckosh")
}

// sessionKey is the key sessions are sealed with, made on the first run.
func sessionKey(dir string) (string, error) {
	path := filepath.Join(dir, "session.key")
	raw, err := os.ReadFile(path)
	if err == nil {
		return strings.TrimSpace(string(raw)), nil
	}
	if !errors.Is(err, os.ErrNotExist) {
		return "", err
	}
	key := make([]byte, 32)
	_, _ = rand.Read(key) // never fails (crypto/rand)
	out := hex.EncodeToString(key)
	return out, os.WriteFile(path, []byte(out+"\n"), 0o600)
}
