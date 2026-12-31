package com.sc.gtradio.media.rpf3

import java.util.Locale

/**
 * Gen3.1 (RPF3) in-memory library organization mode when both Base (`gen3_rpf3`) and
 * Episodic (`gen3_eflc`) folders are installed. Physical folders and `radioconf.ini` files
 * on disk are never mutated.
 */
enum class Rpf3LibraryCombineMode(val prefValue: String) {
    SEPARATED("separated"),
    COMBINED_UNIFIED("combined_unified"),
    COMBINED_SMART_SPLIT("combined_smart_split");

    companion object {
        const val PREF_KEY = "rpf3_library_combine_mode"

        fun fromPref(value: String?): Rpf3LibraryCombineMode {
            val norm = value?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return values().firstOrNull { it.prefValue == norm } ?: SEPARATED
        }
    }
}

/**
 * Content origin tag for Gen3.1 (RPF3) audio entries, DJ voice banks, and metadata lookup.
 */
enum class Rpf3ContentOrigin {
    BASE,
    EPISODIC
}

/**
 * Canonical classification of a Gen3.1 (RPF3) station key when combining Base + Episodic folders.
 */
enum class Rpf3StationCombineRole {
    BASE_ONLY,
    EPISODIC_ONLY,
    SAME_HOST_SHARED,
    DUAL_PERSONALITY_SHARED
}

/**
 * Lightweight descriptor used by the pure dial planner to build Combined Unified (22) or
 * Smart-Split (27) station lists deterministically without mutating physical groups.
 */
data class Rpf3PlannedStationSlot(
    val canonicalKey: String,
    val displayName: String,
    val role: Rpf3StationCombineRole,
    val isEpisodicSplitChannel: Boolean,
    val isDualPersonalityMerged: Boolean,
    val hasBaseSource: Boolean,
    val hasEpisodicSource: Boolean,
    val primaryOrigin: Rpf3ContentOrigin
)

/**
 * Pure-Kotlin taxonomy, dial planner, voice-bank origin isolator, and `radioconf.ini` fallback
 * resolver for Gen3.1 (RPF3) Separated, Unified Combined (22), and Smart-Split Combined (27) modes.
 */
object Rpf3CombineMode {

    // Pipe-delimited prefixes (strictly "::"-free so Tracklist/Talk "::" routing never collides)
    const val COMBINED_UNIFIED_GROUP_PREFIX = "rpf3_combined_unified|"
    const val COMBINED_SPLIT_GROUP_PREFIX = "rpf3_combined_split|"
    const val COMBINED_ID_DELIMITER = "|"

    // Extra keys carried on combined virtual MediaItems for live host/genre & read-only write-back routing
    const val EXTRA_LIVE_HOST = "live_station_host"
    const val EXTRA_LIVE_GENRE = "live_station_genre"
    const val EXTRA_ACTIVE_SUB_ERA = "active_sub_era"
    const val EXTRA_OWNING_GROUP_ID = "rpf3_owning_group_id"
    const val EXTRA_OWNING_SERIES_ID = "rpf3_owning_series_id"
    const val EXTRA_OWNING_FOLDER_URI = "rpf3_owning_folder_uri"
    const val EXTRA_OWNING_ICON_FOLDER = "rpf3_owning_icon_folder"
    const val EXTRA_OWNING_RADIOCONF_URI = "rpf3_owning_radioconf_uri"
    const val EXTRA_EPISODIC_OWNING_GROUP_ID = "rpf3_ep_owning_group_id"
    const val EXTRA_EPISODIC_OWNING_SERIES_ID = "rpf3_ep_owning_series_id"
    const val EXTRA_EPISODIC_OWNING_FOLDER_URI = "rpf3_ep_owning_folder_uri"
    const val EXTRA_EPISODIC_OWNING_ICON_FOLDER = "rpf3_ep_owning_icon_folder"
    const val EXTRA_EPISODIC_OWNING_RADIOCONF_URI = "rpf3_ep_owning_radioconf_uri"

    /**
     * 5 Same-Host shared stations — always merged in both `COMBINED_UNIFIED` and `COMBINED_SMART_SPLIT`.
     */
    val SAME_HOST_SHARED_KEYS: Set<String> = setOf(
        "radio_liberty_rock",
        "radio_k109_the_studio",
        "radio_dance_rock",
        "radio_wktt",
        "radio_lazlow"
    )

    /**
     * 5 Dual-Personality shared stations (changed host and/or genre between Base and Episodic):
     * - In `COMBINED_UNIFIED`: merged with strict per-origin voice-bank isolation and live host/genre switching.
     * - In `COMBINED_SMART_SPLIT`: split into distinct Base and `(Episodic)` channels on the same dial.
     */
    val DUAL_PERSONALITY_SHARED_KEYS: Set<String> = setOf(
        "radio_vladivostok",
        "radio_hardcore",
        "radio_dance_mix",
        "radio_beat_95",
        "radio_san_juan_sounds"
    )

