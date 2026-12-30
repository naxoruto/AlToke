package com.metrolist.shared.utils

import com.metrolist.shared.BuildConfig

/** Sentry project that receives crash reports. Al-Toke has none, so builds hide the consent and never start Sentry. */
const val SENTRY_DSN = ""

fun isCrashReportingAvailable(appVersion: String = BuildConfig.APP_VERSION): Boolean = SENTRY_DSN.isNotEmpty() && '+' !in appVersion
