package com.kongeskog.car

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri

const val KALMER_PACKAGE = "com.kongeskog.kalmer"

/** True when Kalmer launcher is installed on this phone. */
fun isKalmerInstalled(context: Context): Boolean = runCatching {
    context.packageManager.getPackageInfo(KALMER_PACKAGE, 0)
    true
}.getOrDefault(false)

/**
 * The car in two facts, for Kalmer launcher to show: how full the battery is and whether it is locked.
 * Answers only Kalmer while "Show on home screen" is on, and never says where the car is.
 * It reads the last stored reading and asks the car nothing.
 */
class SummaryProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor {
        val rows = MatrixCursor(arrayOf("battery", "locked", "at"))
        val context = context ?: return rows
        Store.init(context)
        if (!Store.shareSummary || callingPackage != KALMER_PACKAGE) return rows
        val (reading, at) = Store.reading(Store.vin) ?: return rows
        val car = parseState(reading)
        if (car.battery != null) rows.addRow(arrayOf<Any?>(car.battery, car.locked?.let { if (it) 1 else 0 }, at))
        rows.setNotificationUri(context.contentResolver, URI)
        return rows
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0

    companion object {
        val URI: Uri = Uri.parse("content://com.kongeskog.car.summary/car")

        /** Tells whoever is showing the summary that it has changed. */
        fun changed() = runCatching { Store.app.contentResolver.notifyChange(URI, null) }
    }
}
