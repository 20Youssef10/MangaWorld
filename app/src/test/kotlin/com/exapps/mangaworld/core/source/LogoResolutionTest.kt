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

    @Test
    fun nonHttpsAndMalformedLogosResolveToNull() {
        assertNull(resolve("http://hijala.com/logo.png"))
        assertNull(resolve("https://hijala.com/lo go.png"))
        assertNull(resolve("logos/../secret.png"))
        assertNull(resolve("logos/" + "x".repeat(600)))
        assertNull(resolve("javascript:alert(1)"))
    }
}
