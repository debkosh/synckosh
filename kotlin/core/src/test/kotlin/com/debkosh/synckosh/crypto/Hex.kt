package com.debkosh.synckosh.crypto

internal fun toHex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

internal fun unhex(s: String): ByteArray = ByteArray(s.length / 2) { i -> s.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
