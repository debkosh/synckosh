// Command device is a Go synckosh device for the js and Kotlin tests, to check each of those
// clients against the Go one.
//
//	device sync URL TOKEN PASS  joins the bucket with the passphrase, puts the items it reads
//	                            ([{guid, collection, datatype, public, private}]), syncs, and
//	                            writes the live items of their collection
package main

import (
	"context"
	"encoding/json"
	"log"
	"os"
	"path/filepath"

	"github.com/debkosh/synckosh"
	"github.com/debkosh/synckosh/bolt"
	"github.com/debkosh/synckosh/client"
)

func main() {
	log.SetFlags(0)
	enc := json.NewEncoder(os.Stdout)
	switch os.Args[1] {
	case "sync":
		ctx := context.Background()
		c := &client.Client{URL: os.Args[2], Token: os.Args[3]}
		key, err := client.Join(ctx, c, os.Args[4])
		if err != nil {
			log.Fatal(err)
		}
		dir, err := os.MkdirTemp("", "synckosh-js-device")
		if err != nil {
			log.Fatal(err)
		}
		defer os.RemoveAll(dir)
		local, err := bolt.OpenLocal(filepath.Join(dir, "sync.db"))
		if err != nil {
			log.Fatal(err)
		}
		r, err := client.Open(client.Config{Client: c, Local: local, Key: key})
		if err != nil {
			log.Fatal(err)
		}
		var puts []synckosh.Item
		if err := json.NewDecoder(os.Stdin).Decode(&puts); err != nil {
			log.Fatal(err)
		}
		if err := r.Sync(ctx); err != nil {
			log.Fatal(err)
		}
		if _, err := r.Put(puts...); err != nil {
			log.Fatal(err)
		}
		if err := r.Sync(ctx); err != nil {
			log.Fatal(err)
		}
		items, err := r.Items(puts[0].Collection)
		if err != nil {
			log.Fatal(err)
		}
		enc.Encode(items)
	default:
		log.Fatalf("device: %s?", os.Args[1])
	}
}
