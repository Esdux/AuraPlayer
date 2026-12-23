// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

/** NetEase listening check-in transport, matching SPlayer-Next PR #43. */
enum class NeteaseScrobbleMode(val storedValue: String) {
    NCBL("ncbl"),
    LEGACY("legacy");

    companion object {
        fun fromStored(value: String?): NeteaseScrobbleMode =
            entries.firstOrNull { it.storedValue == value } ?: NCBL
    }
}
