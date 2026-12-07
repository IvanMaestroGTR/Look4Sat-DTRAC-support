/*
 * Look4Sat. Amateur radio satellite tracker and pass predictor.
 * Copyright (C) 2019-2026 Arty Bishop and contributors.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.rtbishop.look4sat.core.data.framework

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.toList

/** Finds DTrac BLE peripherals by the protocol-mandated advertised name prefix. */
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
                    val name = if (Build.VERSION.SDK_INT >= 31) {
                        result.scanRecord?.deviceName ?: device.name
                    } else {
                        @Suppress("DEPRECATION")
                        result.scanRecord?.deviceName ?: device.name
                    } ?: return
                    if (name.startsWith("DTrac")) {
                        val address = device.address ?: return
                        found[address] = name to address
                    }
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
            found.values.toList()
        }
}
