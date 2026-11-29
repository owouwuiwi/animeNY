package eu.kanade.domain.ui.model

import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import eu.kanade.tachiyomi.ui.home.TopLevelRoute
import mihon.core.navigation.appEntries
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test

class NavStyleTest {
    @Test
    fun `anime moved to More stays out of the navigation bar and has a visible start fallback`() {
        val style = NavStyle.MOVE_ANIME_TO_MORE

        assertEquals(TopLevelRoute.AnimeLibrary, style.moreTab)
        assertFalse(TopLevelRoute.AnimeLibrary in style.tabs)
        assertEquals(TopLevelRoute.MangaLibrary, style.resolveStartTab(TopLevelRoute.AnimeLibrary, showHome = false))
        assertEquals(TopLevelRoute.MangaLibrary, style.resolveStartTab(TopLevelRoute.Home, showHome = false))
        assertEquals(TopLevelRoute.Home, style.resolveStartTab(TopLevelRoute.AnimeLibrary, showHome = true))
    }

    @Test
    fun `every destination moved to More is registered in the app navigator`() {
        val appEntry = entryProvider<NavKey> { appEntries() }

        NavStyle.entries.forEach { style ->
            assertNotNull(appEntry(style.moreTab))
        }
    }
}
