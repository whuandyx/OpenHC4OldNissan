package io.github.gcbond.openhc.diagnostics

import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.*
import kotlin.test.*

class WirelessCheckTest {
    @Test fun vendorCallsRequireBothVerifiedApkAndDescriptor() {
        val hash = "d93552df725bc282f23cf7c06f19f4354305d5ec4ee3a04705f4879a4e86c53b"
        val name = "com.anwsdk.service.IAnwPhoneLink"
        assertTrue(WirelessCheck.verified(hash, name))
        assertFalse(WirelessCheck.verified(hash, null))
        assertFalse(WirelessCheck.verified(hash, "another.service"))
        assertFalse(WirelessCheck.verified(hash.take(12), name))
    }

    @Test fun distinguishPendingFailedAndUnknownStates() {
        assertEquals("正在开启", WirelessCheck.power(2))
        assertEquals("未知", WirelessCheck.power(-1))
        assertEquals("启动失败", WirelessCheck.ap(14))
        assertEquals("状态未知", WirelessCheck.ap(-1))
        assertEquals("已开", WirelessCheck.ap(13))
    }

    @Test fun doNotOfferEthernetUsbOrLoopbackToPhone() {
        for (name in listOf("wlan0", "ap0", "p2p0", "p2p-wlan0-2")) assertTrue(WirelessCheck.wirelessInterface(name))
        for (name in listOf("lo", "eth0", "usb0", "rndis0", "tun0", "wlan0.eth0")) assertFalse(WirelessCheck.wirelessInterface(name))
    }

    private fun runServer(block: (String, PhoneLinkCheck, Future<Boolean>) -> Unit) {
        val pool = Executors.newSingleThreadExecutor()
        val url = ArrayBlockingQueue<String>(1)
        val server = PhoneLinkCheck()
        try {
            val result = pool.submit<Boolean> { server.test(InetAddress.getByName("127.0.0.1")) { url.put(it) } }
            block(assertNotNull(url.poll(4, TimeUnit.SECONDS)), server, result)
        } finally {
            server.close()
            pool.shutdownNow()
        }
    }

    @Test fun browserMustReturnTheRedirectToken() = runServer { url, _, result ->
        fun get(path: String): HttpURLConnection = (URL(url + path).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 2000
            readTimeout = 2000
        }
        assertEquals(404, get("wrong").responseCode)
        val first = get("")
        assertEquals(302, first.responseCode)
        assertFalse(result.isDone)
        val token = first.getHeaderField("Location").removePrefix("/")
        assertEquals("OpenHC Wi-Fi OK", get(token).inputStream.bufferedReader().use { it.readText() })
        assertTrue(result.get(3, TimeUnit.SECONDS))
    }

    @Test fun closingDialogStopsListening() = runServer { _, server, result ->
        server.close()
        try {
            assertFalse(result.get(3, TimeUnit.SECONDS))
        } catch (e: ExecutionException) {
            assertIs<java.net.SocketException>(e.cause)
        }
    }
}
