package com.debkosh.synckosh

private val guidLock = Any()
private var lastMs = 0L
private var count = 0

/**
 * newGUID returns a new item's guid: a UUIDv7 (RFC 9562), which sorts by when it was made.
 * Guids made in the same millisecond still sort in the order they were made: the 12 bits after
 * the time count up, as RFC 9562 section 6.2 method 1 allows.
 */
public fun newGUID(): String {
    var ms = System.currentTimeMillis()
    val n: Int
    synchronized(guidLock) {
        if (ms <= lastMs) {
            count++
            if (count > 0xfff) {
                lastMs++
                count = 0
            }
            ms = lastMs
        } else {
            lastMs = ms
            count = 0
        }
        n = count
    }
    val u = ByteArray(16)
    randomBytes(10).copyInto(u, 6)
    var t = ms
    for (i in 5 downTo 0) {
        u[i] = (t and 0xff).toByte()
        t = t shr 8
    }
    u[6] = (0x70 or (n shr 8)).toByte() // version 7
    u[7] = (n and 0xff).toByte()
    u[8] = (0x80 or (u[8].toInt() and 0x3f)).toByte() // variant 10
    val h = hex(u)
    return "${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20)}"
}
