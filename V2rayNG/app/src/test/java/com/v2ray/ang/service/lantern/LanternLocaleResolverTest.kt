package com.v2ray.ang.service.lantern

import org.junit.Assert.assertEquals
import org.junit.Test

class LanternLocaleResolverTest {
    @Test
    fun iranianSimOverridesEnglishDeviceLocale() {
        assertEquals(
            "fa-IR",
            LanternLocaleResolver.resolve("ir", "de", "Europe/Berlin", "en-US"),
        )
    }

    @Test
    fun russianNetworkUsesRadianceRussianDnsLocale() {
        assertEquals(
            "ru-RU",
            LanternLocaleResolver.resolve(null, "RU", "Europe/Moscow", "en-US"),
        )
    }

    @Test
    fun tehranTimezoneIsOnlyFallbackWhenRadioCountryIsUnavailable() {
        assertEquals(
            "fa-IR",
            LanternLocaleResolver.resolve("", null, "Asia/Tehran", "en-US"),
        )
        assertEquals(
            "en-US",
            LanternLocaleResolver.resolve("DE", null, "Asia/Tehran", "en-US"),
        )
    }

    @Test
    fun otherRegionsKeepTheDeviceLocale() {
        assertEquals(
            "de-DE",
            LanternLocaleResolver.resolve("DE", "DE", "Europe/Berlin", "de-DE"),
        )
    }
}
