package com.kkwenxue.shanye

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kkwenxue.shanye.data.SynthesisPayload
import com.kkwenxue.shanye.tts.LocalTtsModelPack
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class BundledVoiceInstrumentedTest {
    @Test
    fun upgradingSameAssetPathReplacesTheOldSpeakerId() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val temp = kotlin.io.path.createTempDirectory(base.cacheDir.toPath(), "voice-upgrade").toFile()
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = temp
        }
        try {
            val root = File(temp, "local-tts")
            val path = "voices/QingNianShuoShuRen.codes.npy"
            val asset = File(root, "test/$path")
            asset.parentFile!!.mkdirs()
            asset.writeBytes(byteArrayOf(1))
            File(root, "current.json").writeText("""
                {"manifest":{"pack_revision":"test","engine_revision":"test","minimum_free_bytes":0,
                "files":[{"name":"voice:clone-nianqingshuoshuren-zonos3-v3","path":"$path","bytes":1,"sha256":"old"}],
                "voices":[{"id":"clone-nianqingshuoshuren-zonos3-v3","speaker":"clone:nianqingshuoshuren-zonos3-v3",
                    "name":"青年说书人","codes":"$path","sha256":"old"}]}}
            """.trimIndent())
            val refreshed = requireNotNull(LocalTtsModelPack(context).refreshEmbeddedVoices())
            val voice = refreshed.voices.single { it.name == "青年说书人" }
            assertEquals(SynthesisPayload.QINGNIAN_VOICE_ID, voice.id)
            assertEquals("clone:nianqingshuoshuren-zonos3-v4", voice.speaker)
            assertEquals("voice:${voice.id}", refreshed.files.single { it.path == path }.name)
            assertEquals("0beab8b409bb04a9a52f7c28b904dcf1d1f36c68d2ee111de28bc5e5b4887fe2", voice.sha256)
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun qingnianUsesNewReferenceAndCodes() {
        val assets = InstrumentationRegistry.getInstrumentation().targetContext.assets
        val voices = JSONObject(assets.open("voices/voices.json").bufferedReader().use { it.readText() })
            .getJSONArray("voices")
        val voice = (0 until voices.length()).map { voices.getJSONObject(it) }.single { it.getString("name") == "青年说书人" }
        assertEquals("clone:nianqingshuoshuren-zonos3-v4", voice.getString("speaker"))
        val reference = assets.open("voices/青年说书人.txt").bufferedReader().use { it.readText().trim() }
        assertEquals(reference, voice.getString("reference_text"))
        val bytes = assets.open(voice.getString("codes_path")).use { it.readBytes() }
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("0beab8b409bb04a9a52f7c28b904dcf1d1f36c68d2ee111de28bc5e5b4887fe2", sha)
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
        assertEquals("clone:xinpaishuoshuren-zonos3-v2", voice.getString("speaker"))
        val asset = voice.getString("codes_path")
        assertEquals("voices/XinPaiShuoShuRen.codes.npy", asset)
        val bytes = context.assets.open(asset).use { it.readBytes() }
        assertEquals(10528, bytes.size)
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        assertEquals("638a3c56c0fa279a3be95d42ada76eb0394e92c0a587bd3fa4f848a927a2c0e6", sha)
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