    /**
     * 3 Episodic-only exclusive stations.
     */
    val EPISODIC_ONLY_KEYS: Set<String> = setOf(
        "radio_vcfm",
        "radio_ramjamfm",
        "radio_meditation"
    )

    /**
     * Normalizes any Gen3.1 archive filename or Episodic virtual key into its canonical station key.
     */
    fun canonicalStationKey(rawKey: String?): String {
        val norm = rawKey?.trim()?.lowercase(Locale.ROOT)?.removeSuffix(".rpf").orEmpty()
        return when (norm) {
            "eflc_lchc" -> "radio_hardcore"
            "eflc_beat" -> "radio_beat_95"
            "eflc_electro_choc" -> "radio_dance_mix"
            "eflc_vladivostok" -> "radio_vladivostok"
            "eflc_san_juan" -> "radio_san_juan_sounds"
            "radio_vice" -> "radio_vcfm"
            "radio_ramjam" -> "radio_ramjamfm"
            "radio_self" -> "radio_meditation"
            else -> norm
        }
    }

    fun classifyStationKey(rawKey: String?): Rpf3StationCombineRole {
        val canonical = canonicalStationKey(rawKey)
        return when (canonical) {
            in SAME_HOST_SHARED_KEYS -> Rpf3StationCombineRole.SAME_HOST_SHARED
            in DUAL_PERSONALITY_SHARED_KEYS -> Rpf3StationCombineRole.DUAL_PERSONALITY_SHARED
            in EPISODIC_ONLY_KEYS -> Rpf3StationCombineRole.EPISODIC_ONLY
            else -> Rpf3StationCombineRole.BASE_ONLY
        }
    }

    fun isSameHostShared(rawKey: String?): Boolean =
        classifyStationKey(rawKey) == Rpf3StationCombineRole.SAME_HOST_SHARED

    fun isDualPersonalityShared(rawKey: String?): Boolean =
        classifyStationKey(rawKey) == Rpf3StationCombineRole.DUAL_PERSONALITY_SHARED

    fun isEpisodicOnly(rawKey: String?): Boolean =
        classifyStationKey(rawKey) == Rpf3StationCombineRole.EPISODIC_ONLY

    /**
     * Automatically degrades to [Rpf3LibraryCombineMode.SEPARATED] whenever either the Base
     * (`gen3_rpf3`) or Episodic (`gen3_eflc`) Gen3.1 folder is not installed.
     */
    fun resolveEffectiveMode(
        requested: Rpf3LibraryCombineMode,
        hasBaseGroup: Boolean,
        hasEpisodicGroup: Boolean
    ): Rpf3LibraryCombineMode {
        if (!hasBaseGroup || !hasEpisodicGroup) {
            return Rpf3LibraryCombineMode.SEPARATED
        }
        return requested
    }

    private fun sanitizeCombinedToken(raw: String): String =
        raw.replace("::", "_")

    fun isCombinedGroupId(id: String?): Boolean {
        val v = id?.trim().orEmpty()
        return v.startsWith(COMBINED_UNIFIED_GROUP_PREFIX) ||
            v.startsWith(COMBINED_SPLIT_GROUP_PREFIX) ||
            v.startsWith("rpf3_combined_unified::") ||
            v.startsWith("rpf3_combined_split::")
    }

    fun buildCombinedGroupId(
        mode: Rpf3LibraryCombineMode,
        baseGroupId: String,
        episodicGroupId: String
    ): String {
        val prefix = when (mode) {
            Rpf3LibraryCombineMode.COMBINED_SMART_SPLIT -> COMBINED_SPLIT_GROUP_PREFIX
            else -> COMBINED_UNIFIED_GROUP_PREFIX
        }
        return "$prefix${sanitizeCombinedToken(baseGroupId)}$COMBINED_ID_DELIMITER${sanitizeCombinedToken(episodicGroupId)}"
    }

    /**
     * Builds a `::`-free virtual station mediaId for Combined Gen3.1 channels so Tracklist song
     * (`tracklist_song::<stationId>::<trackId>`) and Talk Radio episode routing never collide.
     */
    fun buildCombinedStationMediaId(
        combinedGroupId: String,
        canonicalKey: String,
        isEpisodicSplitChannel: Boolean
    ): String {
        val safeGroup = sanitizeCombinedToken(combinedGroupId)
        val safeKey = sanitizeCombinedToken(canonicalKey)
        return if (isEpisodicSplitChannel) {
            "$safeGroup$COMBINED_ID_DELIMITER$safeKey${COMBINED_ID_DELIMITER}ep"
        } else {
            "$safeGroup$COMBINED_ID_DELIMITER$safeKey"
        }
    }

