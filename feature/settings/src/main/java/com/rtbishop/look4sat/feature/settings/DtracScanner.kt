/*
 * Look4Sat. Amateur radio satellite tracker and pass predictor.
 * Copyright (C) 2019-2026 Arty Bishop and contributors.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.rtbishop.look4sat.feature.settings

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Finds nearby BLE peripherals. A DTrac radio may advertise under its manufacturer/model name. */
@SuppressLint("MissingPermission")
object DtracScanner {
    suspend fun scan(context: Context, durationMs: Long = 8_000L): List<Pair<String, String>> =
        withContext(Dispatchers.IO) {
            val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val scanner = manager.adapter?.bluetoothLeScanner ?: return@withContext emptyList()
            val found = linkedMapOf<String, Pair<String, String>>()
            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    val device = result.device
                    val advertisedName = result.scanRecord?.deviceName
                    val name = advertisedName ?: try {
                        @Suppress("DEPRECATION")
                        device.name
                    } catch (_: SecurityException) {
                        null
                    }
                    val address = device.address ?: return
                    // Do not filter by name: some DTrac-enabled radios advertise as their
                    // manufacturer/model (for example, Rytera 6900DMR) rather than "DTrac".
                    val displayName = name?.takeIf { it.isNotBlank() }
                        ?: "Unknown BLE device (${address.takeLast(5)})"
                    found[address] = displayName to address
                }

                override fun onBatchScanResults(results: MutableList<ScanResult>) {
                    results.forEach { onScanResult(0, it) }
                }
            }
            try {
                scanner.startScan(callback)
                kotlinx.coroutines.delay(durationMs)
            } catch (_: SecurityException) {
                return@withContext emptyList()
            } finally {
                try { scanner.stopScan(callback) } catch (_: SecurityException) {}
            }
            found.values.sortedWith(
                compareBy<Pair<String, String>> {
                    val n = it.first.lowercase()
                    when {
                        n.contains("rytera") || n.contains("6900") -> 0
                        n.startsWith("dtrac") -> 1
                        else -> 2
                    }
                }.thenBy { it.first.lowercase() }
            )
        }
}
