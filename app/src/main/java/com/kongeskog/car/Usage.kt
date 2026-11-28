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

    /** Dollars spent this month, as far as this phone knows. */
    var spent by mutableStateOf(0.0)
        private set

    private fun month() = YearMonth.now().toString()

    fun init() {
        spent = if (Store.usageMonth == month()) Store.usageSpent else 0.0
    }

    /** Which of Tesla's billed categories a request falls in, or null if it is free. */
    fun kind(path: String): Kind? = when {
        path.contains("/vehicle_data?") || path.endsWith("/vehicle_data") -> Kind.READ
        path.endsWith("/signed_command") -> Kind.COMMAND
        path.endsWith("/wake_up") -> Kind.WAKE
        else -> null
    }

    fun allows(kind: Kind): Boolean {
        if (Store.usageMonth != month()) spent = 0.0
        return spent + kind.price <= if (kind == Kind.COMMAND) BUDGET else BUDGET - RESERVE
    }

    /** Tesla bills every request it answers, refusals included. */
    fun record(kind: Kind) {
        if (Store.usageMonth != month()) spent = 0.0
        spent += kind.price
        Store.saveUsage(month(), spent)
    }

    fun text() = "$%.2f of $%.0f".format(spent, BUDGET)
}