    fun buildCombinedDisplayName(baseGroupName: String): String {
        val trimmed = baseGroupName.trim()
        return if (trimmed.endsWith("(Complete)", ignoreCase = true)) {
            trimmed
        } else {
            "$trimmed (Complete)"
        }
    }

    fun buildEpisodicSplitStationName(baseStationName: String): String {
        val trimmed = baseStationName.trim()
        return if (trimmed.endsWith("(Episodic)", ignoreCase = true)) {
            trimmed
        } else {
            "$trimmed (Episodic)"
        }
    }

    fun subEraForOrigin(origin: Rpf3ContentOrigin): String = when (origin) {
        Rpf3ContentOrigin.BASE -> "gen3_rpf3"
        Rpf3ContentOrigin.EPISODIC -> "gen3_eflc"
    }

    /**
     * Pure dial planner that computes the exact ordered station slots for a combined Gen3.1 dial
     * from Base (`canonicalKey -> displayName`) and Episodic (`canonicalKey -> displayName`) maps.
     */
    fun planCombinedStationDial(
        baseStationsByKey: Map<String, String>,
        episodicStationsByKey: Map<String, String>,
        mode: Rpf3LibraryCombineMode
    ): List<Rpf3PlannedStationSlot> {
        val normBase = LinkedHashMap<String, String>()
        for ((k, name) in baseStationsByKey) {
            val ck = canonicalStationKey(k)
            if (ck.isNotEmpty() && !normBase.containsKey(ck)) normBase[ck] = name
        }
        val normEp = LinkedHashMap<String, String>()
        for ((k, name) in episodicStationsByKey) {
            val ck = canonicalStationKey(k)
            if (ck.isNotEmpty() && !normEp.containsKey(ck)) normEp[ck] = name
        }

        val allKeys = LinkedHashSet<String>().apply {
            addAll(normBase.keys)
            addAll(normEp.keys)
        }

        val slots = ArrayList<Rpf3PlannedStationSlot>(allKeys.size + 5)
        for (ck in allKeys) {
            val baseName = normBase[ck]
            val epName = normEp[ck]
            val hasBase = baseName != null
            val hasEp = epName != null
            val role = classifyStationKey(ck)

            when {
                role == Rpf3StationCombineRole.DUAL_PERSONALITY_SHARED &&
                    hasBase && hasEp &&
                    mode == Rpf3LibraryCombineMode.COMBINED_SMART_SPLIT -> {
                    // Split into two distinct channels: Base + (Episodic)
                    slots.add(
                        Rpf3PlannedStationSlot(
                            canonicalKey = ck,
                            displayName = baseName,
                            role = role,
                            isEpisodicSplitChannel = false,
                            isDualPersonalityMerged = false,
                            hasBaseSource = true,
                            hasEpisodicSource = false,
                            primaryOrigin = Rpf3ContentOrigin.BASE
                        )
                    )
                    slots.add(
                        Rpf3PlannedStationSlot(
                            canonicalKey = ck,
                            displayName = buildEpisodicSplitStationName(epName),
                            role = role,
                            isEpisodicSplitChannel = true,
                            isDualPersonalityMerged = false,
                            hasBaseSource = false,
                            hasEpisodicSource = true,
                            primaryOrigin = Rpf3ContentOrigin.EPISODIC
                        )
                    )
                }

                role == Rpf3StationCombineRole.DUAL_PERSONALITY_SHARED && hasBase && hasEp -> {
                    // Unified Combined: single dual-personality merged channel with origin isolation
                    slots.add(
                        Rpf3PlannedStationSlot(
                            canonicalKey = ck,
                            displayName = baseName,
                            role = role,
                            isEpisodicSplitChannel = false,
                            isDualPersonalityMerged = true,
                            hasBaseSource = true,
                            hasEpisodicSource = true,
                            primaryOrigin = Rpf3ContentOrigin.BASE
                        )
                    )
                }

                hasBase && hasEp -> {
                    // Same-host shared station (always merged in both Combined modes)
                    slots.add(
                        Rpf3PlannedStationSlot(
                            canonicalKey = ck,
                            displayName = baseName,
                            role = role,
                            isEpisodicSplitChannel = false,
                            isDualPersonalityMerged = false,
                            hasBaseSource = true,
                            hasEpisodicSource = true,
                            primaryOrigin = Rpf3ContentOrigin.BASE
                        )
                    )
                }

                hasBase -> {
                    slots.add(
                        Rpf3PlannedStationSlot(
                            canonicalKey = ck,
                            displayName = baseName,
                            role = role,
                            isEpisodicSplitChannel = false,
                            isDualPersonalityMerged = false,
                            hasBaseSource = true,
                            hasEpisodicSource = false,
                            primaryOrigin = Rpf3ContentOrigin.BASE
                        )
                    )
                }

                hasEp -> {
                    slots.add(
                        Rpf3PlannedStationSlot(
                            canonicalKey = ck,
                            displayName = epName,
                            role = role,
                            isEpisodicSplitChannel = false,
                            isDualPersonalityMerged = false,
                            hasBaseSource = false,
                            hasEpisodicSource = true,
                            primaryOrigin = Rpf3ContentOrigin.EPISODIC
                        )
                    )
                }
            }
        }

        return slots.sortedWith(
            compareBy<Rpf3PlannedStationSlot>(
                { it.displayName.removeSuffix(" (Episodic)").lowercase(Locale.ROOT) },
                { if (it.isEpisodicSplitChannel) 1 else 0 },
                { it.canonicalKey }
            )
        )
    }

