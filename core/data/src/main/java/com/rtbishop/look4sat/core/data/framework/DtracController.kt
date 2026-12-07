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
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothManager
import android.content.Context
import android.util.Log
import com.rtbishop.look4sat.core.domain.repository.IRadioController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * Single-radio BLE controller for DTrac Open Protocol v1.0.8.
 *
 * DTrac carries RX and TX frequency/mode in the same command. PTT is not part of
 * the published protocol, so the PTT methods intentionally report unsupported.
 */
@SuppressLint("MissingPermission")
class DtracController(
    private val context: Context,
    private val bluetoothManager: BluetoothManager,
    private val deviceAddress: String
) : IRadioController {

    private val tag = "DTrac"
    private val serviceId = UUID.fromString(DtracProtocol.SERVICE_UUID)
    private val notifyId = UUID.fromString(DtracProtocol.NOTIFY_UUID)
    private val writeId = UUID.fromString(DtracProtocol.WRITE_UUID)
    private val cccdId = UUID.fromString(DtracProtocol.CCCD_UUID)
    private val ioMutex = Mutex()
    private val incoming = Channel<DtracProtocol.Frame>(Channel.UNLIMITED)
    private var gatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var notifyCharacteristic: BluetoothGattCharacteristic? = null
    private var writeResult: CompletableDeferred<Boolean>? = null
    private var ready = CompletableDeferred<Boolean>()
    private var latestFrequencies: Pair<Long, Long>? = null
    private var latestModes: Pair<String, String>? = null
    private var txToneValue = 0

    override var isConnected: Boolean = false
        private set

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                ready.complete(false)
                isConnected = false
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                isConnected = false
                ready.complete(false)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                ready.complete(false)
                return
            }
            val service = g.getService(serviceId)
            writeCharacteristic = service?.getCharacteristic(writeId)
            notifyCharacteristic = service?.getCharacteristic(notifyId)
            val notify = notifyCharacteristic
            if (writeCharacteristic == null || notify == null) {
                ready.complete(false)
                return
            }
            g.setCharacteristicNotification(notify, true)
            val descriptor = notify.getDescriptor(cccdId)
            if (descriptor == null) {
                ready.complete(false)
                return
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(descriptor)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid == cccdId) {
                isConnected = status == BluetoothGatt.GATT_SUCCESS
                ready.complete(isConnected)
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            writeResult?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        @Deprecated("Deprecated on Android 13; retained for API 24 compatibility")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid == notifyId) consumeNotification(characteristic.value ?: return)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == notifyId) consumeNotification(value)
        }
    }

    override suspend fun connect(): Boolean = withContext(Dispatchers.IO) {
        if (isConnected) return@withContext true
        if (deviceAddress.isBlank()) return@withContext false
        try {
            ready = CompletableDeferred()
            val device: BluetoothDevice = bluetoothManager.adapter.getRemoteDevice(deviceAddress)
            gatt = if (android.os.Build.VERSION.SDK_INT >= 23) {
                device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(context, false, callback)
            }
            val connected = withTimeoutOrNull(12_000) { ready.await() } == true
            if (!connected) {
                disconnect()
                return@withContext false
            }
            // Open Protocol startup handshake. The radio's status notification is asynchronous.
            writeFrame(DtracProtocol.readStatus())
            true
        } catch (e: Exception) {
            Log.e(tag, "BLE connect failed: ${e.message}")
            disconnect()
            false
        }
    }

    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        isConnected = false
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (e: Exception) {
            Log.w(tag, "BLE disconnect: ${e.message}")
        } finally {
            gatt = null
            writeCharacteristic = null
            notifyCharacteristic = null
            incoming.trySend(DtracProtocol.Frame(-1, byteArrayOf()))
        }
    }

    override suspend fun setFrequency(frequencyHz: Long): Boolean = false
    override suspend fun setMode(mode: String): Boolean = false

    override suspend fun setRxTxFrequencies(rxHz: Long, txHz: Long): Boolean =
        ioMutex.withLock { writeFrame(DtracProtocol.setFrequencies(rxHz, txHz)) }

    override suspend fun setRxTxModes(rxMode: String, txMode: String): Boolean {
        val frame = DtracProtocol.setModes(rxMode, txMode)
        if (frame.isEmpty()) return false
        return ioMutex.withLock { writeFrame(frame) }
    }

    override suspend fun readRxTxFrequencies(): Pair<Long, Long>? = ioMutex.withLock {
        if (!writeFrame(DtracProtocol.readFrequencies())) return@withLock null
        repeat(3) {
            val frame = withTimeoutOrNull(1_500) { incoming.receive() } ?: return@withLock null
            DtracProtocol.parseFrequencies(frame)?.let {
                latestFrequencies = it
                return@withLock it
            }
        }
        latestFrequencies
    }

    suspend fun readRxTxModes(): Pair<String, String>? = ioMutex.withLock {
        if (!writeFrame(DtracProtocol.readModes())) return@withLock null
        repeat(3) {
            val frame = withTimeoutOrNull(1_500) { incoming.receive() } ?: return@withLock null
            DtracProtocol.parseModes(frame)?.let {
                latestModes = it
                return@withLock it
            }
        }
        latestModes
    }

    override suspend fun setCtcssMode(enabled: Boolean): Boolean = ioMutex.withLock {
        if (!enabled) txToneValue = 0
        writeFrame(DtracProtocol.setTone(0x00, 0, 0x00, if (enabled) txToneValue else 0))
    }

    override suspend fun setCtcssTone(toneHz: Double): Boolean = ioMutex.withLock {
        val value = (toneHz * 10.0).toInt()
        if (value !in 1..0xFFFF) return@withLock false
        txToneValue = value
        writeFrame(DtracProtocol.setTone(0x00, 0, 0x00, txToneValue))
    }
    override suspend fun readWorkingFrequency(): Long? = readRxTxFrequencies()?.first
    override suspend fun readTxVfoFrequency(): Long? = readRxTxFrequencies()?.second

    override suspend fun readFrequencyAndMode(): Pair<Long, String>? {
        val frequencies = readRxTxFrequencies() ?: return null
        val modes = readRxTxModes()
        return frequencies.first to (modes?.first ?: "UNKNOWN")
    }
    override suspend fun pttOn(): Boolean = false
    override suspend fun pttOff(): Boolean = false

    private suspend fun writeFrame(bytes: ByteArray): Boolean {
        if (!isConnected) return false
        val characteristic = writeCharacteristic ?: return false
        val g = gatt ?: return false
        val result = CompletableDeferred<Boolean>()
        writeResult = result
        return try {
            val started = if (android.os.Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(
                    characteristic,
                    bytes,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                ) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                characteristic.value = bytes
                @Suppress("DEPRECATION")
                g.writeCharacteristic(characteristic)
            }
            if (!started) false else withTimeoutOrNull(3_000) { result.await() } == true
        } catch (e: Exception) {
            Log.e(tag, "BLE write failed: ${e.message}")
            false
        } finally {
            writeResult = null
        }
    }

    private fun consumeNotification(bytes: ByteArray) {
        // Notifications may contain a complete protocol frame or a fragment. The v1.0.8
        // payloads used by this controller fit in one ATT notification.
        DtracProtocol.parseFrame(bytes)?.let { frame ->
            when (frame.command) {
                DtracProtocol.CMD_FREQUENCY -> DtracProtocol.parseFrequencies(frame)?.let { latestFrequencies = it }
                DtracProtocol.CMD_MODE -> DtracProtocol.parseModes(frame)?.let { latestModes = it }
            }
            incoming.trySend(frame)
        }
    }
}
