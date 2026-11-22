package org.survos.stonecam

import android.location.Location

/**
 * A cemetery in the picker. [id] is the StoneStory geojson id (rapp-cem-…) when one exists.
 * [lat]/[lon] (rough centre) let the app pick the nearest one automatically.
 */
data class Cemetery(val name: String, val id: String = "", val lat: Double? = null, val lon: Double? = null) {
    fun metersFrom(fix: Location): Float? {
        if (lat == null || lon == null) return null
        val out = FloatArray(1)
        Location.distanceBetween(fix.latitude, fix.longitude, lat, lon, out)
        return out[0]
    }
}

/** Most-used first. Centres: geojson polygon centroids, or today's photos where there is no polygon. */
val KnownCemeteries = listOf(
    Cemetery("Sperryville Cemetery", "rapp-cem-055", 38.653116, -78.220191),
    Cemetery("Saint Peter Catholic Cemetery", "rapp-cem-051", 38.693315, -78.168324),
    Cemetery("Washington Masonic Cemetery", "", 38.71839, -78.15832),
    Cemetery("Woodville Cemetery", "", 38.6052, -78.1752),
    Cemetery("Odd Fellows Cemetery"),
)

/** Within this distance of a cemetery's centre counts as "at" it. */
const val NEARBY_METERS = 600f

fun nearestCemetery(fix: Location): Cemetery? =
    KnownCemeteries.mapNotNull { c -> c.metersFrom(fix)?.let { c to it } }
        .filter { it.second <= NEARBY_METERS }.minByOrNull { it.second }?.first
