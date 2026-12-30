package com.metrolist.shared.update

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** GitHub repository whose releases update this app. Metrolist's own packages use another app ID and database. */
const val RELEASES_REPOSITORY = "naxoruto/AlToke"

/** The repository's latest stable release; GitHub excludes drafts and prereleases from `releases/latest`. */
const val LATEST_RELEASE_URL = "https://api.github.com/repos/$RELEASES_REPOSITORY/releases/latest"

@Serializable
data class LatestRelease(
    @SerialName("tag_name") val tagName: String,
    @SerialName("html_url") val htmlUrl: String,
) {
    val version: String get() = tagName.removePrefix("v")
}

private val json = Json { ignoreUnknownKeys = true }

/** Returns the latest release when it is newer than [currentVersion]. */
fun newerLatestRelease(
    responseJson: String,
    currentVersion: String,
): LatestRelease? {
    val release = json.decodeFromString<LatestRelease>(responseJson)
    val latest = ReleaseVersion.parse(release.version) ?: return null
    val current = ReleaseVersion.parse(currentVersion) ?: return null
    return release.takeIf { latest > current }
}