    /**
     * Strict origin filter for DJ/ID/intro/solo/to_* voice banks on dual-personality merged stations.
     * When [strictOriginIsolation] is `true`, returns ONLY clips whose origin matches [activeOrigin]
     * (never crossing Base and Episodic hosts; returns empty if none exist for that origin).
     */
    fun <T> filterVoiceCandidatesByOrigin(
        candidates: List<T>,
        activeOrigin: Rpf3ContentOrigin,
        strictOriginIsolation: Boolean,
        originOf: (T) -> Rpf3ContentOrigin
    ): List<T> {
        if (!strictOriginIsolation) return candidates
        return candidates.filter { originOf(it) == activeOrigin }
    }

    /**
     * Combined `radioconf.ini` series card logo priority: Base -> fallback Episodic.
     */
    fun resolveCombinedSeriesLogoUri(
        baseLogoUri: String?,
        episodicLogoUri: String?
    ): String? {
        return baseLogoUri?.takeIf { it.isNotBlank() }
            ?: episodicLogoUri?.takeIf { it.isNotBlank() }
    }

    /**
     * Combined `radioconf.ini` station icon priority:
     * - Base-only station -> Base `radioconf.ini`
     * - Episodic-only & Smart-Split `(Episodic)` station -> Episodic `radioconf.ini` -> fallback Base `radioconf.ini`
     * - Merged shared station -> Base `radioconf.ini` -> fallback Episodic `radioconf.ini`
     */
    fun resolveCombinedStationIconUri(
        role: Rpf3StationCombineRole,
        isEpisodicSplitChannel: Boolean,
        baseIconUri: String?,
        episodicIconUri: String?
    ): String? {
        val cleanBase = baseIconUri?.takeIf { it.isNotBlank() }
        val cleanEp = episodicIconUri?.takeIf { it.isNotBlank() }
        return when {
            role == Rpf3StationCombineRole.BASE_ONLY -> cleanBase
            role == Rpf3StationCombineRole.EPISODIC_ONLY || isEpisodicSplitChannel -> cleanEp ?: cleanBase
            else -> cleanBase ?: cleanEp
        }
    }

    /**
     * Routes in-app customization edits back to the owning physical folder (`BASE` or `EPISODIC`)
     * so neither physical `radioconf.ini` is ever corrupted.
     */
    fun resolveOwningOriginForEdit(
        role: Rpf3StationCombineRole,
        isEpisodicSplitChannel: Boolean
    ): Rpf3ContentOrigin {
        return if (role == Rpf3StationCombineRole.EPISODIC_ONLY || isEpisodicSplitChannel) {
            Rpf3ContentOrigin.EPISODIC
        } else {
            Rpf3ContentOrigin.BASE
        }
    }

    /**
     * Routes any Combined Gen3.1 station or talk-show `radioconf.ini` key (including episodic talk
     * shows like `eflc_integrity`, `eflc_martin_serious`, `eflc_conspire`, episodic-only stations
     * like `radio_ramjamfm`/`radio_vcfm`/`radio_meditation`, and Smart-Split `(Episodic)` keys)
     * back to its owning physical folder (`BASE` vs. `EPISODIC`).
     */
    fun resolveOwningOriginForEntryKey(
        entryKey: String?,
        isEpisodicSplitChannel: Boolean = false
    ): Rpf3ContentOrigin {
        if (isEpisodicSplitChannel) return Rpf3ContentOrigin.EPISODIC
        val norm = entryKey?.trim()?.lowercase(Locale.ROOT)?.removeSuffix(".rpf").orEmpty()
        if (norm.startsWith("eflc_")) return Rpf3ContentOrigin.EPISODIC
        if (isEpisodicOnly(norm)) return Rpf3ContentOrigin.EPISODIC
        return Rpf3ContentOrigin.BASE
    }
}
