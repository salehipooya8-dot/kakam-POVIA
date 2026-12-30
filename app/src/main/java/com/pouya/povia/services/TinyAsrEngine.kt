package com.pouya.povia.services

import org.json.JSONArray

/** Kotlin wrapper over Telegram's TinyASR (Rust library, C API, see app/src/main/cpp/tinyasr_jni.cpp). GPL-3.0-or-later. */
class TinyAsrEngine {
    private var ptr = 0L
    private var lid = 0L

    fun load(model: String, vad: String, threads: Int): Boolean {
        if (!available) return false
        free()
        ptr = nativeInit(model, vad, threads)
        return ptr != 0L
    }

    /** Optional spoken-language detector (tinylid); used only to decide which transcript to try first. */
    fun loadLid(lidPath: String, vad: String) {
        if (available && lid == 0L) lid = nativeLidInit(lidPath, vad)
    }

    fun detect(pcm: FloatArray, candidates: String): String =
        if (lid == 0L) "" else nativeDetect(lid, pcm, candidates)

    /** Recognizes [pcm] (16 kHz mono floats) as exactly one language, e.g. "fa" or "en". Returns the plain text. */
    fun transcribe(pcm: FloatArray, lang: String): String {
        if (ptr == 0L) return ""
        val bytes = nativeTranscribe(ptr, pcm, lang) ?: return ""
        val sb = StringBuilder()
        for (line in String(bytes, Charsets.UTF_8).lineSequence()) {
            if (line.isBlank()) continue
            try {
                val arr = JSONArray(line)
                for (i in 0 until arr.length()) {
                    val t = arr.getJSONObject(i).optString("text", "").trim()
                    if (t.isNotEmpty()) { if (sb.isNotEmpty()) sb.append(' '); sb.append(t) }
                }
            } catch (e: Exception) {
                // ignore a malformed line
            }
        }
        return sb.toString().trim()
    }

    fun lastError(): String = if (available) nativeLastError() else ""

    fun free() {
        if (ptr != 0L) {
            nativeFree(ptr)
            ptr = 0L
        }
    }

    private external fun nativeInit(model: String, vad: String, threads: Int): Long
    private external fun nativeFree(ptr: Long)
    private external fun nativeLastError(): String
    private external fun nativeTranscribe(ptr: Long, pcm: FloatArray, lang: String): ByteArray?
    private external fun nativeLidInit(lidPath: String, vad: String): Long
    private external fun nativeDetect(ptr: Long, pcm: FloatArray, cands: String): String

    companion object {
        /** false when this APK was built without libtinyasr (the other engines keep working). */
        val available: Boolean = try {
            System.loadLibrary("povia_tinyasr")
            true
        } catch (e: Throwable) {
            false
        }
    }
}
