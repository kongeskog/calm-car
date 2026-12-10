package com.kongeskog.car

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.YearMonth

/**
 * A running estimate of what this phone's requests cost at Tesla this calendar month, and a brake that keeps
 * it under [BUDGET]. Prices are Tesla's published ones; requests it does not bill are not counted.
 */
object Usage {
    /** Tesla's monthly credit, in dollars. The app stops before spending more. */
    const val BUDGET = 10.0

    /** Held back for commands, so that looking at the car can never use up the means to lock it. */
    private const val RESERVE = 1.0

    enum class Kind(val price: Double) { READ(0.002), COMMAND(0.001), WAKE(0.02) }

    /** How many requests of each kind this phone has made this month. */
    var counts by mutableStateOf(mapOf<Kind, Int>())
        private set

    /** Dollars spent this month, as far as this phone knows. */
    val spent get() = counts.entries.sumOf { it.key.price * it.value }

    /** True once only the reserve is left: the point from which readings and wakes through Tesla stop. */
    val nearLimit get() = spent >= BUDGET - RESERVE - 1e-9

    private fun month() = YearMonth.now().toString()

    /** Starts the count again when the month has turned. */
    private fun current() {
        if (Store.usageMonth != month()) counts = emptyMap()
    }

    @Synchronized
    fun init() {
        counts = if (Store.usageMonth == month()) Kind.entries.associateWith { Store.usageCount(it.name) }.filterValues { it > 0 } else emptyMap()
        // Version 1.0 kept only a sum. Carry it over as the wakes and readings that would add up to it.
        val old = Store.takeOldUsage()
        if (old > 0 && counts.isEmpty() && Store.usageMonth == month()) {
            val wakes = (old / Kind.WAKE.price + 1e-6).toInt()
            val reads = Math.round((old - wakes * Kind.WAKE.price) / Kind.READ.price).toInt().coerceAtLeast(0)
            repeat(wakes) { record(Kind.WAKE) }
            repeat(reads) { record(Kind.READ) }
        }
    }

    /** Which of Tesla's billed categories a request falls in, or null if it is free. */
    fun kind(path: String): Kind? = when {
        path.contains("/vehicle_data?") || path.endsWith("/vehicle_data") ||
            path.endsWith("/service_data") || path.endsWith("/recent_alerts") -> Kind.READ
        path.endsWith("/signed_command") -> Kind.COMMAND
        path.endsWith("/wake_up") -> Kind.WAKE
        else -> null
    }

    /**
     * True while a command is being carried out. The reserve is for commands, and a command to a sleeping car
     * needs a wake first, so that wake may draw on it too. Looking at the car never may.
     */
    @Volatile var commanding = false

    @Synchronized
    fun allows(kind: Kind): Boolean {
        current()
        val forCommand = kind == Kind.COMMAND || (kind == Kind.WAKE && commanding)
        return spent + kind.price <= if (forCommand) BUDGET else BUDGET - RESERVE
    }

    /** Tesla bills every request it answers, refusals included. */
    @Synchronized
    fun record(kind: Kind) {
        current()
        counts = counts + (kind to (counts[kind] ?: 0) + 1)
        Store.saveUsage(month(), kind.name, counts[kind] ?: 0)
    }

    fun count(kind: Kind) = counts[kind] ?: 0

    fun cost(kind: Kind) = "$%.2f".format(kind.price * count(kind))

    fun text() = "$%.2f of $%.0f".format(spent, BUDGET)
}
