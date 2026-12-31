package com.hongguotv.core.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 签名必须与注册档案同源：注册是平板、签名是手机，风控一眼就能看出来。 */
class SignerDeviceTest {

    private val identity = DeviceIdentity("700000000000000001", "800000000000000002")

    @Test
    fun `query carries the registered tablet profile`() {
        val profile = DeviceProfile.of(2) // Lenovo TB-X304F / Android 7.1.1
        val signed = FullSuiteSigner(identity, profile).sign(Endpoints["detail"], mapOf("seriesId" to "7"))
        val query = signed.url.substringAfter('?')
        assertTrue("机型：$query", query.contains("device_type=Lenovo%20TB-X304F"))
        assertTrue("系统版本：$query", query.contains("os_version=7.1.1"))
        assertTrue("SDK：$query", query.contains("os_api=25"))
        assertTrue("平板类型：$query", query.contains("dragon_device_type=pad"))
        assertTrue("平板标记：$query", query.contains("is_android_pad_screen=1"))
        assertTrue("分辨率：$query", query.contains("resolution=1280*800"))
        assertTrue("身份：$query", query.contains("device_id=${identity.deviceId}"))
    }

    @Test
    fun `user agent follows the profile instead of the old phone constant`() {
        val signed = FullSuiteSigner(identity, DeviceProfile.of(1)).sign(Endpoints["detail"], mapOf("seriesId" to "7"))
        val ua = signed.headers.getValue("User-Agent")
        assertTrue(ua, ua.contains("BAH-W09"))
        assertTrue(ua, ua.contains("Android 7.0"))
        assertFalse("不能还是旧的小米手机 UA", ua.contains("25053RT47C"))
    }

    @Test
    fun `registration cookies ride along with signed requests`() {
        val cookies = mapOf("install_id" to identity.installId, "ttreq" to "1$1c2213245b92")
        val signed = FullSuiteSigner(identity, DeviceProfile.DEFAULT, cookies)
            .sign(Endpoints["detail"], mapOf("seriesId" to "7"))
        assertEquals(
            "install_id=${identity.installId}; ttreq=1\$1c2213245b92",
            signed.headers["Cookie"],
        )
    }

    @Test
    fun `no cookies means no empty cookie header`() {
        val signed = FullSuiteSigner(identity, DeviceProfile.DEFAULT).sign(Endpoints["seasonLine"], mapOf("seriesId" to "7"))
        assertFalse(signed.headers.containsKey("Cookie"))
    }

    /** GP 取证 record 628 定案：klink_egdi 由注册响应下发，之后每个请求的 query 都带，居于公共块末尾。 */
    @Test
    fun `query carries klink_egdi at the tail of the device block`() {
        val signed = FullSuiteSigner(
            identity,
            DeviceProfile.DEFAULT,
            klinkEgdi = "AAIA3lXaWjiDsN9MoLh6aFo6",
        ).sign(Endpoints["detail"], mapOf("seriesId" to "7"))
        val query = signed.url.substringAfter('?')
        assertTrue("应有 klink_egdi：$query", query.contains("klink_egdi=AAIA3lXaWjiDsN9MoLh6aFo6"))
        val deviceBlockTail = query.indexOf("current_volume=30")
        val klinkAt = query.indexOf("klink_egdi=")
        assertTrue(
            "klink 应在公共设备块收尾（current_volume 之后）：$query",
            deviceBlockTail in 0 until klinkAt,
        )
    }

    @Test
    fun `query omits klink_egdi when the snapshot has none`() {
        val signed = FullSuiteSigner(identity, DeviceProfile.DEFAULT).sign(Endpoints["detail"], mapOf("seriesId" to "7"))
        assertFalse("旧档案没有 klink 就不带空参数", signed.url.contains("klink_egdi"))
    }

    /** 版本换了，UA 与 x-medusa 的设备描述都必须跟着换：都读设备档案/query，不是另一份常量。 */
    @Test
    fun `medusa and user agent follow the profile version`() {
        val base = DeviceProfile.DEFAULT
        val bumped = base.copy(appVersion = "9.9.9.9", versionCode = 99999)
        val ua = FullSuiteSigner(identity, bumped).sign(Endpoints["detail"], mapOf("seriesId" to "7")).headers.getValue("User-Agent")
        assertTrue("UA 跟着档案版本：$ua", ua.contains("com.phoenix.read.oversea.gp/99999"))

        // x-medusa 的 device 段（field 7 / env field 14）取 query 的 version_name
        val query = "device_platform=android&device_type=Z500M&device_brand=asus&os_version=7.0" +
            "&version_name=9.9.9.9&device_id=${identity.deviceId}"
        assertEquals("9.9.9.9", MedusaV5.deviceOf(query, identity.deviceId)!!.appVersion)
    }

    /** query 里的 cdid 必须用注册时那一个，不能是另一个随机值。 */
    @Test
    fun queryCarriesTheRegistrationCdid() {
        val signed = FullSuiteSigner(
            DeviceIdentity("7123456789012345678", "8123456789012345678"),
            DeviceProfile.DEFAULT,
            emptyMap(),
            "cdid-from-registration",
        ).sign(Endpoints["detail"], mapOf("seriesId" to "7"))

        assertTrue("query 要带注册的 cdid：${signed.url}", signed.url.contains("cdid=cdid-from-registration"))
    }
}
