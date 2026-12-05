package app.remotetv.shared.core

import app.remotetv.shared.AppInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Router app catalog: single-flight refresh and catalog aliases (mirrors hub/tests/test_catalog.py). */
class CatalogTest {
    private val PRIME = "3201910019365"
    private val YT = "111299001912"

    private class SlowDriver(val apps: List<AppInfo>, val delayMs: Long = 50) : TvDriver by FakeTv() {
        var calls = 0
        override suspend fun listApps(): List<AppInfo> {
            calls++
            delay(delayMs)
            return apps.toList()
        }
    }

    @Test fun concurrentRefreshesShareOneListing() = runBlocking<Unit> {
        val drv = SlowDriver(listOf(AppInfo(YT, "YouTube")))
        val cat = Catalog(CoreConfig())
        coroutineScope { repeat(3) { launch { cat.refresh(drv) } } }
        assertEquals(1, drv.calls)
        assertTrue(cat.loaded)
        cat.refresh(drv)                                         // a later refresh lists again
        assertEquals(2, drv.calls)
    }

    @Test fun cancelledCallerDoesNotCancelTheSharedRefresh() = runBlocking<Unit> {
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)   // RemoteBrain passes its scope
        for (scope in listOf(null, owner)) {
            val drv = SlowDriver(listOf(AppInfo(YT, "YouTube")), delayMs = 100)
            val cat = Catalog(CoreConfig(), scope)
            val first = launch { cat.refresh(drv) }
            delay(10)
            first.cancel()
            cat.refresh(drv)                                     // joins the still-running listing
            assertEquals(1, drv.calls, "scope=$scope")
            assertTrue(cat.loaded, "scope=$scope")
        }
        owner.cancel()
    }

    @Test fun catalogAliasesResolveForInstalledAppsOnly() = runBlocking<Unit> {
        val cat = Catalog(CoreConfig())
        cat.refresh(SlowDriver(listOf(AppInfo(PRIME, "Prime Video"), AppInfo(YT, "YouTube"))))
        assertEquals(PRIME, cat.resolve("amazon"))
        assertEquals(YT, cat.resolve("you tube"))
        assertNull(cat.resolve("hbo"))                           // Max is not installed
    }

    @Test fun configAliasesWinOverCatalogOnes() = runBlocking<Unit> {
        val cat = Catalog(CoreConfig(apps = listOf(AppCfg("Freevee", "3201702011851", listOf("amazon")))))
        cat.refresh(SlowDriver(listOf(AppInfo(PRIME, "Prime Video"))))
        assertEquals("3201702011851", cat.resolve("amazon"))
        assertEquals(PRIME, cat.resolve("amazon prime"))
    }

    @Test fun failedListingFallsBackToDefaultApps() = runBlocking<Unit> {
        val down = object : TvDriver by FakeTv() {
            override suspend fun listApps(): List<AppInfo> = throw IllegalStateException("down")
        }
        val cat = Catalog(CoreConfig())
        cat.refresh(down)
        assertFalse(cat.loaded)                                  // defaults, retried on next use
        assertTrue(cat.apps.isNotEmpty())
    }

    // Found on the real TV (2020 TU7000, 2026-12-05): it needs ~25 s to list its apps, and until
    // then "open youtube" missed Tier 1 and waited for a model ("The AI model took too long").
    @Test fun seedResolvesUntilTheTvListsItsApps() = runBlocking<Unit> {
        val saved = mutableListOf<List<AppInfo>>()
        val cat = Catalog(CoreConfig(apps = listOf(AppCfg("Plex", "3201512006963", listOf("plex server")))),
            onLoaded = { saved.add(it) })
        assertNull(cat.resolve("youtube"))
        cat.seed(Catalog.DEFAULT_APPS)
        assertFalse(cat.loaded)
        assertEquals(YT, cat.resolve("youtube"))
        assertEquals(PRIME, cat.resolve("amazon"))               // catalog alias of a guessed app
        cat.refresh(SlowDriver(listOf(AppInfo(YT, "YouTube"))))
        assertTrue(cat.loaded)
        assertEquals(YT, cat.resolve("youtube"))
        assertNull(cat.resolve("amazon"))                        // guess dropped: the TV didn't list it
        assertEquals("3201512006963", cat.resolve("plex server")) // config entries stay
        assertEquals(listOf(listOf(AppInfo("3201512006963", "Plex"), AppInfo(YT, "YouTube"))), saved)
        cat.seed(Catalog.DEFAULT_APPS)                           // too late: the real list wins
        assertNull(cat.resolve("amazon"))
    }

    @Test fun storedAppListRoundTrips() {
        val apps = listOf(AppInfo(YT, "YouTube"), AppInfo(PRIME, "Prime \"Video\""))
        assertEquals(apps, Catalog.decodeApps(Catalog.encodeApps(apps)))
        assertNull(Catalog.decodeApps(null))
        assertNull(Catalog.decodeApps("[]"))
        assertNull(Catalog.decodeApps("not json"))
        assertNull(Catalog.decodeApps("""[{"id":"1"}]"""))
    }
}
