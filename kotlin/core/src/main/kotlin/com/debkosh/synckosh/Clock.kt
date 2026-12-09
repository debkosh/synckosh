package com.debkosh.synckosh

/**
 * Clock makes timestamps, in milliseconds, that are always after every one this device has
 * made or read, so an edit made after seeing another always wins over it, whatever the wall
 * clock says. It is not safe for use from several threads; the replica guards its own.
 */
public class Clock(private val wall: () -> Long = System::currentTimeMillis) {
    private var last = 0L

    /**
     * now returns a timestamp after every one this clock has made or observed: the wall clock, or
     * one millisecond past the newest it has seen when the wall clock is behind it.
     */
    public fun now(): Long {
        last = maxOf(wall(), last + 1)
        return last
    }

    /**
     * observe moves the clock up to a timestamp read from another device, unless that timestamp
     * is more than MAX_AHEAD ahead of this device's clock.
     */
    public fun observe(t: Long) {
        if (t <= wall() + MAX_AHEAD) last = maxOf(last, t)
    }

    /**
     * reset moves the clock back to the server's time t, when the server refused a timestamp as
     * too far ahead. Once this device's wall clock is right, its next timestamps are accepted.
     */
    public fun reset(t: Long) {
        last = minOf(last, t)
    }

    /** last returns the newest timestamp this clock has made or observed, for the device to keep. */
    public fun last(): Long = last

    public companion object {
        /**
         * How far ahead of this device's clock, in milliseconds, a timestamp it reads may be and
         * still move its clock forward: an hour. The server refuses items that far ahead.
         */
        public const val MAX_AHEAD: Long = 60 * 60 * 1000
    }
}
