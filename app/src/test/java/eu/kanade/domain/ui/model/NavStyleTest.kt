package eu.kanade.domain.ui.model

import eu.kanade.tachiyomi.ui.home.TopLevelRoute
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
}
