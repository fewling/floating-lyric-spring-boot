package com.floating.lyrics.core.supporters

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals

/** Time boundary only; every instant/millis access, including a zone view, shares the same guard. */
internal class AfdianIngressTestClock(private val fixed: Instant) : Clock() {
    private val samples = AtomicInteger()
    private val forbidden = AtomicBoolean()
    private val forbiddenSamples = AtomicInteger()

    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun instant(): Instant = sample()
    override fun millis(): Long = sample().toEpochMilli()
    override fun withZone(zone: ZoneId): Clock {
        if (zone == ZoneOffset.UTC) return this
        val guarded = this
        return object : Clock() {
            override fun getZone(): ZoneId = zone
            override fun instant(): Instant = guarded.instant()
            override fun millis(): Long = guarded.millis()
            override fun withZone(zone: ZoneId): Clock = guarded.withZone(zone)
        }
    }

    private fun sample(): Instant {
        samples.incrementAndGet()
        if (forbidden.get()) {
            forbiddenSamples.incrementAndGet()
            error("The durable RECEIVED replay must not resample its Clock.")
        }
        return fixed
    }

    fun forbidSamples() {
        check(samples.get() == 1 && forbidden.compareAndSet(false, true)) { "Expected one first-admission clock sample before replay." }
    }

    fun assertNoResample() {
        assertEquals(1, samples.get(), "Exact receipt replay must not sample time again.")
        assertEquals(0, forbiddenSamples.get(), "Even a caught failed clock resample is forbidden.")
    }

    fun observation(): Map<String, Any> = mapOf("sampleAttempts" to samples.get(), "samplesForbidden" to forbidden.get(),
        "forbiddenSampleAttempts" to forbiddenSamples.get())
}
