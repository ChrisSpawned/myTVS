package com.mytvs.ntorq

/** Holds the scooter (cluster) BLE link so it survives the screen being closed. */
object Scooter {
    @Volatile var gatt: NtorqGatt? = null
}
