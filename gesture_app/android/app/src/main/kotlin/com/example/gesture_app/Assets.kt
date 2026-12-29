package com.example.gesture_app

import android.content.Context
import io.flutter.FlutterInjector
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Reads Flutter assets (declared in pubspec.yaml) from the APK. */
object Assets {

    private fun key(flutterPath: String): String =
        FlutterInjector.instance().flutterLoader().getLookupKeyForAsset(flutterPath)

    fun exists(context: Context, flutterPath: String): Boolean = try {
        context.assets.open(key(flutterPath)).use { true }
    } catch (_: IOException) {
        false
    }

    fun readBytes(context: Context, flutterPath: String): ByteArray =
        context.assets.open(key(flutterPath)).use { it.readBytes() }

    fun readText(context: Context, flutterPath: String): String =
        String(readBytes(context, flutterPath), Charsets.UTF_8)

    /** Direct, native-order buffer, as MediaPipe and the TFLite Interpreter require. */
    fun readDirectBuffer(context: Context, flutterPath: String): ByteBuffer {
        val bytes = readBytes(context, flutterPath)
        return ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).apply {
            put(bytes)
            rewind()
        }
    }
}
