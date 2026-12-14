# synckosh for Kotlin

The device side of [synckosh](../README.md) for Android and the JVM: a port of the TypeScript
client in [js/](../js), with the same API, the same wire, sealing and sync rules, checked by the
shared test vectors and against a real Go server and a Go device.

It has no dependencies. XChaCha20-Poly1305, BLAKE2b and Argon2id are written out in plain Kotlin,
since Android ships none of them, and HTTP is `HttpURLConnection`.

```kotlin
// settings.gradle.kts: repositories { maven("https://jitpack.io") }
implementation("com.github.debkosh.synckosh:synckosh:VERSION")          // plain JVM; VERSION is a tag or a commit
implementation("com.github.debkosh.synckosh:synckosh-android:VERSION")  // SqliteLocal and KeystoreKey; brings the core
```

```kotlin
val local = SqliteLocal(context)                  // its own database file
val keys = KeystoreKey(context)                   // the data key, sealed by the Android Keystore

// Before sync is on: no server, no key. Items stay on the device.
var r = Replica.open(Config(local))
r.put(Item("bookmarks", "bookmark", newGUID(), public = """{"order":"V"}""", private = """{"title":"Go","url":"https://go.dev/"}"""))

// Turning sync on, off the main thread: create or join runs Argon2id over 64 MiB.
val client = Client("https://sync.example.com", token)
val key = keys.load() ?: when (look(client)) {
    BucketState.NEW -> create(client, passphrase, "Main passphrase")
    BucketState.KEYED -> join(client, passphrase)
    BucketState.PLAIN -> null                     // a bucket synced without a key
}?.also(keys::save)
r = Replica.open(Config(local, client, key))
val changed = r.sync()                            // the collections to show again
val bookmarks = r.items("bookmarks")
```

Every call blocks: make them off the main thread, from an executor or a coroutine of the app's.
A replica's calls run one at a time, from any thread. An item's `public` and `private` parts are
JSON text, which the app reads with whatever it likes; the library keeps them compact. `sync`
throws `RefusedException` or `RejectedException` for what didn't sync, with the rest synced and
`changed` set. Without a client, `sync` throws `NoServerException`, and items written before are
pushed by the first sync once there is one.

A person only ever sees a passphrase or a backup code, never the key: `passphrases()`,
`addBackupCode(label)`, `checkPassphrase`, `setPassphrase` and `removePassphrase(guid)` work as in
the [TypeScript client](../js/README.md). `KeystoreKey.load` is null when the Keystore lost the key
that sealed the data key, as after a restore onto another phone: the device joins again.

On the JVM, `MemoryLocal` keeps the device's copy in memory; for one that lasts, implement `Local`
(seven methods). `Item.toJson()` and `itemFromJson` write and read an item as one line of JSON.

## Tests

```sh
./gradlew :core:test                    # vectors, the API, and sync through the Go server (needs go)
./gradlew :android:connectedAndroidTest -Pandroid.testInstrumentationRunnerArguments.url=http://10.0.2.2:PORT
```

The Android tests run on a device or emulator; with `url`, the address of `go run ../js/test/server`
as the device reaches it, they sync through it too.
