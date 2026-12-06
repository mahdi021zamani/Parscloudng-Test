package com.v2ray.ang.service.lantern

import android.content.Context
import android.telephony.TelephonyManager
import java.util.Locale
import java.util.TimeZone

/**
 * Radiance selects its direct-path DNS from the locale passed at boot.
 * Follow the reference app's automatic region rule: prefer SIM/network
 * country over UI language, with Tehran timezone only as a SIM-less fallback.
 */
internal object LanternLocaleResolver {
    fun resolve(context: Context): String {
        val telephony = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val simCountry = runCatching { telephony?.simCountryIso }.getOrNull()
        val networkCountry = runCatching { telephony?.networkCountryIso }.getOrNull()
        return resolve(
            simCountryIso = simCountry,
            networkCountryIso = networkCountry,
            timezoneId = TimeZone.getDefault().id,
            deviceLocaleTag = Locale.getDefault().toLanguageTag(),
        )
    }

    internal fun resolve(
        simCountryIso: String?,
        networkCountryIso: String?,
        timezoneId: String,
        deviceLocaleTag: String,
    ): String {
        val sim = simCountryIso.normalizedCountry()
        val network = networkCountryIso.normalizedCountry()

        return when {
            sim == IRAN || network == IRAN -> "fa-IR"
            sim == RUSSIA || network == RUSSIA -> "ru-RU"
            sim == null && network == null && timezoneId == TEHRAN_TIMEZONE -> "fa-IR"
            else -> deviceLocaleTag.ifBlank { "en-US" }
        }
    }

    private fun String?.normalizedCountry(): String? =
        this?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

    private const val IRAN = "IR"
    private const val RUSSIA = "RU"
    private const val TEHRAN_TIMEZONE = "Asia/Tehran"
}
