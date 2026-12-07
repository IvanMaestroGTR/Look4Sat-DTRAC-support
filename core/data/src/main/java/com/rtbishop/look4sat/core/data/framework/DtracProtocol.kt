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

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** DTrac Open Protocol v1.0.8 framing and payload helpers. */
internal object DtracProtocol {
    const val SERVICE_UUID = "0000fff0-0000-1000-8000-00805f9b34fb"
    const val NOTIFY_UUID = "0000fff1-0000-1000-8000-00805f9b34fb"
    const val WRITE_UUID = "0000fff2-0000-1000-8000-00805f9b34fb"
    const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"

    const val CMD_STATUS = 0x00
    const val CMD_FREQUENCY = 0x01
    const val CMD_MODE = 0x02
    const val CMD_TONE = 0x03

    fun frame(command: Int, vararg data: Int): ByteArray =
        byteArrayOf(0xFD.toByte(), 0xFD.toByte(), command.toByte()) +
            data.map { it.toByte() }.toByteArray() +
            byteArrayOf(0xFC.toByte(), 0xFC.toByte())

    fun readStatus() = frame(CMD_STATUS, 0x00)
    fun readFrequencies() = frame(CMD_FREQUENCY)
    fun readModes() = frame(CMD_MODE)

    fun setFrequencies(rxHz: Long, txHz: Long): ByteArray {
        require(rxHz in 0..0xFFFF_FFFFL && txHz in 0..0xFFFF_FFFFL)
        return frame(CMD_FREQUENCY, *u32(rxHz), *u32(txHz))
    }

    fun setModes(rxMode: String, txMode: String): ByteArray {
        val rx = modeCode(rxMode) ?: return byteArrayOf()
        val tx = modeCode(txMode) ?: return byteArrayOf()
        return frame(CMD_MODE, rx, tx)
    }

    fun setTone(rxType: Int, rxValue: Int, txType: Int, txValue: Int): ByteArray =
        frame(CMD_TONE, rxType, *u16(rxValue), txType, *u16(txValue))

    fun parseFrame(bytes: ByteArray): Frame? {
        if (bytes.size < 5 || bytes[0] != 0xFD.toByte() || bytes[1] != 0xFD.toByte() ||
            bytes[bytes.lastIndex - 1] != 0xFC.toByte() || bytes.last() != 0xFC.toByte()
        ) return null
        return Frame(bytes[2].toInt() and 0xFF, bytes.copyOfRange(3, bytes.size - 2))
    }

    fun parseFrequencies(frame: Frame): Pair<Long, Long>? {
        if (frame.command != CMD_FREQUENCY || frame.data.size < 8) return null
        return readU32(frame.data, 0) to readU32(frame.data, 4)
    }

    fun parseModes(frame: Frame): Pair<String, String>? {
        if (frame.command != CMD_MODE || frame.data.size < 2) return null
        return modeName(frame.data[0].toInt() and 0xFF) to modeName(frame.data[1].toInt() and 0xFF)
    }

    fun modeCode(mode: String): Int? = when (mode.trim().uppercase()) {
        "LSB" -> 0x00
        "USB" -> 0x01
        "AM" -> 0x02
        "CW" -> 0x03
        "RTTY" -> 0x04
        "FM" -> 0x05
        "RAW" -> 0x10
        "BYP" -> 0x11
        else -> null
    }

    fun modeName(code: Int): String = when (code) {
        0x00 -> "LSB"
        0x01 -> "USB"
        0x02 -> "AM"
        0x03 -> "CW"
        0x04 -> "RTTY"
        0x05 -> "FM"
        0x10 -> "RAW"
        0x11 -> "BYP"
        else -> "UNKNOWN"
    }

    private fun u16(value: Int): IntArray = intArrayOf((value ushr 8) and 0xFF, value and 0xFF)
    private fun u32(value: Long): IntArray = intArrayOf(
        ((value ushr 24) and 0xFF).toInt(),
        ((value ushr 16) and 0xFF).toInt(),
        ((value ushr 8) and 0xFF).toInt(),
        (value and 0xFF).toInt()
    )

    private fun readU32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)

    data class Frame(val command: Int, val data: ByteArray)
}
