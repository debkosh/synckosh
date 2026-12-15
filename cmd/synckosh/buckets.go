package main

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/base32"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"time"

	"github.com/debkosh/signin"
	"github.com/debkosh/synckosh"
	"github.com/debkosh/synckosh/server"
)

// Buckets is the users' buckets: each a synced space for one person's devices,
// reached at /sync with its token. The token is kept readable so its owner can
// set up another device; requests are looked up by its sha256 hex. The items
// are in sync_stores and sync_items under the bucket's id (SyncStore).
type Buckets struct {
	db    *sql.DB
	users *signin.Users
}

const bucketNameMax = 64

// Bucket is one of a user's sync buckets.
type Bucket struct {
	ID     string
	UserID string
	Name   string
	// Token is empty for a bucket made while only the token's hash was kept;
	// its old token still works, and a new token makes one to show.
	Token     string
	CreatedAt time.Time
}

// Create makes a bucket for userID, with a new token.
func (s *Buckets) Create(ctx context.Context, userID, name string) (Bucket, error) {
	name = strings.TrimSpace(name)
	if name == "" {
		return Bucket{}, errors.New("name is required")
	}
	if len(name) > bucketNameMax {
		return Bucket{}, fmt.Errorf("name is longer than %d characters", bucketNameMax)
	}
	user, err := s.users.UserByID(ctx, userID)
	if err != nil {
		return Bucket{}, err
	}
	if user.Disabled {
		return Bucket{}, errors.New("a disabled user cannot make buckets")
	}
	raw, err := newToken()
	if err != nil {
		return Bucket{}, err
	}
	at := time.Now().UTC()
	now := at.Format(time.RFC3339Nano)
	b := Bucket{ID: newID("syn"), UserID: userID, Name: name, Token: raw, CreatedAt: at}
	_, err = s.db.ExecContext(ctx, `
		INSERT INTO sync_buckets(id, user_id, name, token, token_hash, created_at) VALUES (?, ?, ?, ?, ?, ?)`,
		b.ID, b.UserID, b.Name, raw, tokenHash(raw), now)
	if err != nil {
		return Bucket{}, err
	}
	return b, nil
}

// List returns the user's buckets, oldest first.
func (s *Buckets) List(ctx context.Context, userID string) ([]Bucket, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT id, user_id, name, token, created_at FROM sync_buckets
		 WHERE user_id = ? ORDER BY created_at, id`, userID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Bucket
	for rows.Next() {
		b, err := scanBucket(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, b)
	}
	return out, rows.Err()
}

// ByToken resolves a token to its bucket. An unknown or replaced
// token, or one whose owner is disabled, is signin.ErrNotFound.
func (s *Buckets) ByToken(ctx context.Context, rawToken string) (Bucket, error) {
	row := s.db.QueryRowContext(ctx, `
		SELECT b.id, b.user_id, b.name, b.token, b.created_at FROM sync_buckets b
		  JOIN users u ON u.id = b.user_id
		 WHERE b.token_hash = ? AND u.disabled = 0`, tokenHash(rawToken))
	b, err := scanBucket(row)
	if errors.Is(err, sql.ErrNoRows) {
		return Bucket{}, signin.ErrNotFound
	}
	return b, err
}

// Rotate gives one of the user's buckets a new token. The old
// token stops working at once; the items stay.
func (s *Buckets) Rotate(ctx context.Context, userID, id string) (Bucket, error) {
	raw, err := newToken()
	if err != nil {
		return Bucket{}, err
	}
	res, err := s.db.ExecContext(ctx, `UPDATE sync_buckets SET token = ?, token_hash = ? WHERE id = ? AND user_id = ?`,
		raw, tokenHash(raw), id, userID)
	if err != nil {
		return Bucket{}, err
	}
	if err := oneRow(res); err != nil {
		return Bucket{}, err
	}
	return scanBucket(s.db.QueryRowContext(ctx, `SELECT id, user_id, name, token, created_at FROM sync_buckets WHERE id = ?`, id))
}

// Delete removes one of the user's buckets and everything synced
// to it.
func (s *Buckets) Delete(ctx context.Context, userID, id string) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	res, err := tx.ExecContext(ctx, `DELETE FROM sync_buckets WHERE id = ? AND user_id = ?`, id, userID)
	if err != nil {
		return err
	}
	if err := oneRow(res); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM sync_items WHERE bucket = ?`, id); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM sync_stores WHERE bucket = ?`, id); err != nil {
		return err
	}
	return tx.Commit()
}

// Reset makes the server forget one of the user's buckets' items
// and gives the bucket a new store id, as synckosh's server.ResetStore does,
// in one transaction. The sealed copies of its key go too, so every device
// still in the bucket stops on its next sync and is set up again, with a new
// key. The bucket and its token stay.
func (s *Buckets) Reset(ctx context.Context, userID, id string) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var one int
	err = tx.QueryRowContext(ctx, `SELECT 1 FROM sync_buckets WHERE id = ? AND user_id = ?`, id, userID).Scan(&one)
	if errors.Is(err, sql.ErrNoRows) {
		return signin.ErrNotFound
	}
	if err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM sync_items WHERE bucket = ?`, id); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, `
		INSERT INTO sync_stores(bucket, store_id, last_seq) VALUES (?, ?, 0)
		ON CONFLICT(bucket) DO UPDATE SET store_id = excluded.store_id`, id, server.NewStoreID()); err != nil {
		return err
	}
	return tx.Commit()
}

