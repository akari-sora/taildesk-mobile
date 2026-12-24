package com.taildesk.mobile

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

/** 整段匯入對著本機的假 Tailscale API 跑；探測也是真的 HTTP，對著另一台假主機 */
class TailscaleImportTest {
    private val pool = Executors.newFixedThreadPool(HostProber.THREADS)
    private val open = ArrayList<FakeServer>()

    private class Store(override var id: String?, override var secret: String?) : TailscaleImport.Credentials {
        override fun save(id: String, secret: String) = true.also { this.id = id; this.secret = secret }
        override fun clear() {
            id = null
            secret = null
        }
    }

    @After
    fun stop() {
        pool.shutdownNow()
        open.forEach { it.close() }
    }

    private fun server(answer: (FakeServer.Request) -> FakeServer.Response) = FakeServer(answer).also { open += it }

    private fun api(tokenStatus: Int = 200, listStatus: Int = 200) = server { request ->
        when (request.path) {
            "/api/v2/oauth/token" -> FakeServer.Response(tokenStatus, """{"access_token":"short-lived"}""")
            "/api/v2/tailnet/-/devices" -> FakeServer.Response(listStatus, DEVICES)
            else -> FakeServer.Response(404)
        }
    }

    private fun import(api: FakeServer, store: Store): TailscaleImport {
        // host1 是 TailRemote，host2 不在，host3 要配對，pc 在跑別的服務
        val hosts = mapOf(
            "host1" to server { FakeServer.Response(200, DEVICE) },
            "host2" to server { FakeServer.Response(200) }.also { it.close() },
            "host3" to server { FakeServer.Response(401) },
            "pc" to server { FakeServer.Response(200, """{"service":"other"}""") }
        )
        return TailscaleImport(
            store, pool,
            fetch = { id, secret -> TailscaleApiClient.fetchDevices(id, secret, api.url) },
            probe = { address ->
                val name = address.substringAfter("://").substringBefore('.')
                TailRemoteApiClient(hosts.getValue(name).url).probeDevice()
            }
        )
    }

    @Test
    fun successListsWhatAnsweredAndCountsTheRest() {
        val api = api()
        val store = Store(null, null)
        val outcome = import(api, store).run("id", "secret") as TailscaleImport.Outcome.Found
        val found = outcome.hosts.single()
        assertEquals("https://host1.tail1234.ts.net:7443", found.host.address)
        assertEquals("host1", found.host.name)
        assertEquals("3C:22:FB:AA:BB:01", found.host.mac)
        assertEquals(3, outcome.skipped)
        // 能用的憑證才存
        assertTrue(outcome.credentialSaved)
        assertEquals("id" to "secret", store.id to store.secret)
        assertTrue(api.requests[0].body.contains("scope=devices%3Acore%3Aread"))
        assertEquals("Bearer short-lived", api.requests[1].headers["authorization"])
    }

    @Test
    fun aRefusedCredentialIsDeletedOnlyWhenItIsTheStoredOne() {
        val typed = Store("old id", "old secret")
        assertEquals(TailscaleImport.Outcome.CredentialRefused, import(api(tokenStatus = 401), typed).run("new", "typo"))
        assertEquals("old id" to "old secret", typed.id to typed.secret)

        val stored = Store("old id", "old secret")
        assertEquals(
            TailscaleImport.Outcome.CredentialRefused,
            import(api(tokenStatus = 401), stored).run("old id", "old secret")
        )
        assertEquals(null to null, stored.id to stored.secret)
    }

    @Test
    fun aMissingScopeAndABrokenAnswerKeepTheCredential() {
        val store = Store("id", "secret")
        assertEquals(TailscaleImport.Outcome.ScopeMissing, import(api(listStatus = 403), store).run("id", "secret"))
        assertEquals(TailscaleImport.Outcome.Failed, import(api(listStatus = 500), store).run("id", "secret"))
        val garbage = server { FakeServer.Response(200, "<html>") }
        assertEquals(TailscaleImport.Outcome.Failed, import(garbage, store).run("id", "secret"))
        val gone = server { FakeServer.Response(200) }.also { it.close() }
        assertEquals(TailscaleImport.Outcome.Failed, import(gone, store).run("id", "secret"))
        assertEquals("id" to "secret", store.id to store.secret)
    }

    @Test
    fun aClosedAppEndsTheImportWithoutACrash() {
        pool.shutdownNow()
        assertEquals(TailscaleImport.Outcome.Failed, import(api(), Store("id", "secret")).run("id", "secret"))
    }

    private companion object {
        const val DEVICES = """{"devices":[
            {"name":"host1.tail1234.ts.net","hostname":"host1","os":"macOS"},
            {"name":"host2.tail1234.ts.net","hostname":"host2","os":"macOS"},
            {"name":"host3.tail1234.ts.net","hostname":"host3","os":"macOS"},
            {"name":"pc.tail1234.ts.net","hostname":"pc","os":"windows"},
            {"name":"phone.tail1234.ts.net","hostname":"phone","os":"android"}]}"""
        const val DEVICE = """{"service":"tailremote","name":"Mac 1","lan":[
            {"mac":"3c:22:fb:aa:bb:01","ip":"192.168.1.8","broadcast":"192.168.1.255","subnet":"192.168.1.0/24"}]}"""
    }
}
