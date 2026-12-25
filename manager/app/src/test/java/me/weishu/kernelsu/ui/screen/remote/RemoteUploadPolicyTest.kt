package me.weishu.kernelsu.ui.screen.remote

import me.weishu.kernelsu.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.IOException

/**
 * 上传通道与 Hub 构建配置策略测试：
 * 缺 HTTPS 基址或缺账号口令时失败关闭，绝不退回明文 HTTP；默认构建不得带明文基址。
 *
 * S-1 之后上传账号/口令是运行时设置（UploadCredentials），不再有 BuildConfig 字段。
 */
class RemoteUploadPolicyTest {
    private val httpsBase = "https://upload.example.com"

    @Test
    fun configuredRequiresHttpsBaseAndCredentials() {
        assertTrue(RemoteUploader.uploadConfigured(httpsBase, "uploader", "secret"))
        assertTrue(RemoteUploader.uploadConfigured("$httpsBase/", "uploader", "secret"))
        assertFalse(RemoteUploader.uploadConfigured("http://upload.example.com", "uploader", "secret"))
        assertFalse(RemoteUploader.uploadConfigured("", "uploader", "secret"))
        assertFalse(RemoteUploader.uploadConfigured("not a url", "uploader", "secret"))
        assertFalse(RemoteUploader.uploadConfigured(httpsBase, "", "secret"))
        assertFalse(RemoteUploader.uploadConfigured(httpsBase, "uploader", ""))
        assertFalse(RemoteUploader.uploadConfigured(httpsBase, "   ", "   "))
    }

    @Test
    fun requireUploadConfigFailsClosedBeforeAnyConnection() {
        val http = assertThrows(IOException::class.java) {
            RemoteUploader.requireUploadConfig("http://upload.example.com", "uploader", "secret")
        }
        assertTrue(http.message!!.contains("HTTPS"))
        assertTrue(http.message!!.contains("XEC_UPLOAD_BASE"))

        val missingBase = assertThrows(IOException::class.java) {
            RemoteUploader.requireUploadConfig("", "uploader", "secret")
        }
        assertTrue(missingBase.message!!.contains("XEC_UPLOAD_BASE"))

        val missingPass = assertThrows(IOException::class.java) {
            RemoteUploader.requireUploadConfig(httpsBase, "uploader", "")
        }
        assertTrue(missingPass is RemoteUploader.UploadAccountMissingException)
        assertTrue(missingPass.message!!.contains("Upload account"))
        assertTrue(missingPass.message!!.contains("Settings → Upload account"))

        val missingUser = assertThrows(IOException::class.java) {
            RemoteUploader.requireUploadConfig(httpsBase, "", "secret")
        }
        assertTrue(missingUser is RemoteUploader.UploadAccountMissingException)
        assertTrue(missingUser.message!!.contains("Upload account"))

        assertEquals(httpsBase, RemoteUploader.requireUploadConfig("$httpsBase/", "uploader", "secret"))
    }

    @Test
    fun buildConfigNoLongerCarriesUploadAccountOrPassword() {
        val fields = BuildConfig::class.java.declaredFields.map { it.name }.toSet()
        assertFalse("XEC_UPLOAD_USER must not be a BuildConfig field", fields.contains("XEC_UPLOAD_USER"))
        assertFalse("XEC_UPLOAD_PASS must not be a BuildConfig field", fields.contains("XEC_UPLOAD_PASS"))
        assertTrue("XEC_UPLOAD_BASE (HTTPS endpoint) stays", fields.contains("XEC_UPLOAD_BASE"))
        assertTrue("XEC_HUB_BASE (HTTPS endpoint) stays", fields.contains("XEC_HUB_BASE"))
    }

    @Test
    fun defaultBuildDoesNotShipCleartextCredentialBase() {
        assertFalse(BuildConfig.XEC_HUB_BASE.startsWith("http://"))
        assertFalse(BuildConfig.XEC_UPLOAD_BASE.startsWith("http://"))
    }

    @Test
    fun uploaderIsNotConfiguredWithoutHttpsBase() {
        assumeTrue(
            "XEC_UPLOAD_BASE injected as HTTPS at build time; skip default unconfigured check",
            BuildConfig.XEC_UPLOAD_BASE.isBlank(),
        )
        assertFalse(RemoteUploader.isConfigured())
    }

    @Test
    fun hubApisFailClosedWhenBuildConfigBaseIsMissing() {
        assumeTrue(
            "XEC_HUB_BASE injected as HTTPS at build time; skip default fail-closed check",
            BuildConfig.XEC_HUB_BASE.isBlank(),
        )
        val login = assertThrows(IOException::class.java) { RemoteApi.login("user", "pw") }
        assertTrue(login.message!!.contains("XEC_HUB_BASE"))
        assertThrows(IOException::class.java) { RemoteApi.register("user", "pw") }
        assertThrows(IOException::class.java) { RemoteApi.me("cached-session") }
        assertThrows(IOException::class.java) {
            RemoteApi.share("cached-session", listOf("https://example.com/a.zip"), 1, 1)
        }
        assertThrows(IOException::class.java) { RemoteApi.redeem("cached-session", "XEC-TEST") }
    }
}