func tokenHash(rawToken string) string {
	sum := sha256.Sum256([]byte(rawToken))
	return hex.EncodeToString(sum[:])
}

func scanBucket(row interface{ Scan(...any) error }) (Bucket, error) {
	var b Bucket
	var created string
	if err := row.Scan(&b.ID, &b.UserID, &b.Name, &b.Token, &created); err != nil {
		return Bucket{}, err
	}
	var err error
	b.CreatedAt, err = time.Parse(time.RFC3339Nano, created)
	return b, err
}

// Stats is what the server holds for one bucket, read only from what
// it can see: live items per collection, the bytes it keeps, and the newest
// item's timestamp, in milliseconds as the device sent it.
type Stats struct {
	Collections []CollectionCount
	Bytes       int64
	Newest      int64
	// Keys are the sealed copies of the bucket's data key, oldest first, as
	// their public parts say; the sealed key itself is never read.
	Keys []KeyCopy
}

// KeyCopy is one sealed copy of a bucket's data key: its item's guid,
// the app's label, the data key's id, whether a backup code opens it, and when
// it was made (zero when it doesn't say).
type KeyCopy struct {
	ID         string
	Label      string
	KeyID      string
	BackupCode bool
	Created    time.Time
}

// CollectionCount is one collection's live (not deleted) items.
type CollectionCount struct {
	Name  string
	Items int
}

