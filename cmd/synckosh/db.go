package main

import (
	"context"
	"database/sql"
	"net/url"
	"os"
	"path/filepath"

	"github.com/debkosh/signin"
	_ "modernc.org/sqlite"
)

var schema = []string{
	// What the server keeps for each bucket: its store id and last sequence
	// number, and the newest version of each item as the device sent it.
	`CREATE TABLE IF NOT EXISTS sync_stores (
		bucket TEXT PRIMARY KEY,
		store_id TEXT NOT NULL DEFAULT '',
		last_seq INTEGER NOT NULL DEFAULT 0
	)`,
	`CREATE TABLE IF NOT EXISTS sync_items (
		bucket TEXT NOT NULL,
		collection TEXT NOT NULL,
		guid TEXT NOT NULL,
		seq INTEGER NOT NULL,
		timestamp INTEGER NOT NULL,
		deleted INTEGER NOT NULL DEFAULT 0,
		deleted_at INTEGER NOT NULL DEFAULT 0,
		item BLOB NOT NULL,
		identity TEXT NOT NULL DEFAULT '',
		PRIMARY KEY (bucket, collection, guid)
	)`,
	`CREATE INDEX IF NOT EXISTS idx_sync_items_seq ON sync_items(bucket, seq)`,
	`CREATE INDEX IF NOT EXISTS idx_sync_items_collection_seq ON sync_items(bucket, collection, seq)`,
	`CREATE INDEX IF NOT EXISTS idx_sync_items_identity ON sync_items(bucket, collection, identity) WHERE identity != '' AND deleted = 0`,
	`CREATE TABLE IF NOT EXISTS sync_buckets (
		id TEXT PRIMARY KEY,
		user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
		name TEXT NOT NULL,
		token TEXT NOT NULL DEFAULT '',
		token_hash TEXT NOT NULL UNIQUE,
		created_at TEXT NOT NULL
	)`,
	`CREATE INDEX IF NOT EXISTS idx_sync_buckets_user_id ON sync_buckets(user_id)`,
}

// openDB opens the database, making it and its tables if they are missing. It
// has one connection, so every write waits its turn.
func openDB(ctx context.Context, path string) (*sql.DB, *signin.Users, error) {
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return nil, nil, err
	}
	abs, err := filepath.Abs(path)
	if err != nil {
		return nil, nil, err
	}
	u := url.URL{Scheme: "file", Path: abs,
		RawQuery: "_pragma=busy_timeout(5000)&_pragma=foreign_keys(1)&_pragma=journal_mode(WAL)&_pragma=synchronous(NORMAL)&_txlock=immediate"}
	db, err := sql.Open("sqlite", u.String())
	if err != nil {
		return nil, nil, err
	}
	db.SetMaxOpenConns(1)
	users := signin.NewUsers(db)
	if err = users.Init(ctx); err == nil {
		for _, q := range schema {
			if _, err = db.ExecContext(ctx, q); err != nil {
				break
			}
		}
	}
	if err != nil {
		db.Close()
		return nil, nil, err
	}
	return db, users, nil
}
