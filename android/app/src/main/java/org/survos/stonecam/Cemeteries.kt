package org.survos.stonecam

/** A cemetery in the picker. [id] is the StoneStory geojson id (rapp-cem-…) when one exists. */
data class Cemetery(val name: String, val id: String = "")

/** Most-used first (by photos taken so far), then the ones Tac asked for by name. */
val KnownCemeteries = listOf(
    Cemetery("Sperryville Cemetery", "rapp-cem-055"),
    Cemetery("Saint Peter Catholic Cemetery", "rapp-cem-051"),
    Cemetery("Washington Masonic Cemetery"),
    Cemetery("Woodville Cemetery"),
    Cemetery("Odd Fellows Cemetery"),
)