// StatsFor returns the stats of each of the user's buckets that holds
// items, by bucket id. Collections are by name; synckosh's own `_synckosh`
// counts toward the bytes but not the collections, and a collection with only
// deletes is left out.
func (s *Buckets) StatsFor(ctx context.Context, userID string) (map[string]Stats, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT i.bucket, i.collection, SUM(1 - i.deleted), SUM(LENGTH(i.item)), MAX(i.timestamp)
		  FROM sync_items i JOIN sync_buckets b ON b.id = i.bucket
		 WHERE b.user_id = ?
		 GROUP BY i.bucket, i.collection
		 ORDER BY i.bucket, i.collection`, userID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := map[string]Stats{}
	for rows.Next() {
		var bucket, collection string
		var items int
		var bytes, newest int64
		if err := rows.Scan(&bucket, &collection, &items, &bytes, &newest); err != nil {
			return nil, err
		}
		st := out[bucket]
		st.Bytes += bytes
		st.Newest = max(st.Newest, newest)
		if items > 0 && collection != synckosh.LibraryCollection {
			st.Collections = append(st.Collections, CollectionCount{Name: collection, Items: items})
		}
		out[bucket] = st
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	return out, s.addKeyCopies(ctx, userID, out)
}

// addKeyCopies adds each bucket's live sealed key copies to its stats.
func (s *Buckets) addKeyCopies(ctx context.Context, userID string, out map[string]Stats) error {
	rows, err := s.db.QueryContext(ctx, `
		SELECT i.bucket, i.item FROM sync_items i JOIN sync_buckets b ON b.id = i.bucket
		 WHERE b.user_id = ? AND i.collection = ? AND i.deleted = 0
		 ORDER BY i.bucket, i.seq`, userID, synckosh.LibraryCollection)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var bucket string
		var raw []byte
		if err := rows.Scan(&bucket, &raw); err != nil {
			return err
		}
		var it synckosh.Item
		if json.Unmarshal(raw, &it) != nil || it.Datatype != synckosh.SealedKeyDatatype {
			continue
		}
		c, err := synckosh.ReadCopy(it)
		if err != nil {
			continue
		}
		st := out[bucket]
		st.Keys = append(st.Keys, KeyCopy{ID: it.GUID, Label: c.Label, KeyID: c.KeyID, BackupCode: c.BackupCode, Created: c.Created})
		out[bucket] = st
	}
	return rows.Err()
}

// Export is what an export's manifest says of a bucket: every item
// the server holds, deletes and synckosh's own among them, their bytes, and
// the newest item's timestamp in milliseconds.
type Export struct {
	Bucket Bucket
	Items  int
	Bytes  int64
	Newest int64
}

// exportPage is how many items an export reads per query. Each page is its
// own query, so a slow download never holds the database between pages.
const exportPage = 500

// WriteExport hands fn the user's bucket and what it holds, then each item
// as the server keeps it, sealed, in sequence order, a page at a time. Another
// user's or a missing bucket is signin.ErrNotFound.
func (s *Buckets) WriteExport(ctx context.Context, userID, id string, head func(Export) error, item func([]byte) error) error {
	row := s.db.QueryRowContext(ctx, `
		SELECT id, user_id, name, '', created_at FROM sync_buckets WHERE id = ? AND user_id = ?`, id, userID)
	b, err := scanBucket(row)
	if errors.Is(err, sql.ErrNoRows) {
		return signin.ErrNotFound
	}
	if err != nil {
		return err
	}
	ex := Export{Bucket: b}
	err = s.db.QueryRowContext(ctx, `
		SELECT COUNT(*), COALESCE(SUM(LENGTH(item)), 0), COALESCE(MAX(timestamp), 0) FROM sync_items WHERE bucket = ?`,
		id).Scan(&ex.Items, &ex.Bytes, &ex.Newest)
	if err != nil {
		return err
	}
	if err := head(ex); err != nil {
		return err
	}
	var after int64 = -1
	for {
		page, last, err := s.exportPage(ctx, id, after)
		if err != nil {
			return err
		}
		for _, raw := range page {
			if err := item(raw); err != nil {
				return err
			}
		}
		if len(page) < exportPage {
			return nil
		}
		after = last
	}
}

func (s *Buckets) exportPage(ctx context.Context, bucket string, after int64) ([][]byte, int64, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT seq, item FROM sync_items WHERE bucket = ? AND seq > ? ORDER BY seq LIMIT ?`,
		bucket, after, exportPage)
	if err != nil {
		return nil, 0, err
	}
	defer rows.Close()
	var page [][]byte
	var last int64
	for rows.Next() {
		var raw []byte
		if err := rows.Scan(&last, &raw); err != nil {
			return nil, 0, err
		}
		page = append(page, raw)
	}
	return page, last, rows.Err()
}

func oneRow(res sql.Result) error {
	n, err := res.RowsAffected()
	if err == nil && n == 0 {
		return signin.ErrNotFound
	}
	return err
}

const base32Lower = "abcdefghijklmnopqrstuvwxyz234567"

// newToken is 160 random bits, 32 characters.
func newToken() (string, error) {
	raw := make([]byte, 20)
	if _, err := rand.Read(raw); err != nil {
		return "", err
	}
	return base32.NewEncoding(base32Lower).WithPadding(base32.NoPadding).EncodeToString(raw), nil
}

func newID(prefix string) string {
	raw := make([]byte, 10)
	_, _ = rand.Read(raw) // never fails (crypto/rand)
	return prefix + "_" + base32.NewEncoding(base32Lower).WithPadding(base32.NoPadding).EncodeToString(raw)
}
