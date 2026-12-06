package com.kkwenxue.shanye

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class BundledVoiceInstrumentedTest {
    @Test
    fun xinPaiVoiceRegistryAndAsciiAssetAreReadableOnAndroid() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val registry = JSONObject(
            context.assets.open("voices/voices.json").bufferedReader().use { it.readText() }
        ).getJSONArray("voices")
        val voice = (0 until registry.length()).map { registry.getJSONObject(it) }
            .single { it.getString("name") == "新派说书人" }
        assertEquals("clone:xinpaishuoshuren-zonos3-v1", voice.getString("speaker"))
        val asset = voice.getString("codes_path")
        assertEquals("voices/XinPaiShuoShuRen.codes.npy", asset)
        val bytes = context.assets.open(asset).use { it.readBytes() }
        assertEquals(7848, bytes.size)
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        assertEquals("a2982c136360e0486c43464e40ca0affad407b898dbed4e669e566b3b8415649", sha)
    }
    @Test
    fun ganlianVoiceRegistryAndAsciiAssetAreReadableOnAndroid() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val registry = JSONObject(
            context.assets.open("voices/voices.json").bufferedReader().use { it.readText() }
        ).getJSONArray("voices")
        val voice = (0 until registry.length()).map { registry.getJSONObject(it) }
            .first { it.getString("name") == "干练说书人" }
        assertEquals("clone:upload-74aafeb754c30a3bdb9a0f0c", voice.getString("speaker"))
        val asset = voice.getString("codes_path")
        assertEquals("voices/GanLianShuoShuRen.codes.npy", asset)
        val bytes = context.assets.open(asset).use { it.readBytes() }
        assertEquals(7928, bytes.size)
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        assertEquals("696efd0d5c8feb9b66d8a95066bef92286d1ed9cc35dc927a391a4a756a86370", sha)
    }
}
