package com.exapps.mangaworld.core.source

import com.exapps.mangaworld.core.source.plugins.PluginDistribution
import com.exapps.mangaworld.core.source.plugins.SourceDisplayResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Train A slice 4: manifest `logo` → absolute URL resolution (logo-as-data).
 * The parser already host-validates absolute logos; the resolver mirrors
 * its bounds defensively for preview/stale paths and resolves relative
 * logos against the distribution base.
 */
class LogoResolutionTest {

    private fun resolve(logo: String?) = SourceDisplayResolver.resolveLogoUrl(logo)

    @Test
    fun nullAndBlankResolveToNull() {
        assertNull(resolve(null))
        assertNull(resolve(""))
        assertNull(resolve("   "))
    }

    @Test
    fun relativeLogoResolvesAgainstDistributionBase() {
        assertEquals(
            "${PluginDistribution.DEFAULT_BASE_URL}/logos/starz.png",
            resolve("logos/starz.png")
        )
        assertEquals(
            "${PluginDistribution.DEFAULT_BASE_URL}/logos/x.png",
            resolve("/logos/x.png")
        )
    }

    @Test
    fun absoluteHttpsLogoPassesThroughAsIs() {
        assertEquals(
            "https://res.cloudinary.com/demo/logo.png",
            resolve("https://res.cloudinary.com/demo/logo.png")
        )
        assertEquals(
            "https://hijala.com/logo.png",
            resolve("https://hijala.com/logo.png")
        )
    }

    /**
     * Fleet regression (Dec 2026): the four ids reported as "logo not
     * displayed" carry version-pinned relative refs. Pin the exact join for
     * the live refs so a base-URL or trimming change cannot silently
     * re-break them. (The blank-tile mechanism itself — a 404 on the
     * pinned path after promotion deleted the old public dir, with no
     * UI fallback — is fixed at the render sites; the resolver contract
     * pinned here is the URL the fallback now guards.)
     */
    @Test
    fun liveFleetLogoRefsResolveAgainstDistributionBase() {
        val base = PluginDistribution.DEFAULT_BASE_URL
        assertEquals("$base/areascans/v2/logo.png", resolve("areascans/v2/logo.png"))
        assertEquals("$base/mangalionz/v2/logo.png", resolve("mangalionz/v2/logo.png"))
        assertEquals("$base/starz/v2/logo.png", resolve("starz/v2/logo.png"))
        assertEquals("$base/procomic/v3/logo.png", resolve("procomic/v3/logo.png"))
        // Pre-promotion refs a lagging device still serves resolve the same
        // way (the URL 404s after promotion deletes the old dir — the
        // render-site fallback, not the resolver, owns that failure).
        assertEquals("$base/areascans/v1/logo.png", resolve("areascans/v1/logo.png"))
        assertEquals("$base/procomic/v2/logo.png", resolve("procomic/v2/logo.png"))
        assertNull(resolve(null))
    }

    @Test
    fun nonHttpsAndMalformedLogosResolveToNull() {
        assertNull(resolve("http://hijala.com/logo.png"))
        assertNull(resolve("https://hijala.com/lo go.png"))
        assertNull(resolve("logos/../secret.png"))
        assertNull(resolve("logos/" + "x".repeat(600)))
        assertNull(resolve("javascript:alert(1)"))
    }
}
