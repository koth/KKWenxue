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
    fun qingnianUsesNewReferenceAndCodes() {
        val assets = InstrumentationRegistry.getInstrumentation().targetContext.assets
        val voices = JSONObject(assets.open("voices/voices.json").bufferedReader().use { it.readText() })
            .getJSONArray("voices")
        val voice = (0 until voices.length()).map { voices.getJSONObject(it) }.single { it.getString("name") == "青年说书人" }
        assertEquals("clone:nianqingshuoshuren-zonos3-v3", voice.getString("speaker"))
        val reference = assets.open("voices/青年说书人.txt").bufferedReader().use { it.readText().trim() }
        assertEquals(reference, voice.getString("reference_text"))
        val bytes = assets.open(voice.getString("codes_path")).use { it.readBytes() }
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("cac150cf93d8918f1897fb3b4ae5ddb5ef6731fec5693e79e5ee255096fadfce", sha)
    }

    @Test
    fun liluoUsesRenGong2Reference() {
        val assets = InstrumentationRegistry.getInstrumentation().targetContext.assets
        val voices = JSONObject(assets.open("voices/voices.json").bufferedReader().use { it.readText() })
            .getJSONArray("voices")
        val voice = (0 until voices.length()).map { voices.getJSONObject(it) }.single { it.getString("name") == "利落说书人" }
        assertEquals("clone:liluoshuoshuren-zonos3-v2", voice.getString("speaker"))
        val reference = assets.open("voices/任公2.txt").bufferedReader().use { it.readText().trim() }
        assertEquals(reference, voice.getString("reference_text"))
        val bytes = assets.open(voice.getString("codes_path")).use { it.readBytes() }
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("fee515243b62274f617325252cbebc96b82165aa448675c53538bb1b3d8d8ea9", sha)
    }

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
