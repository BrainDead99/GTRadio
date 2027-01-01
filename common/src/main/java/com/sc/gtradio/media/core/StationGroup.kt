package com.sc.gtradio.media.core
import com.sc.gtradio.media.gen1.*
import com.sc.gtradio.media.gen2.*
import com.sc.gtradio.media.rpf3.*
import com.sc.gtradio.media.rpf7.*
import com.sc.gtradio.media.rpf9.*
import com.sc.gtradio.media.artwork.*


import java.util.Locale
import java.util.UUID

import com.sc.gtradio.media.GTRadioPlayer

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.documentfile.provider.DocumentFile
import androidx.preference.PreferenceManager
import com.sc.gtradio.common.DynamicThemeManager
import com.sc.gtradio.common.FileUtils
import com.sc.gtradio.common.FileUtils.listSimpleFiles
import com.sc.gtradio.common.GTRadioLogger
import com.sc.gtradio.common.SimpleFileInfo
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader

class StationGroup private constructor(
    val folderDoc: DocumentFile,
    private val context: Context,
    private val skipScan: Boolean,
    private val deferColdRpf9: Boolean = false
) {
    constructor(folderDoc: DocumentFile, context: Context) : this(folderDoc, context, false, false)

    lateinit var mediaItem: MediaItem
    var stationList: ArrayList<MediaItem> = ArrayList()
    var generation: Int = -1
    var groupName: String = ""
    var seriesSubEra: String = ""
        internal set
    var canonicalSeriesId: String = ""
        internal set
    internal var upstreamJsonName: String? = null
    internal var baseDisplayName: String = ""
    var customDisplayName: String? = null
        internal set
    var radioConfSeriesLogoUri: Uri? = null
        internal set
    internal val radioConfIconUris = HashMap<String, Uri>()
    var radioConfUri: Uri? = null
        internal set
    var radioConfIconFolder: String = RadioConfIni.DEFAULT_ICON_FOLDER
        internal set
    internal var folderAutoLogoUri: Uri? = null

    @Volatile var isIndexing: Boolean = false
        internal set
    @Volatile internal var rpf9IndexDeferred: Deferred<Rpf9SeriesIndex?>? = null
    private var pendingRpf9ScanFiles: Array<SimpleFileInfo>? = null
    private val rpf9IndexingLock = Any()

    var isGen1RawGroup: Boolean = false
        internal set
    internal val gen1StationFiles = HashMap<String, SimpleFileInfo>()
    internal var gen1GameCode: Int = 0

    var isRpf3Group: Boolean = false
        internal set
    var isCombinedVirtualGroup: Boolean = false
        internal set
    internal var rpf3CombineMode: Rpf3LibraryCombineMode = Rpf3LibraryCombineMode.SEPARATED
    internal var combinedBaseGroup: StationGroup? = null
    internal var combinedEpisodicGroup: StationGroup? = null
    internal val rpf3StationArchives = HashMap<String, Rpf3Archive>()
    internal val rpf3StationKeys = HashMap<String, String>()
    internal val rpf3CombinedSpecs = HashMap<String, Rpf3CombinedStationSpec>()
    internal var rpf3ExtraTracksArchive: Rpf3Archive? = null
    internal var rpf3Ep1SfxArchive: Rpf3Archive? = null
    internal var rpf3Ep2SfxArchive: Rpf3Archive? = null
    internal var rpf3AmbientStreamsArchive: Rpf3Archive? = null
    internal var rpf3LoadingArchive: Rpf3Archive? = null
    internal var rpf3AdvertsArchive: Rpf3Archive? = null
    internal var rpf3NewsArchive: Rpf3Archive? = null
    internal var rpf3WeatherArchive: Rpf3Archive? = null
    internal var rpf3ExtraAdvertsArchives: List<Rpf3Archive> = emptyList()
    internal var rpf3ExtraNewsArchives: List<Rpf3Archive> = emptyList()
    internal var rpf3ExtraWeatherArchives: List<Rpf3Archive> = emptyList()

    var isRpf7Group: Boolean = false
        internal set
    internal val rpf7StationArchives = HashMap<String, Rpf7Archive>()
    internal val rpf7StationKeys = HashMap<String, String>()
    internal var rpf7AdvertsArchive: Rpf7Archive? = null
    internal var rpf7NewsArchive: Rpf7Archive? = null
    internal var rpf7VenueSources: List<Rpf7ArchiveSource> = emptyList()
    @Volatile internal var rpf7VenueArchive: Rpf7Archive? = null

    var isRpf9Group: Boolean = false
        internal set
    internal var rpf9AudioUri: Uri? = null
    internal var rpf9DataUri: Uri? = null
    internal var rpf9ArchiveSource: Rpf9ArchiveSource? = null
    @Volatile internal var rpf9SeriesIndex: Rpf9SeriesIndex? = null
    internal val rpf9StationHashes = HashMap<String, Int>()
    internal var cachedFolderFingerprint: String = ""
    var mediaId: String = ""
    var isValid: Boolean = true
    var isGen2RawGroup: Boolean = false
    var rawContainerType: Gen2ContainerType? = null
    internal val rawStreamUris = HashMap<String, Uri>()
    private val archiveCache = HashMap<String, Gen2StreamArchive>()

    internal data class Rpf7DlcSourceSpec(
        val looseFolderName: String,
        val packNames: List<String>,
        val rpfFileNames: List<String>,
        val innerDirFilter: String,
        val allowedEntryNames: Set<String>? = null,
        val entryNamePrefixOnCollision: String? = null
    )

    internal data class Rpf7DlcDescriptor(
        val stationKey: String,
        val orderIndex: Int,
        val sources: List<Rpf7DlcSourceSpec>
    )

    private data class DetectedRpf7DlcStation(
        val descriptor: Rpf7DlcDescriptor,
        val resolvedSources: List<Rpf7ArchiveSource>
    )

    companion object {
        private val IFRUIT_ALLOWED_ENTRIES = setOf(
            "act_up.awc", "aliens.awc", "back_to_basics_floating_points_remix.awc", "bop.awc",
            "cash_shit.awc", "crime_pays.awc", "dance_in_the_water.awc", "everything_she_wants.awc",
            "greaze_mode.awc", "highest_in_the_room.awc", "hot_remix.awc", "hundred_k_on_a_coupe.awc",
            "i_need.awc", "killin_dem.awc", "kiss_and_tell.awc", "kitchen_kings.awc",
            "knock_your_block_off.awc", "money_in_the_bank.awc", "must_be.awc", "numb_numb_juice.awc",
            "opotoyi.awc", "original_format.awc", "pattern_chanel.awc", "pop_star.awc",
            "tbd.awc", "w.awc", "wings.awc", "with_the_thing.awc",
            "generic_id_*", "takeover_id_*", "custom_djsolo_*", "djsolo_*", "takeover_djsolo_*",
            "intro.awc", "time.awc"
        )

        private val KULT_MUSIC_ALLOWED_ENTRIES = setOf(
            "age_of_consent.awc", "alien_crime_lord.awc", "baby_i_love_you_so.awc", "cycle.awc",
            "deep.awc", "down_on_the_street.awc", "drab_measure.awc", "eisbar.awc",
            "faceless.awc", "four_shadows.awc", "girls_and_boys.awc", "going_back_to_cali.awc",
            "hard_to_explain.awc", "human_fly.awc", "its_yours.awc", "lft_me_lonely.awc",
            "liebe_auf_den_ersten_blick.awc", "many_tears_ago.awc", "nightclubbing.awc", "on_the_level.awc",
            "pool_song.awc", "raga_madhuvanti.awc", "rock_and_roll.awc", "shes_lost_control.awc",
            "so_it_goes.awc", "tainted_love.awc", "take_down_the_house.awc", "the_adults_are_talking.awc",
            "this_is_the_day.awc", "time_bomb.awc", "too_much_money.awc", "tv_casualty.awc",
            "typical_girls.awc", "where_no_eagles_fly.awc",
            "id_*", "djsolo_*", "kult_ad*"
        )

        private val MOTOMAMI_ALLOWED_ENTRIES = setOf(
            "100_dissin.awc", "418.awc", "a_pale.awc", "algo_como_tu.awc", "bank_robber.awc",
            "body_so_good.awc", "bounce_n_break.awc", "bunny_rider.awc", "calle_luna.awc",
            "con_altura.awc", "contigo.awc", "dipra.awc", "dominicana.awc", "dos_locos.awc",
            "duro.awc", "klk.awc", "la_fama.awc", "linda.awc", "machote.awc",
            "mi_coranzoncito.awc", "mi_nombre.awc", "mystery_love.awc", "nubes.awc",
            "rockstar_made.awc", "salgo_calle.awc", "snap_and_roll.awc", "stress.awc",
            "tukuntazo.awc", "tumbando_fronte.awc", "vamos_disco.awc", "volando_voy.awc",
            "where_heart_is.awc", "xulita.awc",
            "moto_ident_*", "motomami_dj_solo_*",
            "motomami_intro.awc", "motomami_general.awc"
        )

        private val WCC_EXPANSION_ALLOWED_ENTRIES = buildSet {
            addAll(
                listOf(
                    "addictive.awc", "california_love_single.awc", "cant_c_me_radio.awc",
                    "family_affair.awc", "hello.awc", "in_da_club.awc", "jayz_trouble.awc",
                    "keep_their_heads_ringin.awc", "lil_ghetto_boy.awc", "nas_is_coming.awc",
                    "next_episode.awc", "no_diggity.awc", "outta_control.awc",
                    "papa_lil_soldier.awc", "shit_hits_the_fan.awc", "u_better_recognize.awc",
                    "xxplosive.awc",
                    "dj_mono_solo_launch_*", "dj_mono_solo_post_launch_*",
                    "intro.awc", "dd_general.awc", "pl_general.awc"
                )
            )
            for (i in 1..25) {
                add(String.format(Locale.ROOT, "id_%02d.awc", i))
            }
        }

        private val RLS_EXPANSION_ALLOWED_ENTRIES = setOf(
            "a_vibe.awc", "big_fish.awc", "big_subwoofer.awc", "blue_cheese.awc",
            "chrome_hearts.awc", "coochie.awc", "feed_dope.awc", "flex.awc",
            "go_live.awc", "hoppin_out.awc", "kung_fu.awc", "lemonhead.awc",
            "lockjaw.awc", "low_life.awc", "miami_vice.awc", "my_type.awc",
            "pick_the_phone_up.awc", "plain_jane.awc", "ski.awc", "so_fancy.awc",
            "stir_fry.awc", "the_box.awc", "what_a_life.awc", "wow_freestyle.awc",
            "xl.awc", "zeze.awc",
            "dj_mono_solo_rls_*",
            "hiphop_new_intro.awc", "hiphop_new_dd_general.awc", "hiphop_new_pl_general.awc"
        )

        internal val RPF7_DLC_REGISTRY = listOf(
            Rpf7DlcDescriptor(
                stationKey = "radio_20_thelab.rpf",
                orderIndex = 20,
                sources = listOf(
                    Rpf7DlcSourceSpec(
                        looseFolderName = "dlc_thelab",
                        packNames = listOf("patchday3ng"),
                        rpfFileNames = listOf("dlc.rpf"),
                        innerDirFilter = "x64/audio/sfx/dlc_thelab",
                        allowedEntryNames = setOf("lab_p1.awc", "lab_p2.awc")
                    )
                )
            ),
            Rpf7DlcDescriptor(
                stationKey = "radio_21_dlc_xm17.rpf",
                orderIndex = 21,
                sources = listOf(
                    Rpf7DlcSourceSpec(
                        looseFolderName = "dlc_christmas2017",
                        packNames = listOf("mpchristmas2017"),
                        rpfFileNames = listOf("dlc.rpf"),
                        innerDirFilter = "x64/audio/sfx/dlc_christmas2017",
                        allowedEntryNames = setOf("radio_xm17_p1.awc", "radio_xm17_p2.awc", "radio_xm17_p3.awc")
                    )
                )
            ),
            Rpf7DlcDescriptor(
                stationKey = "radio_22_dlc_battle_mix1_radio.rpf",
                orderIndex = 22,
                sources = listOf(
                    Rpf7DlcSourceSpec(
                        looseFolderName = "dlc_battle_music",
                        packNames = listOf("mpbattle"),
                        rpfFileNames = listOf("dlc.rpf", "dlc1.rpf"),
                        innerDirFilter = "x64/audio/sfx/dlc_battle_music",
                        allowedEntryNames = setOf(
                            "battle_mix1_radio_01.awc", "battle_mix1_radio_02.awc", "battle_mix1_radio_03.awc",
                            "battle_mix2_radio_01.awc", "battle_mix2_radio_02.awc", "battle_mix2_radio_03.awc",
                            "battle_mix3_radio_01.awc", "battle_mix3_radio_02.awc", "battle_mix3_radio_03.awc",
                            "battle_mix4_radio_01.awc", "battle_mix4_radio_02.awc", "battle_mix4_radio_03.awc"
                        )
                    )
                )
            ),
            Rpf7DlcDescriptor(
                stationKey = "radio_23_dlc_xm19_radio.rpf",
                orderIndex = 23,
                sources = listOf(
                    Rpf7DlcSourceSpec(
                        looseFolderName = "dlc_heist3",
                        packNames = listOf("mpheist3"),
                        rpfFileNames = listOf("dlc.rpf"),
                        innerDirFilter = "x64/audio/sfx/dlc_heist3",
                        allowedEntryNames = IFRUIT_ALLOWED_ENTRIES
                    )
                )
            ),
            Rpf7DlcDescriptor(
                stationKey = "radio_27_dlc_prhei4.rpf",
                orderIndex = 27,
                sources = listOf(
                    Rpf7DlcSourceSpec(
                        looseFolderName = "dlc_hei4_music",
                        packNames = listOf("mpheist4"),
                        rpfFileNames = listOf("dlc1.rpf"),
                        innerDirFilter = "x64/audio/sfx/dlc_hei4_music",
                        allowedEntryNames = setOf(
                            "hei4_still_slipping_p1.awc", "hei4_still_slipping_p2.awc",
                            "hei4_still_slipping_p3.awc", "hei4_still_slipping_p4.awc"
                        )
                    )
                )
            ),
            Rpf7DlcDescriptor(
                stationKey = "radio_34_dlc_hei4_kult.rpf",
                orderIndex = 34,
                sources = listOf(
                    // Priority 1: 48 kHz Codec 7 MP3 voice banks in dlc_hei4/
                    Rpf7DlcSourceSpec(
                        looseFolderName = "dlc_hei4",
                        packNames = listOf("mpheist4"),
                        rpfFileNames = listOf("dlc.rpf"),
                        innerDirFilter = "x64/audio/sfx/dlc_hei4",
                        allowedEntryNames = setOf("general.awc", "intro.awc", "time.awc")
                    ),
                    // Priority 2 & 3: songs, IDs, solos & horoscope ads in dlc_hei4_music/ (excluding duplicate intro.awc)
                    Rpf7DlcSourceSpec(
                        looseFolderName = "dlc_hei4_music",
                        packNames = listOf("mpheist4"),
                        rpfFileNames = listOf("dlc.rpf", "dlc1.rpf"),
                        innerDirFilter = "x64/audio/sfx/dlc_hei4_music",
                        allowedEntryNames = KULT_MUSIC_ALLOWED_ENTRIES
                    )
                )
            ),
            Rpf7DlcDescriptor(
                stationKey = "radio_35_dlc_hei4_mlr.rpf",
                orderIndex = 35,
                sources = listOf(
                    Rpf7DlcSourceSpec(
                        looseFolderName = "dlc_hei4_music",
                        packNames = listOf("mpheist4"),
                        rpfFileNames = listOf("dlc.rpf"),
                        innerDirFilter = "x64/audio/sfx/dlc_hei4_music",
                        allowedEntryNames = setOf(
                            "hei4_mlr_km_beach_p1.awc", "hei4_mlr_km_beach_p2.awc", "hei4_mlr_km_beach_p3.awc", "hei4_mlr_km_beach_p4.awc",
                            "hei4_mlr_km_club_p1.awc", "hei4_mlr_km_club_p2.awc", "hei4_mlr_km_club_p3.awc", "hei4_mlr_km_club_p4.awc",
                            "hei4_mlr_mm_p1.awc", "hei4_mlr_mm_p2.awc", "hei4_mlr_mm_p3.awc", "hei4_mlr_mm_p4.awc",
                            "hei4_mlr_pt_p1.awc", "hei4_mlr_pt_p2.awc", "hei4_mlr_pt_p3.awc"
                        )
                    )
                )
            ),
            Rpf7DlcDescriptor(
                stationKey = "radio_36_audioplayer.rpf",
                orderIndex = 36,
                sources = listOf(
                    Rpf7DlcSourceSpec(
                        looseFolderName = "dlc_tuner_music",
                        packNames = listOf("mptuner"),
                        rpfFileNames = listOf("dlc.rpf"),
                        innerDirFilter = "x64/audio/sfx/dlc_tuner_music",
                        allowedEntryNames = setOf(
                            "tuner_ap_mix1_p1.awc", "tuner_ap_mix1_p2.awc", "tuner_ap_mix1_p3.awc", "tuner_ap_mix1_p4.awc", "tuner_ap_mix1_p5.awc",
                            "tuner_ap_mix2_p1.awc", "tuner_ap_mix2_p2.awc", "tuner_ap_mix2_p3.awc",
                            "tuner_ap_mix3_p1.awc", "tuner_ap_mix3_p2.awc", "tuner_ap_mix3_p3.awc", "tuner_ap_mix3_p4.awc"
                        )
                    ),
                    Rpf7DlcSourceSpec(
                        looseFolderName = "dlc_security_music",
                        packNames = listOf("mpsecurity"),
                        rpfFileNames = listOf("dlc.rpf", "dlc1.rpf"),
                        innerDirFilter = "x64/audio/sfx/dlc_security_music",
                        allowedEntryNames = setOf(
                            "ap_dre_black_privilege.awc", "ap_dre_diamond_mind.awc",
                            "ap_dre_eta.awc", "ap_dre_fallin_up.awc",
                            "ap_dre_gospel.awc", "ap_dre_the_scenic_route.awc",
                            "nez_you_wanna.awc", "schoolboy_lets_get_it.awc"
                        )
                    ),
                    Rpf7DlcSourceSpec(
                        looseFolderName = "dlc_23_2",
                        packNames = listOf("mp2023_02"),
                        rpfFileNames = listOf("dlc.rpf", "dlc1.rpf"),
                        innerDirFilter = "x64/audio/sfx/dlc_23_2",
                        allowedEntryNames = setOf("ap_23_2_df_mix_1.awc")
                    )
                )
            ),
            Rpf7DlcDescriptor(
                stationKey = "radio_37_motomami.rpf",
                orderIndex = 37,
                sources = listOf(
                    Rpf7DlcSourceSpec(
                        looseFolderName = "dlc_security_music",
                        packNames = listOf("mpsecurity"),
                        rpfFileNames = listOf("dlc.rpf", "dlc1.rpf"),
                        innerDirFilter = "x64/audio/sfx/dlc_security_music",
                        allowedEntryNames = MOTOMAMI_ALLOWED_ENTRIES
                    )
                )
            )
        )

        internal val RPF7_BASE_EXPANSIONS: Map<String, List<Rpf7DlcSourceSpec>> = mapOf(
            "radio_14_dance_02.rpf" to listOf(
                Rpf7DlcSourceSpec(
                    looseFolderName = "dlc_hei4_music",
                    packNames = listOf("mpheist4"),
                    rpfFileNames = listOf("dlc.rpf"),
                    innerDirFilter = "x64/audio/sfx/dlc_hei4_music",
                    allowedEntryNames = setOf("flylo_island_update_part_1.awc", "flylo_island_update_part_2.awc")
                )
            ),
            "radio_13_jazz.rpf" to listOf(
                Rpf7DlcSourceSpec(
                    looseFolderName = "dlc_hei4_music",
                    packNames = listOf("mpheist4"),
                    rpfFileNames = listOf("dlc1.rpf"),
                    innerDirFilter = "x64/audio/sfx/dlc_hei4_music",
                    allowedEntryNames = setOf(
                        "wwfm_island_update_part_1.awc", "wwfm_island_update_part_2.awc",
                        "wwfm_island_update_part_3.awc", "wwfm_island_update_part_4.awc",
                        "wwfm_island_update_part_5.awc"
                    )
                )
            ),
            "radio_09_hiphop_old.rpf" to listOf(
                Rpf7DlcSourceSpec(
                    looseFolderName = "dlc_security_music",
                    packNames = listOf("mpsecurity"),
                    rpfFileNames = listOf("dlc.rpf", "dlc1.rpf"),
                    innerDirFilter = "x64/audio/sfx/dlc_security_music",
                    allowedEntryNames = WCC_EXPANSION_ALLOWED_ENTRIES,
                    entryNamePrefixOnCollision = "dlc_sec_"
                ),
                Rpf7DlcSourceSpec(
                    looseFolderName = "dlc_23_2",
                    packNames = listOf("mp2023_02"),
                    rpfFileNames = listOf("dlc.rpf", "dlc1.rpf"),
                    innerDirFilter = "x64/audio/sfx/dlc_23_2",
                    allowedEntryNames = setOf("dj_mono_solo_dlc_23_2_01.awc", "intro_10y.awc"),
                    entryNamePrefixOnCollision = "dlc_23_2_"
                )
            ),
            "radio_03_hiphop_new.rpf" to listOf(
                Rpf7DlcSourceSpec(
                    looseFolderName = "dlc_security_music",
                    packNames = listOf("mpsecurity"),
                    rpfFileNames = listOf("dlc.rpf", "dlc1.rpf"),
                    innerDirFilter = "x64/audio/sfx/dlc_security_music",
                    allowedEntryNames = RLS_EXPANSION_ALLOWED_ENTRIES
                )
            )
        )

        private fun matchesAllowedPattern(nameLower: String, patterns: Set<String>?): Boolean {
            if (patterns.isNullOrEmpty()) return true
            for (raw in patterns) {
                val p = raw.trim().lowercase(Locale.ROOT)
                if (p.isEmpty()) continue
                if (p.endsWith("*")) {
                    val prefix = p.removeSuffix("*")
                    if (prefix.isNotEmpty() && nameLower.startsWith(prefix)) return true
                } else if (nameLower == p) {
                    return true
                }
            }
            return false
        }
        private val DLC_CONTAINER_DIRS = setOf("dlcpacks", "dlc_raw")
        private val RPF7_KNOWN_DROPIN_SUBDIRS = setOf(
            "dlc_heist3", "dlc_vinewood", "dlc_lp", "prologue",
            "dlc_battle_music", "dlc_tuner_music", "dlc_23_2"
        )
        private val RPF7_VENUE_SUBFOLDER_PACKS: Map<String, Triple<List<String>, List<String>, String>> = linkedMapOf(
            "dlc_heist3" to Triple(listOf("mpheist3"), listOf("dlc.rpf"), "x64/audio/sfx/dlc_heist3"),
            "dlc_tuner_music" to Triple(listOf("mptuner"), listOf("dlc.rpf"), "x64/audio/sfx/dlc_tuner_music"),
            "dlc_vinewood" to Triple(listOf("mpvinewood"), listOf("dlc.rpf"), "x64/audio/sfx/dlc_vinewood"),
            "dlc_lp" to Triple(listOf("dlc_lp"), listOf("dlc.rpf", "dlc_lp.rpf"), "x64/audio/sfx/dlc_lp"),
            "prologue" to Triple(listOf("prologue"), listOf("prologue.rpf"), ""),
            "dlc_battle_music" to Triple(listOf("mpbattle"), listOf("dlc1.rpf", "dlc.rpf"), "x64/audio/sfx/dlc_battle_music")
        )
        private val GEN2_STREAM_CODES = setOf("CH", "CO", "CR", "DS", "HC", "MH", "MR", "NJ", "RE", "RG", "TK", "ADVERTS")
        private val SKIP_DIRS = setOf(
            "SFX", "CONFIG", "ANIM", "TEXT", "MODELS", "DATA", "MOVIES",
            "DYNAMIC THEME", "HD RADIO ICONS", "BACKGROUND", "BACKGROUNDS",
            "FONT", "FONTS", "ICON", "ICONS", "SOUNDS", "SOUND",
            "SONGS", "DJ CHATTER", "ANNOUNCER", "IDS", "ADVERTS", "WEATHER",
            "MORNING", "EVENING", "NIGHT", "OTHER", "FOG", "RAIN", "STORM", "SUN"
        )

        private val SERIES_LOGO_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "bmp")
        private val GENERIC_SUBFOLDER_NAMES = setOf("audio", "streams", "sfx", "pc", "data", "radio")
        private val PLATFORM_SUFFIX_REGEX = Regex(
            """\s*\((?:pc|mobile|android|ios|handheld|console|[a-z]{2,3}\d?)\)\s*""",
            RegexOption.IGNORE_CASE
        )
        private val ENGINE_SUFFIX_REGEX = Regex(
            """(?:[\s_\-]+)?(?:gtradio(?:[\s_\-]+gen\d+(?:\.\d+)?)?|rpf[379]|gen\d+(?:\.\d+)?)$""",
            RegexOption.IGNORE_CASE
        )

        /**
         * Derives a clean, user-friendly series display name from a folder name across all
         * generations: replaces underscores, strips platform parentheticals (`(PC)`, `(Mobile)`,
         * short platform codes) and trailing engine/format tags (`_GTRadio_Gen3`, `_RPF9`, etc.),
         * and falls back cleanly if the folder name is blank or a generic container (`audio`, `streams`).
         */
        fun cleanFolderDisplayName(rawFolderName: String?, fallbackName: String): String {
            val raw = rawFolderName?.trim().orEmpty()
            if (raw.isEmpty() || raw.lowercase(Locale.ROOT) in GENERIC_SUBFOLDER_NAMES) {
                return fallbackName
            }
            var cleaned = PLATFORM_SUFFIX_REGEX.replace(raw, " ")
            // Strip repeated trailing engine tags (e.g., `MySeries_GTRadio_Gen3` -> `MySeries`)
            repeat(2) {
                val stripped = ENGINE_SUFFIX_REGEX.replace(cleaned.trim(), "").trim()
                if (stripped.isNotEmpty()) {
                    cleaned = stripped
                }
            }
            cleaned = cleaned
                .replace('_', ' ')
                .replace(Regex("""\s+"""), " ")
                .trim(' ', '-', '_')
            return if (cleaned.isEmpty() || cleaned.lowercase(Locale.ROOT) in GENERIC_SUBFOLDER_NAMES) {
                fallbackName
            } else {
                cleaned
            }
        }

        private fun isSeriesLogoImage(file: SimpleFileInfo): Boolean {
            if (file.isDirectory) return false
            val ext = file.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return ext in SERIES_LOGO_EXTENSIONS
        }

        internal fun findFolderLogoUri(files: Array<SimpleFileInfo>): Uri? {
            var exactLogo: Uri? = null
            var seriesLogo: Uri? = null
            var containsLogo: Uri? = null
            for (f in files) {
                if (!isSeriesLogoImage(f)) continue
                val stem = f.name.substringBeforeLast('.').lowercase(Locale.ROOT)
                when {
                    stem == "logo" -> if (exactLogo == null) exactLogo = f.uri
                    stem == "series_logo" || stem == "group_logo" -> if (seriesLogo == null) seriesLogo = f.uri
                    stem.contains("logo") -> if (containsLogo == null) containsLogo = f.uri
                }
            }
            return exactLogo ?: seriesLogo ?: containsLogo
        }

        private fun isGroupDiscoverable(candidate: StationGroup): Boolean {
            return candidate.generation in 1..4 && (candidate.stationList.isNotEmpty() || candidate.isIndexing)
        }

        /**
         * Non-blocking progressive root scan used on fresh install / cache miss.
         * Runs lightweight folder signature detection in parallel (`limitedParallelism(3)`),
         * emits fast series immediately via [onGroupDiscovered], and emits a placeholder card
         * for uncached RPF9 archives while indexing them asynchronously via [onGroupUpdated].
         */
        @OptIn(ExperimentalCoroutinesApi::class)
        suspend fun scanRootDirectoryProgressive(
            rootDoc: DocumentFile?,
            context: Context,
            scope: CoroutineScope,
            onGroupDiscovered: suspend (StationGroup) -> Unit,
            onGroupUpdated: suspend (StationGroup) -> Unit
        ): ArrayList<StationGroup> {
            GTRadioLogger.init(context)
            val scanStart = System.currentTimeMillis()
            val results = ArrayList<StationGroup>()
            if (rootDoc == null || !rootDoc.isDirectory) {
                GTRadioLogger.log("scanRootDirectoryProgressive: rootDoc is null or not a directory (${rootDoc?.uri})")
                return results
            }

            GTRadioLogger.log("scanRootDirectoryProgressive: Starting progressive scan at '${rootDoc.name}'")

            val rootChildren = withContext(Dispatchers.IO) {
                try {
                    rootDoc.listFiles().filter { it.isDirectory }
                } catch (e: Exception) {
                    GTRadioLogger.log("scanRootDirectoryProgressive: Failed listing children of '${rootDoc.name}'", e)
                    emptyList()
                }
            }

            val audioDir = rootChildren.firstOrNull { it.name.equals("Audio", ignoreCase = true) }
            val candidatesToScan: List<DocumentFile>
            val recursiveFallback: Boolean
            if (audioDir != null) {
                GTRadioLogger.log("scanRootDirectoryProgressive: Found direct 'Audio' directory, scanning children in parallel")
                candidatesToScan = withContext(Dispatchers.IO) {
                    try {
                        audioDir.listFiles().filter { child ->
                            if (!child.isDirectory) return@filter false
                            val cName = (child.name ?: "").uppercase(Locale.ROOT)
                            !cName.startsWith(".") && cName !in SKIP_DIRS
                        }
                    } catch (e: Exception) {
                        GTRadioLogger.log("scanRootDirectoryProgressive: Failed listing Audio children", e)
                        emptyList()
                    }
                }
                recursiveFallback = false
            } else {
                val rootCandidate = withContext(Dispatchers.IO) {
                    StationGroup(rootDoc, context, skipScan = false, deferColdRpf9 = true)
                }
                if (isGroupDiscoverable(rootCandidate)) {
                    results.add(rootCandidate)
                    onGroupDiscovered(rootCandidate)
                    if (rootCandidate.isIndexing) {
                        rootCandidate.startRpf9IndexingAsync(scope, onGroupUpdated)
                    }
                    GTRadioLogger.log("scanRootDirectoryProgressive: Root itself is valid group '${rootCandidate.groupName}' in ${System.currentTimeMillis() - scanStart}ms")
                    return results
                }
                candidatesToScan = rootChildren.filter { child ->
                    val cName = (child.name ?: "").uppercase(Locale.ROOT)
                    !cName.startsWith(".") && cName !in SKIP_DIRS
                }
                recursiveFallback = true
            }

            val resultsLock = Any()
            val scanDispatcher = Dispatchers.IO.limitedParallelism(3)
            coroutineScope {
                val jobs = candidatesToScan.map { child ->
                    async(scanDispatcher) {
                        val found = ArrayList<StationGroup>()
                        val direct = StationGroup(child, context, skipScan = false, deferColdRpf9 = true)
                        if (isGroupDiscoverable(direct)) {
                            found.add(direct)
                        } else if (!recursiveFallback) {
                            val subDirs = try {
                                child.listFiles().filter { it.isDirectory }
                            } catch (_: Exception) {
                                emptyList()
                            }
                            val hasAudioOrStreams = subDirs.any {
                                val sName = it.name?.uppercase(Locale.ROOT) ?: ""
                                sName == "AUDIO" || sName == "STREAMS"
                            }
                            if (hasAudioOrStreams) {
                                for (sub in subDirs) {
                                    val sName = (sub.name ?: "").uppercase(Locale.ROOT)
                                    if (sName.startsWith(".") || sName in SKIP_DIRS) continue
                                    if (sName == "AUDIO" || sName == "STREAMS") {
                                        val subCand = StationGroup(sub, context, skipScan = false, deferColdRpf9 = true)
                                        if (isGroupDiscoverable(subCand)) {
                                            found.add(subCand)
                                        } else if (sName == "AUDIO") {
                                            val subStreams = try {
                                                sub.listFiles().find { it.isDirectory && it.name?.equals("streams", ignoreCase = true) == true }
                                            } catch (_: Exception) { null }
                                            if (subStreams != null) {
                                                val streamsCand = StationGroup(subStreams, context, skipScan = false, deferColdRpf9 = true)
                                                if (isGroupDiscoverable(streamsCand)) {
                                                    found.add(streamsCand)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            // Depth 2 fallback for non-Audio root layouts
                            val subDirs = try {
                                child.listFiles().filter { it.isDirectory }
                            } catch (_: Exception) {
                                emptyList()
                            }
                            for (sub in subDirs) {
                                val sName = (sub.name ?: "").uppercase(Locale.ROOT)
                                if (sName.startsWith(".") || sName in SKIP_DIRS) continue
                                val subCand = StationGroup(sub, context, skipScan = false, deferColdRpf9 = true)
                                if (isGroupDiscoverable(subCand)) {
                                    found.add(subCand)
                                }
                            }
                        }

                        for (g in found) {
                            synchronized(resultsLock) {
                                results.add(g)
                            }
                            onGroupDiscovered(g)
                            if (g.isIndexing) {
                                g.startRpf9IndexingAsync(scope, onGroupUpdated)
                            }
                        }
                    }
                }
                jobs.awaitAll()
            }

            results.sortBy { it.groupName }
            GTRadioLogger.log(
                "scanRootDirectoryProgressive: Initial discovery finished in ${System.currentTimeMillis() - scanStart}ms, " +
                    "found ${results.size} group(s) (indexing=${results.count { it.isIndexing }})"
            )
            return results
        }

        fun scanRootDirectory(rootDoc: DocumentFile?, context: Context): ArrayList<StationGroup> {
            GTRadioLogger.init(context)
            val scanStart = System.currentTimeMillis()
            val threadName = Thread.currentThread().name
            val results = ArrayList<StationGroup>()
            if (rootDoc == null || !rootDoc.isDirectory) {
                GTRadioLogger.log("scanRootDirectory: rootDoc is null or not a directory (${rootDoc?.uri})")
                return results
            }

            GTRadioLogger.log("scanRootDirectory: Starting scan at '${rootDoc.name}' (${rootDoc.uri})")

            val rootChildren = try {
                rootDoc.listFiles().filter { it.isDirectory }
            } catch (e: Exception) {
                GTRadioLogger.log("scanRootDirectory: Failed listing children of '${rootDoc.name}'", e)
                emptyList()
            }

            val audioDir = rootChildren.firstOrNull { it.name.equals("Audio", ignoreCase = true) }
            if (audioDir != null) {
                GTRadioLogger.log("scanRootDirectory: Found direct 'Audio' directory at '${audioDir.name}', scanning strictly inside Audio/")
                scanAudioDirectory(audioDir, context, results)
            } else {
                GTRadioLogger.log("scanRootDirectory: No 'Audio' directory in root, running backward compatibility scan")
                val rootCandidate = StationGroup(rootDoc, context)
                if (rootCandidate.generation in 1..4 && rootCandidate.stationList.isNotEmpty()) {
                    GTRadioLogger.log("scanRootDirectory: Root '${rootDoc.name}' is itself a valid station group '${rootCandidate.groupName}'")
                    results.add(rootCandidate)
                } else {
                    scanRecursive(rootDoc, context, results, depth = 0, maxDepth = 2)
                }
            }

            results.sortBy { it.groupName }
            val scanElapsed = System.currentTimeMillis() - scanStart
            GTRadioLogger.logVerbose("SCAN") {
                "scanRootDirectory complete: ${scanElapsed}ms on thread '$threadName', found ${results.size} group(s)"
            }
            GTRadioLogger.log("scanRootDirectory: Finished scan. Found ${results.size} station group(s): ${results.map { it.groupName }}")
            return results
        }

        private fun scanAudioDirectory(
            audioDir: DocumentFile,
            context: Context,
            results: ArrayList<StationGroup>
        ) {
            val children = try {
                audioDir.listFiles().filter { it.isDirectory }
            } catch (e: Exception) {
                GTRadioLogger.log("scanAudioDirectory: Failed listing children of '${audioDir.name}'", e)
                emptyList()
            }

            for (child in children) {
                val cName = (child.name ?: "").uppercase()
                if (cName.startsWith(".") || cName in SKIP_DIRS) continue

                val candidate = StationGroup(child, context)
                if (candidate.generation in 1..4 && candidate.stationList.isNotEmpty()) {
                    GTRadioLogger.log("scanAudioDirectory: Found valid group '${candidate.groupName}' at '${child.name}'")
                    results.add(candidate)
                    continue
                }

                // Check max 1 extra level ONLY if child contains an audio or streams subfolder
                val subDirs = try {
                    child.listFiles().filter { it.isDirectory }
                } catch (_: Exception) {
                    emptyList()
                }

                val hasAudioOrStreams = subDirs.any {
                    val sName = it.name?.uppercase() ?: ""
                    sName == "AUDIO" || sName == "STREAMS"
                }

                if (hasAudioOrStreams) {
                    for (sub in subDirs) {
                        val sName = (sub.name ?: "").uppercase()
                        if (sName.startsWith(".") || sName in SKIP_DIRS) continue
                        if (sName == "AUDIO" || sName == "STREAMS") {
                            val subCandidate = StationGroup(sub, context)
                            if (subCandidate.generation in 1..4 && subCandidate.stationList.isNotEmpty()) {
                                GTRadioLogger.log("scanAudioDirectory: Found valid group '${subCandidate.groupName}' at '${child.name}/${sub.name}'")
                                results.add(subCandidate)
                            } else if (sName == "AUDIO") {
                                val subStreams = try {
                                    sub.listFiles().find { it.isDirectory && it.name?.equals("streams", ignoreCase = true) == true }
                                } catch (_: Exception) { null }
                                if (subStreams != null) {
                                    val streamsCandidate = StationGroup(subStreams, context)
                                    if (streamsCandidate.generation in 1..4 && streamsCandidate.stationList.isNotEmpty()) {
                                        GTRadioLogger.log("scanAudioDirectory: Found valid group '${streamsCandidate.groupName}' at '${child.name}/audio/streams'")
                                        results.add(streamsCandidate)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        private fun scanRecursive(
            dir: DocumentFile,
            context: Context,
            results: ArrayList<StationGroup>,
            depth: Int,
            maxDepth: Int
        ) {
            if (depth > maxDepth) return
            val dirNameUpper = (dir.name ?: "").uppercase()
            if (depth > 0 && (dirNameUpper in SKIP_DIRS || dirNameUpper.startsWith("."))) return

            val folderStart = System.currentTimeMillis()
            val candidate = StationGroup(dir, context)
            val folderElapsed = System.currentTimeMillis() - folderStart
            if (folderElapsed > 50L) {
                GTRadioLogger.logVerbose("SCAN") {
                    "Slow folder scan: '${dir.name}' took ${folderElapsed}ms [d=$depth]"
                }
            }
            if (candidate.generation in 1..4 && candidate.stationList.isNotEmpty()) {
                GTRadioLogger.log("scanRecursive[d=$depth]: Found valid group '${candidate.groupName}' with ${candidate.stationList.size} stations at '${dir.name}'")
                results.add(candidate)
                // Do not descend into a valid station group's own station subfolders
                return
            }

            if (depth == maxDepth) return

            val children = try {
                dir.listFiles().filter { it.isDirectory }
            } catch (e: Exception) {
                GTRadioLogger.log("scanRecursive[d=$depth]: Failed listing children of '${dir.name}'", e)
                emptyList()
            }

            for (child in children) {
                val cName = (child.name ?: "").uppercase()
                if (cName in SKIP_DIRS || cName.startsWith(".")) continue
                scanRecursive(child, context, results, depth + 1, maxDepth)
            }
        }

        internal fun listChildFilesForDoc(
            rootTreeDoc: DocumentFile,
            context: Context,
            dirInfo: SimpleFileInfo
        ): Array<SimpleFileInfo> {
            if (!dirInfo.isDirectory) return emptyArray()
            if (dirInfo.uri.scheme == "file") {
                return runCatching {
                    val file = java.io.File(dirInfo.uri.path ?: return emptyArray())
                    val children = file.listFiles() ?: return emptyArray()
                    children.map { f ->
                        SimpleFileInfo(
                            Uri.fromFile(f),
                            f.name,
                            f.absolutePath,
                            f.isDirectory,
                            if (f.isFile) f.length() else -1L
                        )
                    }.toTypedArray()
                }.getOrElse { emptyArray() }
            }
            return runCatching {
                val childrenUri = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(
                    rootTreeDoc.uri,
                    dirInfo.id
                )
                val results = ArrayList<SimpleFileInfo>()
                context.contentResolver.query(
                    childrenUri,
                    arrayOf(
                        android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE,
                        android.provider.DocumentsContract.Document.COLUMN_SIZE
                    ),
                    null,
                    null,
                    null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val docId = c.getString(0) ?: continue
                        val name = c.getString(1) ?: continue
                        val mime = c.getString(2)
                        val size = if (!c.isNull(3)) c.getLong(3) else -1L
                        val docUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(
                            rootTreeDoc.uri,
                            docId
                        )
                        results.add(
                            SimpleFileInfo(
                                docUri,
                                name,
                                docId,
                                mime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR,
                                size
                            )
                        )
                    }
                }
                results.toTypedArray()
            }.getOrElse { emptyArray() }
        }

        private val RPF9_MODULAR_SUBDIRS = setOf(
            "config",
            "audio_rel",
            "text_bundle",
            "text",
            "icons",
            "sfx",
            "broadcast_stations",
            "unlockables",
            "talk_stations",
            "adverts_news",
            "podcasts",
            "club_mixes",
            "hidden_unmixed",
            "ambient_venue"
        )

        private val RPF9_AUX_SUBDIRS = setOf(
            "config",
            "audio_rel",
            "text_bundle",
            "text",
            "icons",
            "sfx"
        )

        private val RPF9_SKIP_AUDIO_EXTENSIONS = setOf(
            "png", "jpg", "jpeg", "webp", "bmp", "gif", "ico",
            "txt", "md", "tsv", "csv", "xml", "json", "ini", "cfg", "log",
            "ogg", "wav", "mp3", "flac", "aac", "m4a",
            "ttpf", "bin", "rel", "gxt2", "rbf",
            "zip", "7z", "rar", "tar", "gz", "pdf", "bak",
            "dll", "bat", "sh", "py", "ps1", "so", "dylib"
        )

        private val RPF9_SKIP_CONFIG_EXTENSIONS = setOf(
            "png", "jpg", "jpeg", "webp", "bmp", "gif", "ico",
            "ogg", "wav", "mp3", "flac", "aac", "m4a",
            "ttpf", "rpf", "adat", "awc",
            "zip", "7z", "rar", "tar", "gz", "pdf", "xml", "json",
            "dll", "bat", "sh", "py", "ps1", "so", "dylib"
        )

        private val RPF9_SKIP_TEXT_EXTENSIONS = setOf(
            "png", "jpg", "jpeg", "webp", "bmp", "gif", "ico",
            "ogg", "wav", "mp3", "flac", "aac", "m4a",
            "ttpf", "rpf", "adat", "awc",
            "zip", "7z", "rar", "tar", "gz", "pdf", "xml", "json",
            "dll", "bat", "sh", "py", "ps1", "so", "dylib"
        )

        private fun shouldInspectFingerprintSubdir(lowerDirName: String): Boolean {
            if (lowerDirName in RPF9_MODULAR_SUBDIRS) {
                return true
            }
            if (lowerDirName in DLC_CONTAINER_DIRS || lowerDirName == "dlc_radio_19_user" || lowerDirName == "radio_19_user" ||
                lowerDirName == "tlad" || lowerDirName == "tbogt") {
                return true
            }
            val matchesStation = RPF7_DLC_REGISTRY.any { d ->
                d.sources.any { s ->
                    s.looseFolderName.equals(lowerDirName, ignoreCase = true) ||
                        s.packNames.any { p -> p.equals(lowerDirName, ignoreCase = true) }
                }
            }
            if (matchesStation) return true
            return RPF7_BASE_EXPANSIONS.values.any { specs ->
                specs.any { s ->
                    s.looseFolderName.equals(lowerDirName, ignoreCase = true) ||
                        s.packNames.any { p -> p.equals(lowerDirName, ignoreCase = true) }
                }
            }
        }

        fun computeFolderFingerprintForUri(context: Context, folderUriStr: String): String? {
            val uri = runCatching { Uri.parse(folderUriStr) }.getOrNull() ?: return null
            val doc = if (uri.scheme == "file") {
                uri.path?.let { DocumentFile.fromFile(java.io.File(it)) }
            } else {
                DocumentFile.fromTreeUri(context, uri)
            } ?: return null
            return computeFolderFingerprint(doc, context)
        }

        fun computeFolderFingerprint(
            folderDoc: DocumentFile,
            context: Context,
            directFiles: Array<SimpleFileInfo>? = null
        ): String? {
            return runCatching {
                val direct = directFiles ?: folderDoc.listSimpleFiles(context)
                if (direct.isEmpty() && !folderDoc.isDirectory) return@runCatching null
                val sb = StringBuilder()
                val sortedDirect = direct.sortedBy { it.name.lowercase(Locale.ROOT) }
                for (f in sortedDirect) {
                    val lower = f.name.lowercase(Locale.ROOT)
                    sb.append(lower).append(':').append(if (f.isDirectory) 'D' else 'F')
                    if (f.isDirectory && shouldInspectFingerprintSubdir(lower)) {
                        val sub = listChildFilesForDoc(folderDoc, context, f)
                        if (lower in RPF9_MODULAR_SUBDIRS && sub.size > 64) {
                            val sortedSub = sub.sortedBy { it.name.lowercase(Locale.ROOT) }
                            val firstTok = sortedSub.firstOrNull()?.name?.lowercase(Locale.ROOT) ?: ""
                            val lastTok = sortedSub.lastOrNull()?.name?.lowercase(Locale.ROOT) ?: ""
                            sb.append("[N=").append(sub.size).append(':').append(firstTok).append("..").append(lastTok).append(']')
                        } else {
                            val subTokens = sub.map { s ->
                                val sLower = s.name.lowercase(Locale.ROOT)
                                if (s.isDirectory && lower in DLC_CONTAINER_DIRS) {
                                    val packChildren = listChildFilesForDoc(folderDoc, context, s)
                                        .map { "${it.name.lowercase(Locale.ROOT)}:${if (it.isDirectory) 'D' else 'F'}" }
                                        .sorted()
                                    "$sLower:D[${packChildren.joinToString(",")}]"
                                } else if (s.isDirectory && lower in RPF9_MODULAR_SUBDIRS) {
                                    val packChildren = listChildFilesForDoc(folderDoc, context, s)
                                    "$sLower:D(${packChildren.size})"
                                } else {
                                    "$sLower:${if (s.isDirectory) 'D' else 'F'}"
                                }
                            }.sorted()
                            sb.append('[').append(subTokens.joinToString(",")).append(']')
                        }
                    }
                    sb.append('|')
                }
                sb.toString()
            }.getOrNull()
        }

        fun fromCachedDescriptor(desc: LibraryIndexCache.CachedGroupDescriptor, context: Context): StationGroup {
            val doc = if (desc.folderUri.isNotBlank()) {
                try {
                    DocumentFile.fromTreeUri(context, Uri.parse(desc.folderUri))
                } catch (_: Exception) { null }
            } else null
            val resolvedDoc = doc ?: DocumentFile.fromFile(context.filesDir)
            val group = StationGroup(resolvedDoc, context, skipScan = true)
            group.generation = desc.generation
            if (desc.formatType == "GEN1_RAW" && desc.gameCode in 1..4) {
                val resolvedGen1Id = RadioConfIni.gen1SeriesIdFromGameCode(desc.gameCode)
                group.seriesSubEra = resolvedGen1Id
                group.canonicalSeriesId = resolvedGen1Id
            } else {
                group.seriesSubEra = desc.seriesSubEra
                group.canonicalSeriesId = desc.seriesId.ifBlank {
                    RadioConfIni.canonicalSeriesId(desc.seriesSubEra, desc.formatType, desc.generation, desc.gameCode)
                }
            }
            group.customDisplayName = desc.customDisplayName?.takeIf { it.isNotBlank() }
            group.baseDisplayName = desc.baseDisplayName.ifBlank {
                cleanFolderDisplayName(desc.groupName, desc.groupName)
            }
            group.groupName = group.customDisplayName ?: group.baseDisplayName
            group.radioConfSeriesLogoUri = desc.seriesLogoUri?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
            group.radioConfIconUris.clear()
            desc.customIconUris.forEach { (k, v) ->
                val nk = RadioConfIni.normalizeEntryKey(k)
                if (nk.isNotEmpty() && v.isNotBlank()) {
                    group.radioConfIconUris[nk] = Uri.parse(v)
                }
            }
            group.radioConfUri = desc.radioConfUri?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
            group.radioConfIconFolder = desc.radioConfIconFolder.ifBlank { RadioConfIni.DEFAULT_ICON_FOLDER }
            group.mediaId = desc.groupId
            group.isValid = true
            group.cachedFolderFingerprint = desc.folderFingerprint

            group.isGen1RawGroup = (desc.formatType == "GEN1_RAW")
            group.gen1GameCode = desc.gameCode

            group.isGen2RawGroup = (desc.formatType == "GEN2_RAW")
            group.rawContainerType = desc.rawContainerType?.let { runCatching { Gen2ContainerType.valueOf(it) }.getOrNull() }
            desc.rawStreamUris.forEach { (code, u) -> group.rawStreamUris[code] = Uri.parse(u) }

            group.isRpf3Group = (desc.formatType == "RPF3")
            group.isRpf7Group = (desc.formatType == "RPF7")
            group.isRpf9Group = (desc.formatType == "RPF9")

            var rpf9ArchiveId: String? = null
            if (group.isRpf9Group) {
                val configUri = desc.sharedUris["rpf9_audio"]?.let { Uri.parse(it) }
                val cfgMusicUri = desc.sharedUris["rpf9_cfg_music"]?.let { Uri.parse(it) }
                val cfgSoundsUri = desc.sharedUris["rpf9_cfg_sounds"]?.let { Uri.parse(it) }
                val looseConfig = if (cfgMusicUri != null && cfgSoundsUri != null) {
                    Rpf9LooseConfigUris(
                        musicRelUri = cfgMusicUri,
                        soundsRelUri = cfgSoundsUri,
                        speech2RelUri = desc.sharedUris["rpf9_cfg_speech2"]?.let { Uri.parse(it) },
                        packListUri = desc.sharedUris["rpf9_cfg_packlist"]?.let { Uri.parse(it) }
                    )
                } else null

                if (configUri != null || looseConfig != null) {
                    val dataUri = desc.sharedUris["rpf9_data"]?.let { Uri.parse(it) }
                    val isModular = desc.sharedUris["rpf9_modular"] == "1" || looseConfig != null
                    val modes = Rpf9SourceMode.values()
                    val kinds = Rpf9EntryFileKind.values()
                    val sourceMode = desc.sharedUris["rpf9_mode"]?.toIntOrNull()
                        ?.let { modes.getOrNull(it) }
                        ?: if (isModular) Rpf9SourceMode.MODULAR_RPF9 else Rpf9SourceMode.INTACT_RPF9

                    val packFiles = ArrayList<Rpf9PackFile>(desc.rpf9PackFiles.size.coerceAtLeast(1))
                    if (desc.rpf9PackFiles.isNotEmpty()) {
                        for (pf in desc.rpf9PackFiles) {
                            if (pf.uri.isNotBlank()) {
                                val pKind = kinds.getOrElse(pf.kindOrdinal) { Rpf9EntryFileKind.RPF9_ARCHIVE }
                                packFiles.add(Rpf9PackFile(pf.packName, Uri.parse(pf.uri), pKind))
                            }
                        }
                    }
                    if (packFiles.isEmpty() && configUri != null) {
                        packFiles.add(Rpf9PackFile("audio.rpf", configUri, Rpf9EntryFileKind.RPF9_ARCHIVE))
                    }
                    val tbRoster = desc.sharedUris["rpf9_tb_roster"]?.let { Uri.parse(it) }
                    val tbEnglish = desc.sharedUris["rpf9_tb_english"]?.let { Uri.parse(it) }
                    val tbIdx = desc.sharedUris["rpf9_tb_tid_idx"]?.let { Uri.parse(it) }
                    val tbStr = desc.sharedUris["rpf9_tb_tid_str"]?.let { Uri.parse(it) }
                    val textBundle = if (tbRoster != null || tbEnglish != null || tbIdx != null) {
                        Rpf9TextBundleUris(tbRoster, tbEnglish, tbIdx, tbStr)
                    } else null

                    val source = Rpf9ArchiveSource(
                        configRpfUri = configUri,
                        packFiles = packFiles,
                        isModular = isModular,
                        dataRpfUri = dataUri,
                        textBundle = textBundle,
                        looseConfig = looseConfig,
                        sourceMode = sourceMode
                    )
                    group.rpf9ArchiveSource = source
                    group.rpf9AudioUri = configUri ?: source.anchorConfigUri
                    group.rpf9DataUri = dataUri
                    val aid = Rpf9StreamRegistry.registerSource(
                        context,
                        source.anchorConfigUri,
                        packFiles.map { it.uri }
                    )
                    rpf9ArchiveId = aid
                    Rpf9TtpfIconLoader.loadCachedIconsOnly(context, aid)
                }
            } else if (group.isRpf3Group) {
                desc.sharedUris["extra_tracks"]?.let { group.rpf3ExtraTracksArchive = Rpf3Archive(context, "radio_extratracks.rpf", Uri.parse(it)) }
                desc.sharedUris["ep1_sfx"]?.let { group.rpf3Ep1SfxArchive = Rpf3Archive(context, "ep1_sfx.rpf", Uri.parse(it)) }
                desc.sharedUris["ep2_sfx"]?.let { group.rpf3Ep2SfxArchive = Rpf3Archive(context, "ep2_sfx.rpf", Uri.parse(it)) }
                desc.sharedUris["ambient_streams"]?.let { group.rpf3AmbientStreamsArchive = Rpf3Archive(context, "ambient_streams.rpf", Uri.parse(it)) }
                desc.sharedUris["loading"]?.let { group.rpf3LoadingArchive = Rpf3Archive(context, "loading.rpf", Uri.parse(it)) }
                desc.sharedUris["adverts"]?.let { group.rpf3AdvertsArchive = Rpf3Archive(context, "radio_adverts.rpf", Uri.parse(it)) }
                desc.sharedUris["news"]?.let { group.rpf3NewsArchive = Rpf3Archive(context, "radio_news.rpf", Uri.parse(it)) }
                desc.sharedUris["weather"]?.let { group.rpf3WeatherArchive = Rpf3Archive(context, "radio_weather.rpf", Uri.parse(it)) }
            } else if (group.isRpf7Group) {
                desc.sharedUris["adverts"]?.let { group.rpf7AdvertsArchive = Rpf7Archive(context, "radio_adverts.rpf", Uri.parse(it)) }
                desc.sharedUris["news"]?.let { group.rpf7NewsArchive = Rpf7Archive(context, "radio_news.rpf", Uri.parse(it)) }
                if (desc.rpf7VenueSources.isNotEmpty()) {
                    group.rpf7VenueSources = desc.rpf7VenueSources.map { src ->
                        Rpf7ArchiveSource(
                            rpfUri = Uri.parse(src.rpfUri),
                            innerDirFilter = src.innerDirFilter,
                            allowedEntryNames = src.allowedEntryNames?.takeIf { it.isNotEmpty() }?.toHashSet(),
                            looseAwcFiles = src.looseAwcFiles?.map {
                                SimpleFileInfo(Uri.parse(it.uri), it.name, it.id, it.isDirectory)
                            },
                            entryNamePrefixOnCollision = src.entryNamePrefixOnCollision
                        )
                    }
                }
            }

            val resolvedGroupName = group.groupName
            val sList = ArrayList<MediaItem>(desc.stations.size)
            for (st in desc.stations) {
                val extras = Bundle().apply {
                    putString("media_id", st.mediaId)
                    putString("group_name", resolvedGroupName)
                    putString("series_format", desc.formatType)
                    if (desc.seriesSubEra.isNotBlank()) {
                        putString("series_sub_era", desc.seriesSubEra)
                    }
                    for ((k, v) in st.extras) {
                        putString(k, v)
                    }
                }
                val rawIcon = st.iconUri?.let { Uri.parse(it) }
                val validSavedIcon = rawIcon?.takeIf { u ->
                    !u.scheme.equals("file", ignoreCase = true) || java.io.File(u.path ?: "").isFile
                }
                val entryKey = st.extras[RadioConfIni.EXTRA_ENTRY_KEY]
                    ?.takeIf { it.isNotBlank() }
                    ?: RadioConfIni.normalizeEntryKey(st.archiveKey.ifBlank { st.name })
                if (entryKey.isNotBlank()) {
                    extras.putString(RadioConfIni.EXTRA_ENTRY_KEY, entryKey)
                }
                val confIcon = group.resolveRadioConfIconUri(entryKey, st.name)
                val nativeIcon = rpf9ArchiveId?.let { Rpf9TtpfIconLoader.getCachedIconUri(it, st.name) }
                val icon = confIcon ?: validSavedIcon ?: nativeIcon
                val stMeta = MediaMetadata.Builder()
                    .setTitle(st.name)
                    .setDisplayTitle(st.name)
                    .setSubtitle(resolvedGroupName)
                    .setArtist(resolvedGroupName)
                    .setAlbumTitle(resolvedGroupName)
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .apply { if (icon != null) setArtworkUri(icon) }
                    .setExtras(extras)
                    .build()
                val item = MediaItem.Builder()
                    .setMediaId(st.mediaId)
                    .setMediaMetadata(stMeta)
                    .build()
                sList.add(item)

                if (group.isGen1RawGroup && st.fileUri.isNotBlank()) {
                    val uri = Uri.parse(st.fileUri)
                    val resolvedFileName = st.archiveKey.ifBlank {
                        uri.lastPathSegment?.substringAfterLast('/') ?: st.name
                    }
                    val sfi = SimpleFileInfo(uri, resolvedFileName, uri.lastPathSegment ?: "", false)
                    group.gen1StationFiles[st.mediaId] = sfi
                    group.gen1StationFiles[st.name] = sfi
                } else if (group.isRpf3Group && st.fileUri.isNotBlank()) {
                    val rName = st.rpfName.ifBlank { st.archiveKey }
                    val arch = when {
                        rName.equals("ep1_sfx.rpf", ignoreCase = true) -> group.rpf3Ep1SfxArchive ?: Rpf3Archive(context, rName, Uri.parse(st.fileUri))
                        rName.equals("ep2_sfx.rpf", ignoreCase = true) -> group.rpf3Ep2SfxArchive ?: Rpf3Archive(context, rName, Uri.parse(st.fileUri))
                        else -> Rpf3Archive(context, rName, Uri.parse(st.fileUri))
                    }
                    group.rpf3StationArchives[st.mediaId] = arch
                    group.rpf3StationArchives[st.name] = arch
                    group.rpf3StationKeys[st.mediaId] = st.archiveKey.ifBlank { rName.lowercase() }
                    group.rpf3StationKeys[st.name] = st.archiveKey.ifBlank { rName.lowercase() }
                } else if (group.isRpf7Group && (st.fileUri.isNotBlank() || !st.looseAwcFiles.isNullOrEmpty())) {
                    val rName = st.rpfName.ifBlank { st.archiveKey }
                    val allowedSet = st.allowedEntryNames?.takeIf { it.isNotEmpty() }?.toHashSet()
                    val looseList = st.looseAwcFiles?.map {
                        SimpleFileInfo(Uri.parse(it.uri), it.name, it.id, it.isDirectory)
                    }
                    val sourceUri = if (st.fileUri.isNotBlank()) {
                        Uri.parse(st.fileUri)
                    } else {
                        looseList?.firstOrNull()?.uri ?: resolvedDoc.uri
                    }
                    val extraList = st.extraSources?.map { src ->
                        Rpf7ArchiveSource(
                            rpfUri = Uri.parse(src.rpfUri),
                            innerDirFilter = src.innerDirFilter,
                            allowedEntryNames = src.allowedEntryNames?.takeIf { it.isNotEmpty() }?.toHashSet(),
                            looseAwcFiles = src.looseAwcFiles?.map {
                                SimpleFileInfo(Uri.parse(it.uri), it.name, it.id, it.isDirectory)
                            },
                            entryNamePrefixOnCollision = src.entryNamePrefixOnCollision
                        )
                    } ?: emptyList()
                    val arch = Rpf7Archive(
                        context = context,
                        rpfName = rName,
                        sourceUri = sourceUri,
                        innerDirFilter = st.innerDirFilter,
                        allowedEntryNames = allowedSet,
                        looseAwcFiles = looseList,
                        extraSources = extraList
                    )
                    group.rpf7StationArchives[st.mediaId] = arch
                    group.rpf7StationArchives[st.name] = arch
                    group.rpf7StationKeys[st.mediaId] = st.archiveKey.ifBlank { rName.lowercase() }
                    group.rpf7StationKeys[st.name] = st.archiveKey.ifBlank { rName.lowercase() }
                } else if (group.isRpf9Group && st.archiveKey.isNotBlank()) {
                    val stHash = st.archiveKey.toLongOrNull(16)?.toInt()
                    if (stHash != null) {
                        group.rpf9StationHashes[st.mediaId] = stHash
                        group.rpf9StationHashes[st.name] = stHash
                    }
                }
            }
            group.stationList = sList

            val logo = group.radioConfSeriesLogoUri ?: desc.logoUri?.let { Uri.parse(it) }
            val gMeta = MediaMetadata.Builder()
                .setTitle(resolvedGroupName)
                .setDisplayTitle(resolvedGroupName)
                .setIsPlayable(false)
                .setIsBrowsable(true)
                .apply { if (logo != null) setArtworkUri(logo) }
                .setExtras(Bundle().apply {
                    putString("media_id", desc.groupId)
                    putString("series_format", desc.formatType)
                    putInt("station_count", sList.size)
                    if (desc.seriesSubEra.isNotBlank()) {
                        putString("series_sub_era", desc.seriesSubEra)
                    }
                    putString(RadioConfIni.EXTRA_SERIES_ID, group.canonicalSeriesId)
                    if (desc.folderUri.isNotBlank()) {
                        putString(RadioConfIni.EXTRA_SERIES_FOLDER_URI, desc.folderUri)
                    }
                    group.radioConfUri?.let { putString(RadioConfIni.EXTRA_RADIOCONF_URI, it.toString()) }
                    putString(RadioConfIni.EXTRA_ICON_FOLDER, group.radioConfIconFolder)
                    putString(RadioConfIni.EXTRA_BASE_DISPLAY_NAME, group.baseDisplayName)
                    group.customDisplayName?.let { putString(RadioConfIni.EXTRA_CUSTOM_DISPLAY_NAME, it) }
                    group.radioConfSeriesLogoUri?.let { putString(RadioConfIni.EXTRA_SERIES_LOGO_URI, it.toString()) }
                })
                .build()
            group.mediaItem = MediaItem.Builder()
                .setMediaId(desc.groupId)
                .setMediaMetadata(gMeta)
                .build()

            return group
        }

        /**
         * Creates an in-memory virtual combined Gen3.1 (RPF3) [StationGroup] merging [baseGroup]
         * (`gen3_rpf3`) and [episodicGroup] (`gen3_eflc`) according to [mode] (`COMBINED_UNIFIED`
         * or `COMBINED_SMART_SPLIT`) with ZERO disk mutation and ZERO SAF I/O.
         */
        fun createCombinedRpf3Group(
            baseGroup: StationGroup,
            episodicGroup: StationGroup,
            mode: Rpf3LibraryCombineMode,
            context: Context
        ): StationGroup {
            val virtualGroup = StationGroup(baseGroup.folderDoc, context, skipScan = true)
            virtualGroup.isRpf3Group = true
            virtualGroup.isCombinedVirtualGroup = true
            virtualGroup.rpf3CombineMode = mode
            virtualGroup.combinedBaseGroup = baseGroup
            virtualGroup.combinedEpisodicGroup = episodicGroup
            virtualGroup.generation = 3
            virtualGroup.seriesSubEra = "gen3_rpf3"
            virtualGroup.canonicalSeriesId = "gen3_rpf3"
            virtualGroup.baseDisplayName = baseGroup.baseDisplayName.ifBlank { baseGroup.groupName }
            virtualGroup.customDisplayName = baseGroup.customDisplayName
            virtualGroup.groupName = Rpf3CombineMode.buildCombinedDisplayName(baseGroup.groupName)
            virtualGroup.mediaId = Rpf3CombineMode.buildCombinedGroupId(
                mode = mode,
                baseGroupId = baseGroup.mediaItem.mediaId,
                episodicGroupId = episodicGroup.mediaItem.mediaId
            )
            virtualGroup.cachedFolderFingerprint =
                "${baseGroup.cachedFolderFingerprint}|${episodicGroup.cachedFolderFingerprint}|${mode.prefValue}"
            virtualGroup.radioConfUri = baseGroup.radioConfUri
            virtualGroup.radioConfIconFolder = baseGroup.radioConfIconFolder
            virtualGroup.radioConfSeriesLogoUri = Rpf3CombineMode.resolveCombinedSeriesLogoUri(
                baseGroup.radioConfSeriesLogoUri?.toString(),
                episodicGroup.radioConfSeriesLogoUri?.toString()
            )?.let { Uri.parse(it) }
            virtualGroup.folderAutoLogoUri = baseGroup.folderAutoLogoUri ?: episodicGroup.folderAutoLogoUri
            virtualGroup.isValid = true

            // Pool shared broadcast archives (Base + Episodic)
            virtualGroup.rpf3AdvertsArchive = baseGroup.rpf3AdvertsArchive ?: episodicGroup.rpf3AdvertsArchive
            virtualGroup.rpf3ExtraAdvertsArchives = listOfNotNull(episodicGroup.rpf3AdvertsArchive)
                .filter { it !== virtualGroup.rpf3AdvertsArchive }
            virtualGroup.rpf3NewsArchive = baseGroup.rpf3NewsArchive ?: episodicGroup.rpf3NewsArchive
            virtualGroup.rpf3ExtraNewsArchives = listOfNotNull(episodicGroup.rpf3NewsArchive)
                .filter { it !== virtualGroup.rpf3NewsArchive }
            virtualGroup.rpf3WeatherArchive = baseGroup.rpf3WeatherArchive ?: episodicGroup.rpf3WeatherArchive
            virtualGroup.rpf3ExtraWeatherArchives = listOfNotNull(episodicGroup.rpf3WeatherArchive)
                .filter { it !== virtualGroup.rpf3WeatherArchive }
            virtualGroup.rpf3Ep1SfxArchive = episodicGroup.rpf3Ep1SfxArchive ?: baseGroup.rpf3Ep1SfxArchive
            virtualGroup.rpf3Ep2SfxArchive = episodicGroup.rpf3Ep2SfxArchive ?: baseGroup.rpf3Ep2SfxArchive
            virtualGroup.rpf3AmbientStreamsArchive = baseGroup.rpf3AmbientStreamsArchive ?: episodicGroup.rpf3AmbientStreamsArchive
            virtualGroup.rpf3LoadingArchive = baseGroup.rpf3LoadingArchive ?: episodicGroup.rpf3LoadingArchive
            virtualGroup.rpf3ExtraTracksArchive = baseGroup.rpf3ExtraTracksArchive ?: episodicGroup.rpf3ExtraTracksArchive

            // Index Base and Episodic stations by canonical station key
            data class SourceEntry(
                val mediaItem: MediaItem,
                val rawKey: String,
                val archive: Rpf3Archive?,
                val title: String
            )

            val baseByKey = LinkedHashMap<String, SourceEntry>()
            val baseNamesByKey = LinkedHashMap<String, String>()
            for (st in baseGroup.stationList) {
                val title = st.mediaMetadata.title?.toString().orEmpty()
                val rawKey = baseGroup.rpf3StationKeys[st.mediaId]
                    ?: baseGroup.rpf3StationKeys[title]
                    ?: baseGroup.stationEntryKey(st)
                val ck = Rpf3CombineMode.canonicalStationKey(rawKey)
                if (ck.isNotEmpty() && !baseByKey.containsKey(ck)) {
                    val arch = baseGroup.rpf3StationArchives[st.mediaId] ?: baseGroup.rpf3StationArchives[title]
                    baseByKey[ck] = SourceEntry(st, rawKey, arch, title)
                    baseNamesByKey[ck] = title
                }
            }

            val epByKey = LinkedHashMap<String, SourceEntry>()
            val epNamesByKey = LinkedHashMap<String, String>()
            for (st in episodicGroup.stationList) {
                val title = st.mediaMetadata.title?.toString().orEmpty()
                val rawKey = episodicGroup.rpf3StationKeys[st.mediaId]
                    ?: episodicGroup.rpf3StationKeys[title]
                    ?: episodicGroup.stationEntryKey(st)
                val ck = Rpf3CombineMode.canonicalStationKey(rawKey)
                if (ck.isNotEmpty() && !epByKey.containsKey(ck)) {
                    val arch = episodicGroup.rpf3StationArchives[st.mediaId] ?: episodicGroup.rpf3StationArchives[title]
                    epByKey[ck] = SourceEntry(st, rawKey, arch, title)
                    epNamesByKey[ck] = title
                }
            }

            val dynamicEnabled = DynamicThemeManager.isDynamicThemeEnabled(context)
            val baseThemePack = if (dynamicEnabled) {
                DynamicThemeManager.getCachedThemeForSeries(baseGroup.groupName)
                    ?: DynamicThemeManager.getCachedThemeForSeries(baseGroup.baseDisplayName)
            } else null
            val epThemePack = if (dynamicEnabled) {
                DynamicThemeManager.getCachedThemeForSeries(episodicGroup.groupName)
                    ?: DynamicThemeManager.getCachedThemeForSeries(episodicGroup.baseDisplayName)
            } else null

            val plannedSlots = Rpf3CombineMode.planCombinedStationDial(baseNamesByKey, epNamesByKey, mode)
            val combinedStations = ArrayList<MediaItem>(plannedSlots.size)

            for (slot in plannedSlots) {
                val baseSrc = if (slot.hasBaseSource) baseByKey[slot.canonicalKey] else null
                val epSrc = if (slot.hasEpisodicSource) epByKey[slot.canonicalKey] else null
                val primaryArch = baseSrc?.archive ?: epSrc?.archive ?: continue

                val stMediaId = Rpf3CombineMode.buildCombinedStationMediaId(
                    combinedGroupId = virtualGroup.mediaId,
                    canonicalKey = slot.canonicalKey,
                    isEpisodicSplitChannel = slot.isEpisodicSplitChannel
                )

                val baseConfIcon = baseSrc?.let {
                    baseGroup.resolveRadioConfIconUri(it.rawKey, slot.canonicalKey, it.title)
                } ?: baseGroup.resolveRadioConfIconUri(slot.canonicalKey, slot.displayName.removeSuffix(" (Episodic)"))
                val epConfIcon = epSrc?.let {
                    episodicGroup.resolveRadioConfIconUri(it.rawKey, slot.canonicalKey, it.title)
                } ?: episodicGroup.resolveRadioConfIconUri(slot.canonicalKey, slot.displayName.removeSuffix(" (Episodic)"))

                val combinedConfIconStr = Rpf3CombineMode.resolveCombinedStationIconUri(
                    role = slot.role,
                    isEpisodicSplitChannel = slot.isEpisodicSplitChannel,
                    baseIconUri = baseConfIcon?.toString(),
                    episodicIconUri = epConfIcon?.toString()
                )
                val lookupTitle = slot.displayName.removeSuffix(" (Episodic)").trim()
                val themeIcon = if (slot.primaryOrigin == Rpf3ContentOrigin.EPISODIC) {
                    epThemePack?.let { DynamicThemeManager.resolveStationIconUri(it.stationIconUris, lookupTitle) }
                        ?: baseThemePack?.let { DynamicThemeManager.resolveStationIconUri(it.stationIconUris, lookupTitle) }
                } else {
                    baseThemePack?.let { DynamicThemeManager.resolveStationIconUri(it.stationIconUris, lookupTitle) }
                        ?: epThemePack?.let { DynamicThemeManager.resolveStationIconUri(it.stationIconUris, lookupTitle) }
                }
                val finalIconUri = RadioConfIni.resolveIconUriPriority(
                    dynamicThemeEnabled = dynamicEnabled,
                    dynamicThemeIconUri = themeIcon?.toString(),
                    radioConfIconUri = combinedConfIconStr,
                    gen4NativeIconUri = null,
                    isGen4Series = false
                )?.let { Uri.parse(it) }

                val owningOrigin = Rpf3CombineMode.resolveOwningOriginForEdit(slot.role, slot.isEpisodicSplitChannel)
                val ownerGroup = if (owningOrigin == Rpf3ContentOrigin.EPISODIC) episodicGroup else baseGroup
                val ownerRawKey = if (owningOrigin == Rpf3ContentOrigin.EPISODIC) {
                    epSrc?.rawKey ?: slot.canonicalKey
                } else {
                    baseSrc?.rawKey ?: slot.canonicalKey
                }
                val entryKey = RadioConfIni.normalizeEntryKey(ownerRawKey).ifEmpty { slot.canonicalKey }
                val stSubEra = Rpf3CombineMode.subEraForOrigin(slot.primaryOrigin)

                val stExtras = Bundle().apply {
                    putString("media_id", stMediaId)
                    putString("group_name", virtualGroup.groupName)
                    putString("series_format", "RPF3")
                    putString("series_sub_era", stSubEra)
                    putString(RadioConfIni.EXTRA_SERIES_ID, ownerGroup.canonicalSeriesId.ifBlank { ownerGroup.computeCanonicalSeriesId() })
                    putString(RadioConfIni.EXTRA_ENTRY_KEY, entryKey)
                    putString(Rpf3CombineMode.EXTRA_OWNING_GROUP_ID, ownerGroup.mediaItem.mediaId)
                    putString(Rpf3CombineMode.EXTRA_OWNING_SERIES_ID, ownerGroup.canonicalSeriesId.ifBlank { ownerGroup.computeCanonicalSeriesId() })
                    putString(Rpf3CombineMode.EXTRA_OWNING_FOLDER_URI, ownerGroup.folderDoc.uri.toString())
                    putString(Rpf3CombineMode.EXTRA_OWNING_ICON_FOLDER, ownerGroup.radioConfIconFolder)
                    ownerGroup.radioConfUri?.let { putString(Rpf3CombineMode.EXTRA_OWNING_RADIOCONF_URI, it.toString()) }
                }

                val stMeta = MediaMetadata.Builder()
                    .setTitle(slot.displayName)
                    .setDisplayTitle(slot.displayName)
                    .setSubtitle(virtualGroup.groupName)
                    .setArtist(virtualGroup.groupName)
                    .setAlbumTitle(virtualGroup.groupName)
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .apply { if (finalIconUri != null) setArtworkUri(finalIconUri) }
                    .setExtras(stExtras)
                    .build()

                val stItem = MediaItem.Builder()
                    .setMediaId(stMediaId)
                    .setMediaMetadata(stMeta)
                    .build()
                combinedStations.add(stItem)

                val primaryKey = if (slot.primaryOrigin == Rpf3ContentOrigin.EPISODIC) {
                    epSrc?.rawKey ?: "${slot.canonicalKey}.rpf"
                } else {
                    baseSrc?.rawKey ?: "${slot.canonicalKey}.rpf"
                }
                virtualGroup.rpf3StationArchives[stMediaId] = primaryArch
                virtualGroup.rpf3StationArchives[slot.displayName] = primaryArch
                virtualGroup.rpf3StationKeys[stMediaId] = primaryKey
                virtualGroup.rpf3StationKeys[slot.displayName] = primaryKey

                val spec = Rpf3CombinedStationSpec(
                    primaryOrigin = slot.primaryOrigin,
                    isDualPersonalityMerged = slot.isDualPersonalityMerged,
                    baseStationArchive = baseSrc?.archive,
                    baseStationKey = baseSrc?.rawKey,
                    baseExtraTracksArchive = if (slot.hasBaseSource) baseGroup.rpf3ExtraTracksArchive else null,
                    episodicStationArchive = epSrc?.archive,
                    episodicStationKey = epSrc?.rawKey,
                    episodicExtraTracksArchive = if (slot.hasEpisodicSource) episodicGroup.rpf3ExtraTracksArchive else null,
                    extraAdvertsArchives = virtualGroup.rpf3ExtraAdvertsArchives,
                    extraNewsArchives = virtualGroup.rpf3ExtraNewsArchives,
                    extraWeatherArchives = virtualGroup.rpf3ExtraWeatherArchives,
                    lookupStationName = lookupTitle
                )
                virtualGroup.rpf3CombinedSpecs[stMediaId] = spec
                virtualGroup.rpf3CombinedSpecs[slot.displayName] = spec
            }

            // Expose combined read-only icon lookup map for Talk Radio show cards as well
            virtualGroup.radioConfIconUris.clear()
            virtualGroup.radioConfIconUris.putAll(episodicGroup.radioConfIconUris)
            virtualGroup.radioConfIconUris.putAll(baseGroup.radioConfIconUris)

            virtualGroup.stationList = combinedStations

            val resolvedLogoStr = RadioConfIni.resolveIconUriPriority(
                dynamicThemeEnabled = dynamicEnabled,
                dynamicThemeIconUri = (baseThemePack?.groupLogoUri ?: epThemePack?.groupLogoUri)?.toString(),
                radioConfIconUri = (virtualGroup.radioConfSeriesLogoUri ?: virtualGroup.folderAutoLogoUri)?.toString(),
                gen4NativeIconUri = null,
                isGen4Series = false
            )
            val resolvedLogoUri = resolvedLogoStr?.let { Uri.parse(it) }
            val gExtras = Bundle().apply {
                putString("media_id", virtualGroup.mediaId)
                putInt("station_count", combinedStations.size)
                putString("series_format", "RPF3")
                putString("series_sub_era", "gen3_rpf3")
                putString(RadioConfIni.EXTRA_SERIES_ID, baseGroup.canonicalSeriesId.ifBlank { "gen3_rpf3" })
                putString(RadioConfIni.EXTRA_SERIES_FOLDER_URI, baseGroup.folderDoc.uri.toString())
                baseGroup.radioConfUri?.let { putString(RadioConfIni.EXTRA_RADIOCONF_URI, it.toString()) }
                putString(RadioConfIni.EXTRA_ICON_FOLDER, baseGroup.radioConfIconFolder)
                putString(RadioConfIni.EXTRA_BASE_DISPLAY_NAME, baseGroup.baseDisplayName.ifBlank { baseGroup.groupName })
                baseGroup.customDisplayName?.let { putString(RadioConfIni.EXTRA_CUSTOM_DISPLAY_NAME, it) }
                virtualGroup.radioConfSeriesLogoUri?.let { putString(RadioConfIni.EXTRA_SERIES_LOGO_URI, it.toString()) }
                putString(Rpf3CombineMode.EXTRA_OWNING_GROUP_ID, baseGroup.mediaItem.mediaId)
                putString(Rpf3CombineMode.EXTRA_EPISODIC_OWNING_GROUP_ID, episodicGroup.mediaItem.mediaId)
                putString(
                    Rpf3CombineMode.EXTRA_EPISODIC_OWNING_SERIES_ID,
                    episodicGroup.canonicalSeriesId.ifBlank { episodicGroup.computeCanonicalSeriesId() }
                )
                putString(Rpf3CombineMode.EXTRA_EPISODIC_OWNING_FOLDER_URI, episodicGroup.folderDoc.uri.toString())
                putString(Rpf3CombineMode.EXTRA_EPISODIC_OWNING_ICON_FOLDER, episodicGroup.radioConfIconFolder)
                episodicGroup.radioConfUri?.let {
                    putString(Rpf3CombineMode.EXTRA_EPISODIC_OWNING_RADIOCONF_URI, it.toString())
                }
            }
            val gMeta = MediaMetadata.Builder()
                .setTitle(virtualGroup.groupName)
                .setDisplayTitle(virtualGroup.groupName)
                .setIsPlayable(false)
                .setIsBrowsable(true)
                .apply { if (resolvedLogoUri != null) setArtworkUri(resolvedLogoUri) }
                .setExtras(gExtras)
                .build()
            virtualGroup.mediaItem = MediaItem.Builder()
                .setMediaId(virtualGroup.mediaId)
                .setMediaMetadata(gMeta)
                .build()

            return virtualGroup
        }
    }

    
init {
        if (!skipScan && folderDoc != null) {
            val rpfScanFiles = try {
                folderDoc.listSimpleFiles(context)
            } catch (e: Exception) {
                emptyArray()
            }
            // Run RPF7 / RPF3 detection ONCE to avoid redundant legacy guard passes inside detectRpf9Archives
            val rpf7DirChildrenCache = HashMap<String, Array<SimpleFileInfo>>()
            val detectedRpf7Files = detectRpf7Rpfs(rpfScanFiles)
            val detectedRpf7Dlc = detectRpf7DlcStations(rpfScanFiles, rpf7DirChildrenCache)
            val hasRpf7 = detectedRpf7Files.isNotEmpty() || detectedRpf7Dlc.isNotEmpty()
            val detectedRpfFiles = if (!hasRpf7) detectRpf3Rpfs(rpfScanFiles) else emptyList()
            val detectedRpf9Source = if (!hasRpf7 && detectedRpfFiles.isEmpty()) {
                detectRpf9Archives(rpfScanFiles, skipLegacyGuard = true)
            } else {
                null
            }
            val detectedGen1Pair = if (!hasRpf7 && detectedRpfFiles.isEmpty() && detectedRpf9Source == null) {
                detectGen1RawFiles(rpfScanFiles)
            } else {
                null
            }
            if (detectedRpf9Source != null) {
                if (deferColdRpf9 && !Rpf9ArchiveScanner.hasWarmCache(context, detectedRpf9Source)) {
                    setupPendingRpf9Group(rpfScanFiles, detectedRpf9Source)
                } else {
                    setupRpf9Group(rpfScanFiles, detectedRpf9Source)
                }
            } else if (hasRpf7) {
                setupRpf7Group(rpfScanFiles, detectedRpf7Files, detectedRpf7Dlc, rpf7DirChildrenCache)
            } else if (detectedRpfFiles.isNotEmpty()) {
                setupRpf3Group(rpfScanFiles, detectedRpfFiles)
            } else if (detectedGen1Pair != null) {
                setupGen1RawGroup(rpfScanFiles, detectedGen1Pair.first, detectedGen1Pair.second)
            } else {

            val simpleFiles = if (rpfScanFiles.isNotEmpty()) rpfScanFiles else try {
                folderDoc.listSimpleFiles(context)
            } catch (_: Exception) {
                emptyArray()
            }

            if (!detectGen2RawStreams(simpleFiles)) {
                setupDataFromJson(folderDoc, simpleFiles)
            }

            stationList = if (isGen2RawGroup || isRpf3Group || isGen1RawGroup || isRpf7Group) {
                getGen2RawStationsList()
            } else {
                getStationsList(folderDoc)
            }
            mediaItem = getMediaItem(folderDoc, simpleFiles, groupName)
            if (generation in 1..4 && stationList.isNotEmpty()) {
                folderAutoLogoUri = findFolderLogoUri(simpleFiles)
                syncAndApplyRadioConf(simpleFiles)
            }
        
            }
        }
    }

    private val gen1At3Archives = HashMap<String, At3AudioArchive>()

    private fun fileExtensionLower(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0 && dot < fileName.length - 1) {
            fileName.substring(dot + 1).lowercase(Locale.ROOT)
        } else {
            ""
        }
    }

    private fun readHeaderAndSize(uri: Uri, maxBytes: Int = 512): Pair<ByteArray, Long>? {
        return try {
            var fileSize = -1L
            var head: ByteArray? = null
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                fileSize = pfd.statSize
                java.io.FileInputStream(pfd.fileDescriptor).use { fis ->
                    if (fileSize < 0L) {
                        fileSize = runCatching { fis.channel.size() }.getOrDefault(-1L)
                    }
                    val buf = ByteArray(maxBytes)
                    var got = 0
                    while (got < maxBytes) {
                        val n = fis.read(buf, got, maxBytes - got)
                        if (n <= 0) break
                        got += n
                    }
                    head = if (got == maxBytes) buf else buf.copyOf(got)
                }
            }
            val bytes = head ?: return null
            if (fileSize < bytes.size.toLong()) {
                fileSize = bytes.size.toLong()
            }
            bytes to fileSize
        } catch (_: Exception) {
            null
        }
    }

    private fun detectOptionalRpf9TextBundle(
        files: Array<SimpleFileInfo>,
        getDirChildren: (SimpleFileInfo) -> Array<SimpleFileInfo>,
        claimedAuxUris: MutableSet<Uri>
    ): Rpf9TextBundleUris? {
        var roster: Uri? = null
        var english: Uri? = null
        var tidIdx: Uri? = null
        var tidStr: Uri? = null
        var englishSize = -1L

        fun scanDirForText(list: Array<SimpleFileInfo>, isDedicatedTextDir: Boolean) {
            // Pass 1: Fast canonical name matches
            for (f in list) {
                if (f.isDirectory || f.uri in claimedAuxUris) continue
                when (f.name.lowercase(Locale.ROOT)) {
                    "channel_roster_rbf0.bin" -> if (roster == null) roster = f.uri
                    "english_main.bin" -> if (english == null) { english = f.uri; englishSize = Long.MAX_VALUE }
                    "trackid_index.bin" -> if (tidIdx == null) tidIdx = f.uri
                    "trackid_strings.bin" -> if (tidStr == null) tidStr = f.uri
                }
            }
            if (roster != null && english != null && tidIdx != null && tidStr != null) return

            // Pass 2: Filename-agnostic binary header probing (`RBF0`, large/small `0DRP`, string pool)
            var probes = 0
            val maxProbes = if (isDedicatedTextDir) 32 else 48
            val pendingStrings = ArrayList<Pair<Uri, Long>>()
            for (f in list) {
                if (f.isDirectory || f.uri in claimedAuxUris) continue
                if (f.uri == roster || f.uri == english || f.uri == tidIdx || f.uri == tidStr) continue
                val ext = fileExtensionLower(f.name)
                if (ext in RPF9_SKIP_TEXT_EXTENSIONS) continue
                if (!isDedicatedTextDir && ext.isNotEmpty() && ext != "bin" && ext != "dat" && ext != "gxt2" && ext != "rbf") {
                    continue
                }
                if (probes >= maxProbes) break
                probes++
                val (head, size) = readHeaderAndSize(f.uri, 512) ?: continue
                when (Rpf9TextTableParser.classifyLooseTextHeader(head, size, f.name)) {
                    Rpf9TextTableParser.LooseTextFileKind.CHANNEL_ROSTER_RBF0 -> {
                        if (roster == null) roster = f.uri
                    }
                    Rpf9TextTableParser.LooseTextFileKind.ENGLISH_MAIN_0DRP -> {
                        if (english == null || size > englishSize) {
                            english = f.uri
                            englishSize = size
                        }
                    }
                    Rpf9TextTableParser.LooseTextFileKind.TRACKID_INDEX_0DRP -> {
                        if (tidIdx == null) tidIdx = f.uri
                    }
                    Rpf9TextTableParser.LooseTextFileKind.TRACKID_STRINGS_CANDIDATE -> {
                        if (tidStr == null) pendingStrings.add(f.uri to size)
                    }
                    Rpf9TextTableParser.LooseTextFileKind.NONE -> Unit
                }
            }
            if (tidStr == null && pendingStrings.isNotEmpty() && (isDedicatedTextDir || tidIdx != null)) {
                // Pick the largest plausible NUL-delimited string pool candidate
                tidStr = pendingStrings.maxByOrNull { it.second }?.first
            }
        }

        val dedicatedDirs = files.filter {
            it.isDirectory && (it.name.equals("text_bundle", ignoreCase = true) || it.name.equals("text", ignoreCase = true))
        }.sortedBy { if (it.name.equals("text_bundle", ignoreCase = true)) 0 else 1 }

        for (d in dedicatedDirs) {
            scanDirForText(getDirChildren(d), isDedicatedTextDir = true)
        }
        if (roster == null || english == null || tidIdx == null) {
            scanDirForText(files, isDedicatedTextDir = false)
        }

        val tb = Rpf9TextBundleUris(roster, english, tidIdx, tidStr)
        if (!tb.hasAny()) return null
        roster?.let { claimedAuxUris.add(it) }
        english?.let { claimedAuxUris.add(it) }
        tidIdx?.let { claimedAuxUris.add(it) }
        tidStr?.let { claimedAuxUris.add(it) }
        return tb
    }

    private fun detectLooseRpf9Config(
        files: Array<SimpleFileInfo>,
        getDirChildren: (SimpleFileInfo) -> Array<SimpleFileInfo>,
        claimedAuxUris: MutableSet<Uri>
    ): Rpf9LooseConfigUris? {
        fun scanDirForConfig(list: Array<SimpleFileInfo>): Rpf9LooseConfigUris? {
            var musicUri: Uri? = null
            var musicSize = -1L
            var soundsUri: Uri? = null
            var soundsSize = -1L
            var speech2Uri: Uri? = null
            var speech2Size = -1L
            var packListUri: Uri? = null

            // Prioritize files with likely config/hash names first when directory is very large
            val candidates = list.filter { f ->
                if (f.isDirectory || f.uri in claimedAuxUris) return@filter false
                val ext = fileExtensionLower(f.name)
                ext !in RPF9_SKIP_CONFIG_EXTENSIONS
            }.sortedBy { f ->
                val l = f.name.lowercase(Locale.ROOT)
                when {
                    l.contains("music") || l.contains("sounds") || l.contains("speech") || l.contains("packlist") -> 0
                    l.contains("496e2f48") || l.contains("b8ba0ec1") || l.contains("5ad22cf2") || l.contains("76b295e3") -> 0
                    else -> 1
                }
            }

            var probes = 0
            for (f in candidates) {
                if (probes >= 64) break
                probes++
                val (head, size) = readHeaderAndSize(f.uri, 512) ?: continue
                when (Rpf9ArchiveScanner.classifyLooseConfigHeader(head, size)) {
                    Rpf9ArchiveScanner.LooseConfigKind.MUSIC_REL -> {
                        if (size > musicSize) {
                            musicUri = f.uri
                            musicSize = size
                        }
                    }
                    Rpf9ArchiveScanner.LooseConfigKind.SOUNDS_REL -> {
                        if (size > soundsSize) {
                            soundsUri = f.uri
                            soundsSize = size
                        }
                    }
                    Rpf9ArchiveScanner.LooseConfigKind.SPEECH2_REL -> {
                        if (size > speech2Size) {
                            speech2Uri = f.uri
                            speech2Size = size
                        }
                    }
                    Rpf9ArchiveScanner.LooseConfigKind.PACKLIST -> {
                        if (packListUri == null) packListUri = f.uri
                    }
                    Rpf9ArchiveScanner.LooseConfigKind.NONE -> Unit
                }
            }

            val m = musicUri ?: return null
            val s = soundsUri ?: return null
            claimedAuxUris.add(m)
            claimedAuxUris.add(s)
            speech2Uri?.let { claimedAuxUris.add(it) }
            packListUri?.let { claimedAuxUris.add(it) }
            return Rpf9LooseConfigUris(
                musicRelUri = m,
                soundsRelUri = s,
                speech2RelUri = speech2Uri,
                packListUri = packListUri
            )
        }

        // Priority 1: `config/` and `audio_rel/` subdirs
        val primaryDirs = files.filter {
            it.isDirectory && (it.name.equals("config", ignoreCase = true) || it.name.equals("audio_rel", ignoreCase = true))
        }.sortedBy { if (it.name.equals("config", ignoreCase = true)) 0 else 1 }
        for (d in primaryDirs) {
            scanDirForConfig(getDirChildren(d))?.let { return it }
        }

        // Priority 2: root folder
        scanDirForConfig(files)?.let { return it }

        // Priority 3: any other small depth-1 subdir (handling custom extraction tool config folder names)
        for (d in files.filter { it.isDirectory }.sortedBy { it.name.lowercase(Locale.ROOT) }) {
            val l = d.name.lowercase(Locale.ROOT)
            if (l in RPF9_AUX_SUBDIRS) continue
            val children = getDirChildren(d)
            if (children.size in 2..40) {
                scanDirForConfig(children)?.let { return it }
            }
        }
        return null
    }

    /**
     * Universal modding-tool-agnostic Gen4 archive & loose-ADAT detector (Modes 1, 2 & 3).
     *
     * Auto-detects purely by binary headers (ZERO reliance on hardcoded filenames), up to
     * 2 subfolders deep, with a strict RPF7/RPF3 isolation guard so legacy archive/AWC folders
     * can NEVER be misclassified as Gen4.
     */
    private fun detectRpf9Archives(
        files: Array<SimpleFileInfo>,
        skipLegacyGuard: Boolean = false
    ): Rpf9ArchiveSource? {
        // Strict RPF7 / RPF3 Isolation Guard FIRST
        if (!skipLegacyGuard && (
            detectRpf7Rpfs(files).isNotEmpty() ||
                detectRpf7DlcStations(files).isNotEmpty() ||
                detectRpf3Rpfs(files).isNotEmpty()
            )
        ) {
            return null
        }

        val dirChildrenCache = HashMap<String, Array<SimpleFileInfo>>()
        val getDirChildren: (SimpleFileInfo) -> Array<SimpleFileInfo> = { dir ->
            dirChildrenCache.getOrPut(dir.id) { listChildFilesForDoc(folderDoc, context, dir) }
        }
        val claimedAuxUris = HashSet<Uri>()

        var outerIntactFile: SimpleFileInfo? = null
        var configRpfFile: SimpleFileInfo? = null
        val dataRpfCandidates = ArrayList<Pair<SimpleFileInfo, Long>>()
        val seenDataUris = HashSet<Uri>()
        val audioEntries = ArrayList<Rpf9PackFile>()
        val seenAudioUris = HashSet<Uri>()

        fun addDataRpfCandidate(file: SimpleFileInfo, sizeBytes: Long) {
            if (seenDataUris.add(file.uri)) {
                dataRpfCandidates.add(file to sizeBytes)
            }
        }

        fun resolveRankedDataRpfs(): Pair<SimpleFileInfo?, List<Uri>> {
            if (dataRpfCandidates.isEmpty()) return null to emptyList()
            val order = Rpf9ArchiveScanner.orderDataRpfCandidates(
                dataRpfCandidates.map { it.first.name to it.second }
            )
            val primary = order.firstOrNull()?.let { dataRpfCandidates[it].first }
            val extras = order.drop(1)
                .filter { dataRpfCandidates[it].second >= 1_048_576L }
                .map { dataRpfCandidates[it].first.uri }
            return primary to extras
        }

        // Pass 1: Probe root `.rpf` files purely by binary content
        val rootRpfs = files.filter { !it.isDirectory && fileExtensionLower(it.name) == "rpf" }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
        for (f in rootRpfs) {
            val (role, fSize) = Rpf9ArchiveScanner.probeUriRoleWithSize(context, f.uri)
            when (role) {
                Rpf9ArchiveScanner.Rpf9FileRole.LEGACY_RPF -> return null
                Rpf9ArchiveScanner.Rpf9FileRole.OUTER_INTACT_RPF9 -> {
                    if (outerIntactFile == null) outerIntactFile = f
                }
                Rpf9ArchiveScanner.Rpf9FileRole.STANDALONE_CONFIG_RPF9 -> {
                    if (configRpfFile == null) configRpfFile = f
                }
                Rpf9ArchiveScanner.Rpf9FileRole.DATA_RPF9 -> {
                    addDataRpfCandidate(f, fSize)
                }
                Rpf9ArchiveScanner.Rpf9FileRole.AUDIO_PACK_RPF9 -> {
                    if (seenAudioUris.add(f.uri)) {
                        audioEntries.add(Rpf9PackFile(f.name, f.uri, Rpf9EntryFileKind.RPF9_ARCHIVE))
                    }
                }
                else -> Unit
            }
        }

        // Mode 1 fast path: single intact outer `9FPR` archive (any filename)
        if (outerIntactFile != null) {
            val (primaryDataFile, extraDataUris) = resolveRankedDataRpfs()
            claimedAuxUris.add(outerIntactFile.uri)
            for ((df, _) in dataRpfCandidates) claimedAuxUris.add(df.uri)
            val textBundle = detectOptionalRpf9TextBundle(files, getDirChildren, claimedAuxUris)
            GTRadioLogger.log(
                "detectRpf9Archives: Detected gen4 Mode 1 (intact) in '${folderDoc.name}' " +
                    "(dataRpf=${primaryDataFile?.name ?: "none"}, extraData=${extraDataUris.size}, textBundle=${textBundle != null})"
            )
            return Rpf9ArchiveSource(
                configRpfUri = outerIntactFile.uri,
                packFiles = listOf(Rpf9PackFile(outerIntactFile.name, outerIntactFile.uri, Rpf9EntryFileKind.RPF9_ARCHIVE)),
                isModular = false,
                dataRpfUri = primaryDataFile?.uri,
                textBundle = textBundle,
                looseConfig = null,
                sourceMode = Rpf9SourceMode.INTACT_RPF9,
                extraDataRpfUris = extraDataUris
            )
        }

        // Pass 2: Search depth-1 subfolders (`config/` first, then small custom folders) for standalone `9FPR` config
        if (configRpfFile == null) {
            val depth1Dirs = files.filter { it.isDirectory }.sortedWith(
                compareBy<SimpleFileInfo>(
                    { if (it.name.equals("config", ignoreCase = true)) 0 else 1 },
                    { it.name.lowercase(Locale.ROOT) }
                )
            )
            for (d in depth1Dirs) {
                val l = d.name.lowercase(Locale.ROOT)
                if (l == "icons" || l == "sfx" || l == "text_bundle" || l == "text") continue
                val children = getDirChildren(d)
                val subRpfs = children.filter { !it.isDirectory && fileExtensionLower(it.name) == "rpf" }
                if (subRpfs.isEmpty()) continue
                if (l != "config" && subRpfs.size > 16) continue
                for (f in subRpfs) {
                    val (role, fSize) = Rpf9ArchiveScanner.probeUriRoleWithSize(context, f.uri)
                    when (role) {
                        Rpf9ArchiveScanner.Rpf9FileRole.LEGACY_RPF -> return null
                        Rpf9ArchiveScanner.Rpf9FileRole.STANDALONE_CONFIG_RPF9 -> {
                            if (configRpfFile == null) configRpfFile = f
                        }
                        Rpf9ArchiveScanner.Rpf9FileRole.DATA_RPF9 -> {
                            addDataRpfCandidate(f, fSize)
                        }
                        else -> Unit
                    }
                }
                if (configRpfFile != null) break
            }
        }

        configRpfFile?.let { claimedAuxUris.add(it.uri) }
        for ((df, _) in dataRpfCandidates) claimedAuxUris.add(df.uri)

        // Pass 3: Fallback to loose decoded `audio_rel` files (`music_common` v86 + `sounds_common` v166)
        val looseConfig = if (configRpfFile == null) {
            detectLooseRpf9Config(files, getDirChildren, claimedAuxUris)
        } else {
            null
        }

        // Hard Gen4 Config Gate: NEVER classify any folder without verified Gen4 config metadata
        if (configRpfFile == null && looseConfig == null) {
            return null
        }

        // Pass 4: Filename-agnostic text discovery (`text_bundle/`, `text/`, or root)
        val textBundle = detectOptionalRpf9TextBundle(files, getDirChildren, claimedAuxUris)

        // Pass 5: Universal Audio File Discovery (depths 0, 1, 2; named/hex `.rpf`, `.adat`, `.awc`, extensionless)
        var foundLegacyRpf = false
        fun collectAudioFromDir(dirFiles: Array<SimpleFileInfo>, parentFolderHint: String, isRoot: Boolean) {
            if (foundLegacyRpf) return

            val rpfCandidates = ArrayList<SimpleFileInfo>()
            val adatCandidates = ArrayList<SimpleFileInfo>()
            val extlessCandidates = ArrayList<SimpleFileInfo>()

            for (f in dirFiles) {
                if (f.isDirectory || f.uri in claimedAuxUris || f.uri in seenAudioUris) continue
                val ext = fileExtensionLower(f.name)
                when {
                    ext == "rpf" -> if (!isRoot) rpfCandidates.add(f) // root `.rpf`s already probed in Pass 1
                    ext == "adat" || ext == "awc" -> adatCandidates.add(f)
                    ext.isEmpty() -> extlessCandidates.add(f)
                    ext in RPF9_SKIP_AUDIO_EXTENSIONS -> Unit
                    else -> Unit
                }
            }

            // (a) Modular `9FPR` packs (named `Core.RadioStation.*.rpf` OR hex-named `0x....rpf`)
            var namedSampleVerified = 0
            for (f in rpfCandidates) {
                val lower = f.name.lowercase(Locale.ROOT)
                if (lower.startsWith("core.radiostation.") && namedSampleVerified >= 3) {
                    if (seenAudioUris.add(f.uri)) {
                        audioEntries.add(Rpf9PackFile(f.name, f.uri, Rpf9EntryFileKind.RPF9_ARCHIVE))
                    }
                    continue
                }
                val (role, fSize) = Rpf9ArchiveScanner.probeUriRoleWithSize(context, f.uri)
                when (role) {
                    Rpf9ArchiveScanner.Rpf9FileRole.LEGACY_RPF -> {
                        foundLegacyRpf = true
                        return
                    }
                    Rpf9ArchiveScanner.Rpf9FileRole.AUDIO_PACK_RPF9 -> {
                        if (lower.startsWith("core.radiostation.")) namedSampleVerified++
                        if (seenAudioUris.add(f.uri)) {
                            audioEntries.add(Rpf9PackFile(f.name, f.uri, Rpf9EntryFileKind.RPF9_ARCHIVE))
                        }
                    }
                    Rpf9ArchiveScanner.Rpf9FileRole.DATA_RPF9 -> {
                        addDataRpfCandidate(f, fSize)
                        claimedAuxUris.add(f.uri)
                    }
                    else -> Unit
                }
            }

            // (b) Loose `.adat` / `.awc` files — verify Gen4 Opus (`0x0B`) on up to 3 samples to protect RPF7 `.awc`
            if (adatCandidates.isNotEmpty()) {
                var opusVerified = false
                val sampleCount = minOf(3, adatCandidates.size)
                val step = maxOf(1, adatCandidates.size / sampleCount)
                var sIdx = 0
                var checked = 0
                while (sIdx < adatCandidates.size && checked < sampleCount) {
                    if (Rpf9AdatParser.isGen4OpusAdatUri(context, adatCandidates[sIdx].uri)) {
                        opusVerified = true
                        break
                    }
                    sIdx += step
                    checked++
                }
                if (opusVerified) {
                    for (f in adatCandidates) {
                        if (seenAudioUris.add(f.uri)) {
                            audioEntries.add(Rpf9PackFile(parentFolderHint, f.uri, Rpf9EntryFileKind.LOOSE_ADAT))
                        }
                    }
                }
            }

            // (c) Extensionless hex-hash files (`ADAT` or `9FPR` without extension)
            if (extlessCandidates.isNotEmpty()) {
                if (extlessCandidates.size <= 40) {
                    for (f in extlessCandidates) {
                        when (Rpf9ArchiveScanner.probeUriRole(context, f.uri)) {
                            Rpf9ArchiveScanner.Rpf9FileRole.LEGACY_RPF -> {
                                foundLegacyRpf = true
                                return
                            }
                            Rpf9ArchiveScanner.Rpf9FileRole.GEN4_ADAT -> {
                                if (seenAudioUris.add(f.uri)) {
                                    audioEntries.add(Rpf9PackFile(parentFolderHint, f.uri, Rpf9EntryFileKind.LOOSE_ADAT))
                                }
                            }
                            Rpf9ArchiveScanner.Rpf9FileRole.AUDIO_PACK_RPF9 -> {
                                if (seenAudioUris.add(f.uri)) {
                                    audioEntries.add(Rpf9PackFile(f.name, f.uri, Rpf9EntryFileKind.RPF9_ARCHIVE))
                                }
                            }
                            else -> Unit
                        }
                    }
                } else {
                    var adatHits = 0
                    var rpfHits = 0
                    val sampleStep = maxOf(1, extlessCandidates.size / 24)
                    var idx = 0
                    while (idx < extlessCandidates.size) {
                        when (Rpf9ArchiveScanner.probeUriRole(context, extlessCandidates[idx].uri)) {
                            Rpf9ArchiveScanner.Rpf9FileRole.LEGACY_RPF -> {
                                foundLegacyRpf = true
                                return
                            }
                            Rpf9ArchiveScanner.Rpf9FileRole.GEN4_ADAT -> adatHits++
                            Rpf9ArchiveScanner.Rpf9FileRole.AUDIO_PACK_RPF9 -> rpfHits++
                            else -> Unit
                        }
                        idx += sampleStep
                    }
                    when {
                        adatHits > 0 && rpfHits == 0 -> {
                            for (f in extlessCandidates) {
                                if (seenAudioUris.add(f.uri)) {
                                    audioEntries.add(Rpf9PackFile(parentFolderHint, f.uri, Rpf9EntryFileKind.LOOSE_ADAT))
                                }
                            }
                        }
                        rpfHits > 0 && adatHits == 0 -> {
                            for (f in extlessCandidates) {
                                if (seenAudioUris.add(f.uri)) {
                                    audioEntries.add(Rpf9PackFile(f.name, f.uri, Rpf9EntryFileKind.RPF9_ARCHIVE))
                                }
                            }
                        }
                        adatHits > 0 && rpfHits > 0 -> {
                            for (f in extlessCandidates) {
                                when (Rpf9ArchiveScanner.probeUriRole(context, f.uri)) {
                                    Rpf9ArchiveScanner.Rpf9FileRole.GEN4_ADAT -> {
                                        if (seenAudioUris.add(f.uri)) {
                                            audioEntries.add(Rpf9PackFile(parentFolderHint, f.uri, Rpf9EntryFileKind.LOOSE_ADAT))
                                        }
                                    }
                                    Rpf9ArchiveScanner.Rpf9FileRole.AUDIO_PACK_RPF9 -> {
                                        if (seenAudioUris.add(f.uri)) {
                                            audioEntries.add(Rpf9PackFile(f.name, f.uri, Rpf9EntryFileKind.RPF9_ARCHIVE))
                                        }
                                    }
                                    else -> Unit
                                }
                            }
                        }
                    }
                }
            }
        }

        // Depth 0 (root)
        collectAudioFromDir(files, parentFolderHint = "", isRoot = true)
        if (foundLegacyRpf) return null

        // Depth 1 & Depth 2 subfolders (skipping aux dirs)
        val depth1Dirs = files.filter { it.isDirectory }.sortedBy { it.name.lowercase(Locale.ROOT) }
        for (d1 in depth1Dirs) {
            if (foundLegacyRpf) return null
            val d1Lower = d1.name.lowercase(Locale.ROOT)
            if (d1Lower in RPF9_AUX_SUBDIRS) continue
            val d1Children = getDirChildren(d1)
            collectAudioFromDir(d1Children, parentFolderHint = d1.name, isRoot = false)
            if (foundLegacyRpf) return null

            val depth2Dirs = d1Children.filter { it.isDirectory }.sortedBy { it.name.lowercase(Locale.ROOT) }
            for (d2 in depth2Dirs) {
                if (foundLegacyRpf) return null
                val d2Lower = d2.name.lowercase(Locale.ROOT)
                if (d2Lower in RPF9_AUX_SUBDIRS) continue
                val d2Children = getDirChildren(d2)
                collectAudioFromDir(d2Children, parentFolderHint = d2.name, isRoot = false)
            }
        }
        if (foundLegacyRpf || audioEntries.isEmpty()) return null

        val sortedEntries = audioEntries.sortedWith(
            compareBy<Rpf9PackFile>(
                { it.kind.ordinal },
                { it.packName.lowercase(Locale.ROOT) },
                { it.uri.toString() }
            )
        )
        val (primaryDataFile, extraDataUris) = resolveRankedDataRpfs()
        val hasLooseAdat = sortedEntries.any { it.kind == Rpf9EntryFileKind.LOOSE_ADAT }
        val sourceMode = if (hasLooseAdat) Rpf9SourceMode.LOOSE_ADAT else Rpf9SourceMode.MODULAR_RPF9
        GTRadioLogger.log(
            "detectRpf9Archives: Detected gen4 $sourceMode in '${folderDoc.name}' " +
                "(${sortedEntries.size} audio files, configRpf=${configRpfFile != null}, " +
                "looseConfig=${looseConfig != null}, textBundle=${textBundle != null}, dataRpf=${primaryDataFile?.name ?: "none"})"
        )
        return Rpf9ArchiveSource(
            configRpfUri = configRpfFile?.uri,
            packFiles = sortedEntries,
            isModular = true,
            dataRpfUri = primaryDataFile?.uri,
            textBundle = textBundle,
            looseConfig = looseConfig,
            sourceMode = sourceMode,
            extraDataRpfUris = extraDataUris
        )
    }

    private fun resolvedFormatType(): String = when {
        isGen1RawGroup -> "GEN1_RAW"
        isGen2RawGroup -> "GEN2_RAW"
        isRpf3Group -> "RPF3"
        isRpf7Group -> "RPF7"
        isRpf9Group -> "RPF9"
        else -> when (generation) {
            1 -> "GEN1_FOLDER"
            2 -> "GEN2_FOLDER"
            3 -> "GEN3_FOLDER"
            else -> "GEN2_FOLDER"
        }
    }

    private fun resolveFolderDisplayName(fallbackName: String): String {
        val direct = folderDoc.name?.trim().orEmpty()
        if (direct.isNotEmpty() && direct.lowercase(Locale.ROOT) !in GENERIC_SUBFOLDER_NAMES) {
            return cleanFolderDisplayName(direct, fallbackName)
        }
        val parent = runCatching { folderDoc.parentFile }.getOrNull()
        val parentName = parent?.name?.trim().orEmpty()
        if (parentName.isNotEmpty() && parentName.lowercase(Locale.ROOT) !in GENERIC_SUBFOLDER_NAMES) {
            return cleanFolderDisplayName(parentName, fallbackName)
        }
        val grandName = runCatching { parent?.parentFile?.name?.trim().orEmpty() }.getOrDefault("")
        return cleanFolderDisplayName(grandName, fallbackName)
    }

    private fun setupPendingRpf9Group(
        allFiles: Array<SimpleFileInfo>,
        source: Rpf9ArchiveSource
    ) {
        isRpf9Group = true
        generation = 4
        seriesSubEra = "gen4_rpf9"
        rpf9ArchiveSource = source
        rpf9AudioUri = source.configRpfUri ?: source.anchorConfigUri
        rpf9DataUri = source.dataRpfUri
        pendingRpf9ScanFiles = allFiles
        cachedFolderFingerprint = computeFolderFingerprint(folderDoc, context, allFiles) ?: ""
        groupName = resolveFolderDisplayName("Gen4 Radio")
        val archiveId = Rpf9StreamRegistry.registerSource(
            context.applicationContext,
            source.anchorConfigUri,
            source.packFiles.map { it.uri }
        )
        mediaId = "rpf9_$archiveId"
        isIndexing = true
        isValid = true

        val themePack = DynamicThemeManager.getCachedThemeForSeries(groupName)
        val logoUri = findFolderLogoUri(allFiles) ?: themePack?.groupLogoUri
        val groupMeta = MediaMetadata.Builder()
            .setTitle(groupName)
            .setDisplayTitle(groupName)
            .setSubtitle("Indexing audio archive...")
            .setIsPlayable(false)
            .setIsBrowsable(true)
            .apply {
                if (logoUri != null) setArtworkUri(logoUri)
            }
            .setExtras(Bundle().apply {
                putString("media_id", mediaId)
                putBoolean("is_indexing", true)
                putString("series_format", resolvedFormatType())
                if (seriesSubEra.isNotBlank()) {
                    putString("series_sub_era", seriesSubEra)
                }
            })
            .build()
        mediaItem = MediaItem.Builder().setMediaId(mediaId).setMediaMetadata(groupMeta).build()
        GTRadioLogger.log("[SCAN] Emitted live indexing card for Gen4 group '$groupName' ($mediaId)")
    }

    internal fun startRpf9IndexingAsync(
        scope: CoroutineScope,
        onCompleted: suspend (StationGroup) -> Unit
    ): Deferred<Rpf9SeriesIndex?> {
        rpf9IndexDeferred?.let { return it }
        synchronized(rpf9IndexingLock) {
            rpf9IndexDeferred?.let { return it }
            val deferred = scope.async(Dispatchers.IO) {
                val idx = completeRpf9IndexingSync()
                onCompleted(this@StationGroup)
                idx
            }
            rpf9IndexDeferred = deferred
            return deferred
        }
    }

    private fun completeRpf9IndexingSync(): Rpf9SeriesIndex? {
        val source = rpf9ArchiveSource ?: return null
        val files = pendingRpf9ScanFiles ?: try {
            folderDoc.listSimpleFiles(context)
        } catch (_: Exception) {
            emptyArray()
        }
        val index = Rpf9ArchiveScanner.loadOrScan(context, source)
        if (index == null || index.stations.isEmpty()) {
            GTRadioLogger.w("completeRpf9IndexingSync: Scan produced 0 stations for '$groupName'")
            isIndexing = false
            isValid = false
            pendingRpf9ScanFiles = null
            return null
        }
        populateRpf9FromIndex(files, source, index)
        isIndexing = false
        pendingRpf9ScanFiles = null
        return index
    }

    private fun setupRpf9Group(
        allFiles: Array<SimpleFileInfo>,
        source: Rpf9ArchiveSource
    ) {
        val index = Rpf9ArchiveScanner.loadOrScan(context, source)
        if (index == null || index.stations.isEmpty()) {
            GTRadioLogger.w("setupRpf9Group: Scan produced 0 stations for '${folderDoc.name}'")
            isValid = false
            return
        }
        populateRpf9FromIndex(allFiles, source, index)
    }

    private fun populateRpf9FromIndex(
        allFiles: Array<SimpleFileInfo>,
        source: Rpf9ArchiveSource,
        index: Rpf9SeriesIndex
    ) {
        val previousArchiveId = rpf9SeriesIndex?.archiveId?.takeIf { it.isNotBlank() }
        isRpf9Group = true
        generation = 4
        seriesSubEra = "gen4_rpf9"
        rpf9ArchiveSource = source
        rpf9AudioUri = source.configRpfUri ?: source.anchorConfigUri
        rpf9DataUri = source.dataRpfUri
        rpf9SeriesIndex = index
        if (cachedFolderFingerprint.isBlank()) {
            cachedFolderFingerprint = computeFolderFingerprint(folderDoc, context, allFiles) ?: ""
        }
        groupName = resolveFolderDisplayName("Gen4 Radio")
        mediaId = "rpf9_${index.archiveId}"

        // Extract-once native RPF9 texture icons (and optional user icons/ overrides) off the main thread
        Rpf9TtpfIconLoader.extractOrLoadIcons(context, index.archiveId, allFiles, index, folderDoc)
        if (previousArchiveId != null && previousArchiveId != index.archiveId) {
            runCatching {
                val oldDir = java.io.File(context.applicationContext.filesDir, "rpf9_icons_$previousArchiveId")
                if (oldDir.isDirectory) {
                    oldDir.deleteRecursively()
                    GTRadioLogger.log("[RPF9-ICON] Pruned replaced archive icon cache: rpf9_icons_$previousArchiveId")
                }
            }
        }

        val dynamicThemeEnabled = DynamicThemeManager.isDynamicThemeEnabled(context)
        val themePack = DynamicThemeManager.getCachedThemeForSeries(groupName)
        val logoUri = findFolderLogoUri(allFiles) ?: themePack?.groupLogoUri

        val rebuiltStations = ArrayList<MediaItem>(index.stations.size)
        val rebuiltHashes = HashMap<String, Int>(index.stations.size * 2)

        for (st in index.stations) {
            val hashHex = String.format(Locale.ROOT, "%08x", st.stationHash)
            val stMediaId = "rpf9_${index.archiveId}_$hashHex"
            val themeIconUri = themePack?.let {
                DynamicThemeManager.resolveStationIconUri(it.stationIconUris, st.displayName)
            }
            val nativeIconUri = Rpf9TtpfIconLoader.getCachedIconUri(index.archiveId, st.displayName)
            val iconUri = if (dynamicThemeEnabled) {
                themeIconUri ?: nativeIconUri
            } else {
                nativeIconUri ?: themeIconUri
            }

            val meta = MediaMetadata.Builder()
                .setTitle(st.displayName)
                .setDisplayTitle(st.displayName)
                .setSubtitle(groupName)
                .setArtist(groupName)
                .setAlbumTitle(groupName)
                .setIsPlayable(true)
                .setIsBrowsable(false)
                .apply {
                    if (iconUri != null) setArtworkUri(iconUri)
                }
                .setExtras(Bundle().apply {
                    putString("media_id", stMediaId)
                    putString("group_name", groupName)
                    putString("series_format", resolvedFormatType())
                    putString("series_sub_era", seriesSubEra)
                })
                .build()

            rebuiltStations.add(MediaItem.Builder().setMediaId(stMediaId).setMediaMetadata(meta).build())
            rebuiltHashes[stMediaId] = st.stationHash
            rebuiltHashes[st.displayName] = st.stationHash
        }

        stationList = rebuiltStations
        rpf9StationHashes.clear()
        rpf9StationHashes.putAll(rebuiltHashes)

        if (stationList.isNotEmpty()) {
            isIndexing = false
            folderAutoLogoUri = findFolderLogoUri(allFiles)
            val groupMeta = MediaMetadata.Builder()
                .setTitle(groupName)
                .setDisplayTitle(groupName)
                .setIsPlayable(false)
                .setIsBrowsable(true)
                .apply {
                    if (logoUri != null) setArtworkUri(logoUri)
                }
                .setExtras(Bundle().apply {
                    putString("media_id", mediaId)
                    putBoolean("is_indexing", false)
                    putInt("station_count", stationList.size)
                    putString("series_format", resolvedFormatType())
                    if (seriesSubEra.isNotBlank()) {
                        putString("series_sub_era", seriesSubEra)
                    }
                })
                .build()
            mediaItem = MediaItem.Builder().setMediaId(mediaId).setMediaMetadata(groupMeta).build()
            isValid = true
            syncAndApplyRadioConf(allFiles)
        }
    }

    internal fun computeCanonicalSeriesId(): String {
        val id = RadioConfIni.canonicalSeriesId(
            seriesSubEra = seriesSubEra,
            formatType = resolvedFormatType(),
            generation = generation,
            gen1GameCode = gen1GameCode
        )
        canonicalSeriesId = id
        return id
    }

    private fun defaultEraFallbackLabel(): String = when {
        isRpf9Group || generation == 4 -> "Gen4 Radio"
        isRpf7Group -> "Gen3.2 Radio"
        isRpf3Group -> "Gen3.1 Radio"
        isGen2RawGroup || generation == 2 -> "Gen2 Radio"
        isGen1RawGroup || generation == 1 -> "Gen1 Radio"
        else -> "Radio Library"
    }

    fun stationEntryKey(st: MediaItem): String {
        st.mediaMetadata.extras?.getString(RadioConfIni.EXTRA_ENTRY_KEY)
            ?.takeIf { it.isNotBlank() }
            ?.let { return RadioConfIni.normalizeEntryKey(it) }
        val title = st.mediaMetadata.title?.toString().orEmpty()
        val raw = when {
            isGen1RawGroup -> gen1StationFiles[st.mediaId]?.name ?: title
            isGen2RawGroup -> st.mediaId.substringAfter("#SA_RAW#", title)
            isRpf3Group -> rpf3StationKeys[st.mediaId] ?: title
            isRpf7Group -> rpf7StationKeys[st.mediaId] ?: title
            isRpf9Group -> {
                val h = rpf9StationHashes[st.mediaId]
                val stEntry = h?.let { rpf9SeriesIndex?.getStationByHash(it) }
                stEntry?.displayName?.takeIf { it.isNotBlank() } ?: title
            }
            else -> title
        }
        return RadioConfIni.normalizeEntryKey(raw).ifEmpty { RadioConfIni.normalizeEntryKey(title) }
    }

    fun resolveRadioConfIconUri(vararg rawKeys: String?): Uri? {
        if (radioConfIconUris.isEmpty()) return null
        for (raw in rawKeys) {
            val k = RadioConfIni.normalizeEntryKey(raw)
            if (k.isNotEmpty()) {
                radioConfIconUris[k]?.let { return it }
            }
        }
        return null
    }

    private fun collectRadioConfKeySpecs(): List<RadioConfKeySpec> {
        val specs = ArrayList<RadioConfKeySpec>(stationList.size + 16)
        val seen = HashSet<String>()
        fun addSpec(rawKey: String?, displayName: String) {
            val k = RadioConfIni.normalizeEntryKey(rawKey)
            if (k.isNotEmpty() && seen.add(k)) {
                specs.add(RadioConfKeySpec(k, displayName))
            }
        }
        for (st in stationList) {
            val title = st.mediaMetadata.title?.toString().orEmpty()
            addSpec(stationEntryKey(st), title)
        }
        // Include bundled Talk Radio shows for this series (if non-Gen1)
        if (!isGen1RawGroup && generation != 1) {
            val talkSeriesKeys = when {
                isGen2RawGroup -> listOf("gen2")
                isRpf3Group -> if (seriesSubEra == "gen3_rpf3_exp") listOf("gen3_rpf3_exp", "gen3_eflc", "gen3_rpf3") else listOf("gen3_rpf3")
                isRpf7Group -> listOf("gen3_rpf7")
                isRpf9Group -> listOf(TalkShowRepository.SERIES_GEN4_RPF9)
                else -> emptyList()
            }
            if (talkSeriesKeys.isNotEmpty()) {
                runCatching { TalkShowRepository.ensureLoaded(context) }
                for (sk in talkSeriesKeys) {
                    for (show in TalkShowRepository.getCachedShowsForSeries(sk)) {
                        addSpec(show.showId, show.showTitle)
                    }
                }
            }
        }
        // Include Gen4 Talk Shows, Podcasts and Club Mixes when indexed
        rpf9SeriesIndex?.let { idx ->
            for (st in idx.stations) {
                for (show in st.talkShows) {
                    if (show.episodes.isNotEmpty()) {
                        addSpec(show.showId, show.showTitle)
                    }
                }
            }
            for (pod in idx.podcasts) {
                if (pod.episodes.isNotEmpty()) {
                    addSpec(pod.channelId, pod.displayName)
                }
            }
            for (mix in idx.mixes) {
                if (mix.clips.isNotEmpty() || mix.unmixedClips.isNotEmpty()) {
                    addSpec(mix.channelId, mix.displayName)
                }
            }
        }
        return specs
    }

    /**
     * Reads, validates, auto-generates (on first scan with write permission), or line-preservingly
     * merges `<SeriesFolder>/radioconf.ini`, then rebuilds group and station `MediaItem` metadata
     * with strict display-name and 4-tier icon resolution priority.
     */
    internal fun syncAndApplyRadioConf(folderFiles: Array<SimpleFileInfo>?) {
        val seriesId = computeCanonicalSeriesId()
        val eraFallback = defaultEraFallbackLabel()
        baseDisplayName = RadioConfIni.resolveSeriesDisplayName(
            confDisplayName = null,
            upstreamJsonName = upstreamJsonName,
            cleanedFolderName = resolveFolderDisplayName(eraFallback),
            eraFallback = eraFallback
        )
        val keySpecs = collectRadioConfKeySpecs()

        val existing = RadioConfIni.readIniFromFolder(context, folderDoc, folderFiles)
        if (existing != null) {
            val (iniUri, iniText) = existing
            when (val parsed = RadioConfIni.parseAndValidate(iniText, seriesId)) {
                is RadioConfParseResult.Valid -> {
                    val conf = parsed.data
                    radioConfUri = iniUri
                    radioConfIconFolder = conf.iconFolder
                    customDisplayName = conf.displayName.takeIf { it.isNotBlank() }

                    val (resolvedLogo, resolvedIcons) = RadioConfIni.resolveConfiguredIconUris(
                        context = context,
                        folderDoc = folderDoc,
                        conf = conf,
                        cachedFolderFiles = folderFiles
                    )
                    radioConfSeriesLogoUri = resolvedLogo
                    radioConfIconUris.clear()
                    radioConfIconUris.putAll(resolvedIcons)

                    // Line-preserving self-heal (Gen1 sub-era migration) & rescan merge when writeable
                    val baseIniForMerge = if (parsed.healedFromSeriesId != null) {
                        RadioConfIni.updateSeriesIdInPlace(iniText, seriesId)
                    } else {
                        iniText
                    }
                    val merged = RadioConfIni.mergeMissingKeys(baseIniForMerge, seriesId, keySpecs)
                    val textToWrite = merged ?: if (parsed.healedFromSeriesId != null) baseIniForMerge else null
                    if (textToWrite != null && RadioConfIni.hasSafWritePermission(context, folderDoc.uri.toString())) {
                        RadioConfIni.writeIniToFolderSafe(context, folderDoc, textToWrite, folderFiles)
                        if (parsed.healedFromSeriesId != null) {
                            GTRadioLogger.log(
                                "[RADIOCONF] Self-healed Gen1 series_id '${parsed.healedFromSeriesId}' -> '$seriesId' for '$baseDisplayName' preserving user settings."
                            )
                        }
                    }
                }
                is RadioConfParseResult.SeriesIdMismatch, RadioConfParseResult.Invalid -> {
                    // Ignored cleanly — never override audio engine or bleed icons across series
                    radioConfUri = null
                    customDisplayName = null
                    radioConfSeriesLogoUri = null
                    radioConfIconUris.clear()
                }
            }
        } else {
            radioConfUri = null
            customDisplayName = null
            radioConfSeriesLogoUri = null
            radioConfIconUris.clear()
            if (RadioConfIni.hasSafWritePermission(context, folderDoc.uri.toString()) && keySpecs.isNotEmpty()) {
                val template = RadioConfIni.generateTemplate(seriesId, keySpecs)
                val createdUri = RadioConfIni.writeIniToFolderSafe(context, folderDoc, template, folderFiles)
                if (createdUri != null) {
                    radioConfUri = createdUri
                    GTRadioLogger.log("[RADIOCONF] Auto-generated radioconf.ini for '$baseDisplayName' ($seriesId, ${keySpecs.size} keys)")
                }
            }
        }

        rebuildGroupAndStationMediaItems(context)
    }

    /**
     * Live zero-rescan update invoked by `GTRadioMusicService` immediately after an in-app edit
     * saves `radioconf.ini`.
     */
    fun applyLiveRadioConfUpdate(
        ctx: Context,
        updateDisplayName: Boolean,
        newCustomDisplayName: String?,
        updateSeriesLogo: Boolean,
        newSeriesLogoUri: String?,
        updateEntryIcon: Boolean,
        entryKey: String?,
        newEntryIconUri: String?,
        updatedRadioConfUri: String? = null,
        updatedIconFolder: String? = null,
        batchIconUpdates: Map<String, String>? = null
    ) {
        if (!updatedRadioConfUri.isNullOrBlank()) {
            radioConfUri = Uri.parse(updatedRadioConfUri)
        }
        if (!updatedIconFolder.isNullOrBlank()) {
            radioConfIconFolder = RadioConfIni.sanitizeIconFolderName(updatedIconFolder)
        }
        if (updateDisplayName) {
            customDisplayName = newCustomDisplayName?.trim()?.takeIf { it.isNotEmpty() }
        }
        if (updateSeriesLogo) {
            radioConfSeriesLogoUri = newSeriesLogoUri?.trim()?.takeIf { it.isNotEmpty() }?.let { Uri.parse(it) }
        }
        if (updateEntryIcon && !entryKey.isNullOrBlank()) {
            val normKey = RadioConfIni.normalizeEntryKey(entryKey)
            if (normKey.isNotEmpty()) {
                val cleanUri = newEntryIconUri?.trim()?.takeIf { it.isNotEmpty() }
                if (cleanUri != null) {
                    radioConfIconUris[normKey] = Uri.parse(cleanUri)
                } else {
                    radioConfIconUris.remove(normKey)
                }
            }
        }
        if (!batchIconUpdates.isNullOrEmpty()) {
            for ((rawKey, rawUri) in batchIconUpdates) {
                val normKey = RadioConfIni.normalizeEntryKey(rawKey)
                if (normKey.isEmpty()) continue
                val cleanUri = rawUri.trim()
                if (cleanUri.isNotEmpty()) {
                    radioConfIconUris[normKey] = Uri.parse(cleanUri)
                } else {
                    radioConfIconUris.remove(normKey)
                }
            }
        }
        rebuildGroupAndStationMediaItems(ctx)
    }

    /**
     * Rebuilds `mediaItem` and `stationList` applying the exact Display Name Priority and 4-tier
     * Icon Resolution Priority (`DynamicTheme` if enabled -> `radioconf.ini` -> Gen4 native -> default).
     */
    fun rebuildGroupAndStationMediaItems(ctx: Context) {
        val seriesId = if (canonicalSeriesId.isBlank()) computeCanonicalSeriesId() else canonicalSeriesId
        val eraFallback = defaultEraFallbackLabel()
        if (baseDisplayName.isBlank()) {
            baseDisplayName = RadioConfIni.resolveSeriesDisplayName(
                confDisplayName = null,
                upstreamJsonName = upstreamJsonName,
                cleanedFolderName = groupName.ifBlank { resolveFolderDisplayName(eraFallback) },
                eraFallback = eraFallback
            )
        }
        groupName = RadioConfIni.resolveSeriesDisplayName(
            confDisplayName = customDisplayName,
            upstreamJsonName = upstreamJsonName,
            cleanedFolderName = baseDisplayName,
            eraFallback = eraFallback
        )

        val dynamicEnabled = DynamicThemeManager.isDynamicThemeEnabled(ctx)
        val themePack = if (dynamicEnabled) {
            DynamicThemeManager.getCachedThemeForSeries(groupName)
                ?: DynamicThemeManager.getCachedThemeForSeries(baseDisplayName)
        } else {
            null
        }
        val rpf9ArchiveId = if (isRpf9Group) rpf9SeriesIndex?.archiveId else null
        val formatStr = resolvedFormatType()

        val updatedStations = ArrayList<MediaItem>(stationList.size)
        for (st in stationList) {
            val title = st.mediaMetadata.title?.toString().orEmpty()
            val entryKey = stationEntryKey(st)
            val themeIconUri = themePack?.let {
                DynamicThemeManager.resolveStationIconUri(it.stationIconUris, title)
            }
            val confIconUri = resolveRadioConfIconUri(entryKey, title)
            val nativeIconUri = rpf9ArchiveId?.let { Rpf9TtpfIconLoader.getCachedIconUri(it, title) }
            val resolvedStr = RadioConfIni.resolveIconUriPriority(
                dynamicThemeEnabled = dynamicEnabled,
                dynamicThemeIconUri = themeIconUri?.toString(),
                radioConfIconUri = confIconUri?.toString(),
                gen4NativeIconUri = nativeIconUri?.toString(),
                isGen4Series = isRpf9Group
            )
            val resolvedUri = resolvedStr?.let { Uri.parse(it) }

            val mergedExtras = Bundle().apply {
                st.mediaMetadata.extras?.let { putAll(it) }
                putString("media_id", st.mediaId)
                putString("group_name", groupName)
                putString("series_format", formatStr)
                if (seriesSubEra.isNotBlank()) putString("series_sub_era", seriesSubEra)
                putString(RadioConfIni.EXTRA_SERIES_ID, seriesId)
                if (entryKey.isNotBlank()) putString(RadioConfIni.EXTRA_ENTRY_KEY, entryKey)
            }

            val metaBuilder = st.mediaMetadata.buildUpon()
                .setSubtitle(groupName)
                .setArtist(groupName)
                .setAlbumTitle(groupName)
                .setArtworkUri(resolvedUri)
                .setExtras(mergedExtras)
            updatedStations.add(st.buildUpon().setMediaMetadata(metaBuilder.build()).build())
        }
        stationList = updatedStations

        if (::mediaItem.isInitialized) {
            val resolvedLogoStr = RadioConfIni.resolveIconUriPriority(
                dynamicThemeEnabled = dynamicEnabled,
                dynamicThemeIconUri = themePack?.groupLogoUri?.toString(),
                radioConfIconUri = (radioConfSeriesLogoUri ?: folderAutoLogoUri)?.toString(),
                gen4NativeIconUri = null,
                isGen4Series = false
            )
            val resolvedLogoUri = resolvedLogoStr?.let { Uri.parse(it) }
            val groupExtras = Bundle().apply {
                mediaItem.mediaMetadata.extras?.let { putAll(it) }
                putString("media_id", mediaItem.mediaId)
                putInt("station_count", stationList.size)
                putString("series_format", formatStr)
                if (seriesSubEra.isNotBlank()) putString("series_sub_era", seriesSubEra)
                putString(RadioConfIni.EXTRA_SERIES_ID, seriesId)
                putString(RadioConfIni.EXTRA_SERIES_FOLDER_URI, folderDoc.uri.toString())
                radioConfUri?.let { putString(RadioConfIni.EXTRA_RADIOCONF_URI, it.toString()) }
                putString(RadioConfIni.EXTRA_ICON_FOLDER, radioConfIconFolder)
                putString(RadioConfIni.EXTRA_BASE_DISPLAY_NAME, baseDisplayName)
                if (!customDisplayName.isNullOrBlank()) {
                    putString(RadioConfIni.EXTRA_CUSTOM_DISPLAY_NAME, customDisplayName)
                } else {
                    remove(RadioConfIni.EXTRA_CUSTOM_DISPLAY_NAME)
                }
                if (radioConfSeriesLogoUri != null) {
                    putString(RadioConfIni.EXTRA_SERIES_LOGO_URI, radioConfSeriesLogoUri.toString())
                } else {
                    remove(RadioConfIni.EXTRA_SERIES_LOGO_URI)
                }
            }
            val updatedGroupMeta = mediaItem.mediaMetadata.buildUpon()
                .setTitle(groupName)
                .setDisplayTitle(groupName)
                .setArtworkUri(resolvedLogoUri)
                .setExtras(groupExtras)
                .build()
            mediaItem = mediaItem.buildUpon().setMediaMetadata(updatedGroupMeta).build()
        }
    }

    /**
     * Patches group logo & station icons from the already-warmed [DynamicThemeManager] cache
     * without performing any SAF I/O while preserving strict 4-tier icon priority.
     * Returns `true` if any artwork URI changed.
     */
    fun applyThemeArtworkFromCache(ctx: Context): Boolean {
        val dynamicEnabled = DynamicThemeManager.isDynamicThemeEnabled(ctx)
        val pack = if (dynamicEnabled) {
            DynamicThemeManager.getCachedThemeForSeries(groupName)
                ?: DynamicThemeManager.getCachedThemeForSeries(baseDisplayName)
        } else {
            null
        }
        var changed = false
        if (::mediaItem.isInitialized) {
            val curLogo = mediaItem.mediaMetadata.artworkUri
            val preferredLogoStr = RadioConfIni.resolveIconUriPriority(
                dynamicThemeEnabled = dynamicEnabled,
                dynamicThemeIconUri = pack?.groupLogoUri?.toString(),
                radioConfIconUri = (radioConfSeriesLogoUri ?: folderAutoLogoUri)?.toString(),
                gen4NativeIconUri = null,
                isGen4Series = false
            )
            val preferredLogo = preferredLogoStr?.let { Uri.parse(it) }
            if (preferredLogo != curLogo) {
                val updatedMeta = mediaItem.mediaMetadata.buildUpon().setArtworkUri(preferredLogo).build()
                mediaItem = mediaItem.buildUpon().setMediaMetadata(updatedMeta).build()
                changed = true
            }
        }
        val rpf9ArchiveId = if (isRpf9Group) rpf9SeriesIndex?.archiveId else null
        val updatedList = ArrayList<MediaItem>(stationList.size)
        for (st in stationList) {
            val curUri = st.mediaMetadata.artworkUri
            val title = st.mediaMetadata.title?.toString().orEmpty()
            val entryKey = stationEntryKey(st)
            val themeIconUri = pack?.let { DynamicThemeManager.resolveStationIconUri(it.stationIconUris, title) }
            val confIconUri = resolveRadioConfIconUri(entryKey, title)
            val nativeIconUri = rpf9ArchiveId?.let { Rpf9TtpfIconLoader.getCachedIconUri(it, title) }
            val preferredStr = RadioConfIni.resolveIconUriPriority(
                dynamicThemeEnabled = dynamicEnabled,
                dynamicThemeIconUri = themeIconUri?.toString(),
                radioConfIconUri = confIconUri?.toString(),
                gen4NativeIconUri = nativeIconUri?.toString(),
                isGen4Series = isRpf9Group
            )
            val preferredUri = preferredStr?.let { Uri.parse(it) }
            if (preferredUri != curUri) {
                val newMeta = st.mediaMetadata.buildUpon().setArtworkUri(preferredUri).build()
                updatedList.add(st.buildUpon().setMediaMetadata(newMeta).build())
                changed = true
            } else {
                updatedList.add(st)
            }
        }
        if (changed) {
            stationList = updatedList
        }
        return changed
    }

    fun ensureRpf9SeriesIndex(ctx: Context): Rpf9SeriesIndex? {
        if (!isRpf9Group) return null
        rpf9SeriesIndex?.let { return it }
        val source = rpf9ArchiveSource ?: rpf9AudioUri?.let { audioUri ->
            Rpf9ArchiveSource(
                configRpfUri = audioUri,
                packFiles = listOf(Rpf9PackFile("audio.rpf", audioUri)),
                isModular = false,
                dataRpfUri = rpf9DataUri,
                textBundle = null
            )
        } ?: return null
        return Rpf9ArchiveScanner.loadOrScan(ctx, source)?.also {
            rpf9SeriesIndex = it
            isIndexing = false
        }
    }

    fun createRpf9Station(
        stationGroupId: String,
        stMediaId: String,
        stMediaItem: MediaItem,
        player: GTRadioPlayer,
        ctx: Context,
        adsEnabled: Boolean,
        weatherChatterEnabled: Boolean,
        newsReportsEnabled: Boolean
    ): RadioStation? {
        val index = ensureRpf9SeriesIndex(ctx) ?: return null

        val titleKey = stMediaItem.mediaMetadata.title?.toString() ?: ""
        val stationHash = rpf9StationHashes[stMediaId]
            ?: rpf9StationHashes[titleKey]
            ?: stMediaId.substringAfterLast('_').toLongOrNull(16)?.toInt()
        val stationEntry = (stationHash?.let { index.getStationByHash(it) })
            ?: index.stations.firstOrNull { it.displayName.equals(titleKey, ignoreCase = true) }
            ?: index.stations.firstOrNull()
            ?: return null

        return Rpf9RadioStation(
            stationGroupId = stationGroupId,
            mediaId = stMediaId,
            mediaItem = stMediaItem,
            seriesIndex = index,
            stationEntry = stationEntry,
            player = player,
            context = ctx,
            adsEnabled = adsEnabled,
            weatherChatterEnabled = weatherChatterEnabled,
            newsReportsEnabled = newsReportsEnabled
        )
    }

    private fun detectGen1RawFiles(files: Array<SimpleFileInfo>): Pair<Int, List<SimpleFileInfo>>? {
        val vcKeys = Gen1MetadataRepository.viceCityStationsByFile.keys
        val vcMatched = files.filter { !it.isDirectory && vcKeys.contains(it.name.lowercase()) }
        if (vcMatched.size >= 2) {
            GTRadioLogger.log("detectGen1RawFiles: Detected ${vcMatched.size} GTA Vice City (.adf) stations in '${folderDoc.name}'")
            return Pair(1, vcMatched)
        }
        val gta3Keys = Gen1MetadataRepository.gta3StationsByFile.keys
        val gta3Matched = files.filter { !it.isDirectory && gta3Keys.contains(it.name.lowercase()) }
        if (gta3Matched.size >= 2) {
            GTRadioLogger.log("detectGen1RawFiles: Detected ${gta3Matched.size} GTA III (.wav) stations in '${folderDoc.name}'")
            return Pair(2, gta3Matched)
        }
        val lowerNames = files.filter { !it.isDirectory }.map { it.name.lowercase() }.toSet()
        val isLcsFolder = lowerNames.any { it in setOf("lcfr.at3", "lcj.at3", "mundo.at3", "double.at3", "kjah.at3", "lips.at3", "head.at3", "msx.at3", "rise.at3") } ||
            folderDoc.name?.uppercase()?.contains("LCS") == true
        if (isLcsFolder) {
            val lcsKeys = Gen1MetadataRepository.lcsStationsByFile.keys
            val lcsMatched = files.filter { !it.isDirectory && lcsKeys.contains(it.name.lowercase()) }
            if (lcsMatched.size >= 2) {
                GTRadioLogger.log("detectGen1RawFiles: Detected ${lcsMatched.size} GTA: Liberty City Stories (.AT3) stations in '${folderDoc.name}'")
                return Pair(3, lcsMatched)
            }
        }
        val vcsKeys = Gen1MetadataRepository.vcsStationsByFile.keys
        val vcsMatched = files.filter { !it.isDirectory && vcsKeys.contains(it.name.lowercase()) }
        if (vcsMatched.size >= 2) {
            GTRadioLogger.log("detectGen1RawFiles: Detected ${vcsMatched.size} GTA: Vice City Stories (.AT3) stations in '${folderDoc.name}'")
            return Pair(4, vcsMatched)
        }
        return null
    }

    private fun setupGen1RawGroup(allFiles: Array<SimpleFileInfo>, gameCode: Int, stationFiles: List<SimpleFileInfo>) {
        isGen1RawGroup = true
        gen1GameCode = gameCode
        generation = 1
        seriesSubEra = RadioConfIni.gen1SeriesIdFromGameCode(gameCode)
        groupName = resolveFolderDisplayName("Gen1 Radio")
        mediaId = UUID.randomUUID().toString()

        val themePack = DynamicThemeManager.getCachedThemeForSeries(groupName)
        val logoUri = findFolderLogoUri(allFiles) ?: themePack?.groupLogoUri

        val sortedFiles = stationFiles.sortedBy {
            Gen1MetadataRepository.getStationInfo(it.name, gameCode)?.displayName ?: it.name
        }

        for (stFile in sortedFiles) {
            val info = Gen1MetadataRepository.getStationInfo(stFile.name, gameCode)
            val stDisplayName = info?.displayName ?: stFile.name
            val stMediaId = UUID.randomUUID().toString()

            val iconUri = themePack?.let { DynamicThemeManager.resolveStationIconUri(it.stationIconUris, stDisplayName) }

            val meta = MediaMetadata.Builder()
                .setTitle(stDisplayName)
                .setDisplayTitle(stDisplayName)
                .setSubtitle(groupName)
                .setArtist(groupName)
                .setAlbumTitle(groupName)
                .setIsPlayable(true)
                .setIsBrowsable(false)
                .apply {
                    if (iconUri != null) setArtworkUri(iconUri)
                }
                .setExtras(Bundle().apply {
                    putString("media_id", stMediaId)
                    putString("group_name", groupName)
                    putString("series_format", resolvedFormatType())
                    putString("series_sub_era", seriesSubEra)
                })
                .build()

            stationList.add(MediaItem.Builder().setMediaId(stMediaId).setMediaMetadata(meta).build())
            gen1StationFiles[stMediaId] = stFile
            gen1StationFiles[stDisplayName] = stFile
        }

        if (stationList.isNotEmpty()) {
            isIndexing = false
            folderAutoLogoUri = findFolderLogoUri(allFiles)
            val groupMeta = MediaMetadata.Builder()
                .setTitle(groupName)
                .setDisplayTitle(groupName)
                .setIsPlayable(false)
                .setIsBrowsable(true)
                .apply {
                    if (logoUri != null) setArtworkUri(logoUri)
                }
                .setExtras(Bundle().apply {
                    putString("media_id", mediaId)
                    putInt("station_count", stationList.size)
                    putString("series_format", resolvedFormatType())
                    if (seriesSubEra.isNotBlank()) {
                        putString("series_sub_era", seriesSubEra)
                    }
                })
                .build()
            mediaItem = MediaItem.Builder().setMediaId(mediaId).setMediaMetadata(groupMeta).build()
            isValid = true
            syncAndApplyRadioConf(allFiles)
        }
    }

    fun createGen1RawStation(
        stationGroupId: String,
        stMediaId: String,
        stMediaItem: MediaItem,
        player: GTRadioPlayer,
        ctx: Context,
        adsEnabled: Boolean,
        weatherChatterEnabled: Boolean,
        newsReportsEnabled: Boolean
    ): RadioStation {
        val titleKey = stMediaItem.mediaMetadata.title?.toString() ?: ""
        val fileInfo = gen1StationFiles[stMediaId]
            ?: gen1StationFiles[titleKey]
            ?: gen1StationFiles.values.first()
        val stInfo = Gen1MetadataRepository.getStationInfo(fileInfo.name, gen1GameCode)

        if (gen1GameCode == 3 || gen1GameCode == 4) {
            val arch = gen1At3Archives.getOrPut(fileInfo.name.lowercase()) {
                At3AudioArchive(ctx, fileInfo.name, fileInfo.uri)
            }
            return Gen1At3RadioStation(
                stationGroupId = stationGroupId,
                mediaId = stMediaId,
                mediaItem = stMediaItem,
                archive = arch,
                stationInfo = stInfo,
                isVcs = (gen1GameCode == 4),
                player = player,
                context = ctx,
                adsEnabled = adsEnabled,
                weatherChatterEnabled = weatherChatterEnabled,
                newsReportsEnabled = newsReportsEnabled
            )
        }

        return Gen1RawRadioStation(
            stationGroupId = stationGroupId,
            mediaId = stMediaId,
            mediaItem = stMediaItem,
            fileName = fileInfo.name,
            sourceUri = fileInfo.uri,
            isXorAdf = (gen1GameCode == 1),
            stationInfo = stInfo,
            player = player,
            context = ctx,
            adsEnabled = adsEnabled,
            weatherChatterEnabled = weatherChatterEnabled,
            newsReportsEnabled = newsReportsEnabled
        )
    }

    private fun detectRpf3Rpfs(files: Array<SimpleFileInfo>): List<SimpleFileInfo> {
        val knownStationRpfs = Rpf3MetadataRepository.stationNamesByRpf.keys
        val matched = files.filter { !it.isDirectory && knownStationRpfs.contains(it.name.lowercase()) }
        if (matched.isNotEmpty()) {
            GTRadioLogger.log("detectRpf3Rpfs: Detected ${matched.size} GTA IV/EFLC RPF stations in '${folderDoc.name}'")
        }
        return matched
    }

    private fun archiveHasStandalonePlayableSongs(arch: Rpf3Archive): Boolean {
        if (!Rpf3KeyManager.isUnlocked(context)) return false
        val ignoredNames = setOf("TIME", "GENERAL", "INTRO", "TO", "NULLTRACK")
        return arch.getFileEntries().any { entry ->
            if (entry.isWaveBank) return@any false
            val eName = entry.name.uppercase(Locale.ROOT)
            eName !in ignoredNames &&
                !eName.startsWith("ID_") &&
                !eName.startsWith("SOLO_") &&
                !eName.startsWith("MORNING_") &&
                !eName.startsWith("AFTERNOON_") &&
                !eName.startsWith("EVENING_") &&
                !eName.startsWith("NIGHT_") &&
                !eName.startsWith("TO_AD") &&
                !eName.startsWith("TO_NEWS") &&
                !eName.startsWith("TO_WEATHER")
        }
    }

    private fun setupRpf3Group(allFiles: Array<SimpleFileInfo>, stationRpfFiles: List<SimpleFileInfo>) {
        isRpf3Group = true
        generation = 3

        // Automatic First-Startup Key Discovery for GTA IV / EFLC
        if (!Rpf3KeyManager.isUnlocked(context)) {
            tryAutoImportRpf3Keys()
        }

        for (f in allFiles) {
            if (f.isDirectory) continue
            when (f.name.lowercase()) {
                "radio_extratracks.rpf" -> rpf3ExtraTracksArchive = Rpf3Archive(context, f.name, f.uri)
                "ep1_sfx.rpf" -> rpf3Ep1SfxArchive = Rpf3Archive(context, f.name, f.uri)
                "ep2_sfx.rpf" -> rpf3Ep2SfxArchive = Rpf3Archive(context, f.name, f.uri)
                "ambient_streams.rpf" -> rpf3AmbientStreamsArchive = Rpf3Archive(context, f.name, f.uri)
                "loading.rpf" -> rpf3LoadingArchive = Rpf3Archive(context, f.name, f.uri)
                "radio_adverts.rpf" -> rpf3AdvertsArchive = Rpf3Archive(context, f.name, f.uri)
                "radio_news.rpf" -> rpf3NewsArchive = Rpf3Archive(context, f.name, f.uri)
                "radio_weather.rpf" -> rpf3WeatherArchive = Rpf3Archive(context, f.name, f.uri)
            }
        }

        // Fallback: check nested TLAD/ and TBoGT/ subfolders for EP1_SFX.rpf / EP2_SFX.rpf if missing at root
        if (rpf3Ep1SfxArchive == null || rpf3Ep2SfxArchive == null) {
            for (dir in allFiles) {
                if (!dir.isDirectory) continue
                val dName = dir.name.lowercase(Locale.ROOT)
                if (dName != "tlad" && dName != "tbogt") continue
                val subFiles = listChildFilesForDoc(folderDoc, context, dir)
                for (sf in subFiles) {
                    if (sf.isDirectory) continue
                    when (sf.name.lowercase(Locale.ROOT)) {
                        "ep1_sfx.rpf" -> if (rpf3Ep1SfxArchive == null) {
                            rpf3Ep1SfxArchive = Rpf3Archive(context, sf.name, sf.uri)
                            GTRadioLogger.log("setupRpf3Group: Found EP1_SFX.rpf in '${dir.name}/${sf.name}'")
                        }
                        "ep2_sfx.rpf" -> if (rpf3Ep2SfxArchive == null) {
                            rpf3Ep2SfxArchive = Rpf3Archive(context, sf.name, sf.uri)
                            GTRadioLogger.log("setupRpf3Group: Found EP2_SFX.rpf in '${dir.name}/${sf.name}'")
                        }
                    }
                }
            }
        }

        val isEflc = stationRpfFiles.any {
            it.name.lowercase() in setOf(
                "radio_vcfm.rpf", "radio_ramjamfm.rpf", "radio_meditation.rpf",
                "radio_vice.rpf", "radio_ramjam.rpf", "radio_self.rpf"
            )
        } ||
            rpf3Ep1SfxArchive != null ||
            rpf3Ep2SfxArchive != null ||
            folderDoc.name?.uppercase()?.contains("EFLC") == true
        groupName = resolveFolderDisplayName("Gen3.1 Radio")
        seriesSubEra = if (isEflc) "gen3_rpf3_exp" else "gen3_rpf3"
        mediaId = UUID.randomUUID().toString()

        val themePack = DynamicThemeManager.getCachedThemeForSeries(groupName)
        val logoUri = findFolderLogoUri(allFiles) ?: themePack?.groupLogoUri

        data class PendingRpfStation(val stationKey: String, val displayName: String, val archive: Rpf3Archive)
        val pendingStations = ArrayList<PendingRpfStation>()
        val presentDisplayNames = HashSet<String>()

        for (stFile in stationRpfFiles) {
            val stKey = stFile.name.lowercase()
            val stDisplayName = Rpf3MetadataRepository.stationNamesByRpf[stKey] ?: stFile.name
            val arch = Rpf3Archive(context, stFile.name, stFile.uri)
            if (isEflc) {
                val missingRequiredEflcArchive = when (stKey) {
                    "radio_liberty_rock.rpf", "radio_dance_rock.rpf" ->
                        if (rpf3Ep1SfxArchive == null) "EP1_SFX.rpf" else null
                    "radio_k109_the_studio.rpf", "radio_lazlow.rpf" ->
                        if (rpf3Ep2SfxArchive == null) "EP2_SFX.rpf" else null
                    "radio_wktt.rpf" ->
                        if (rpf3Ep1SfxArchive == null && rpf3Ep2SfxArchive == null) "EP1_SFX.rpf / EP2_SFX.rpf" else null
                    else -> null
                }
                if (missingRequiredEflcArchive != null && !archiveHasStandalonePlayableSongs(arch)) {
                    GTRadioLogger.w("setupRpf3Group: Skipping EFLC split station '$stDisplayName' ($stKey) — missing $missingRequiredEflcArchive and no standalone songs in archive")
                    continue
                }
            }
            pendingStations.add(PendingRpfStation(stKey, stDisplayName, arch))
            presentDisplayNames.add(stDisplayName)
        }

        if (isEflc && rpf3Ep1SfxArchive != null) {
            for ((vKey, vDisplayName) in Rpf3MetadataRepository.eflcVirtualStationsEp1) {
                if (vDisplayName !in presentDisplayNames) {
                    pendingStations.add(PendingRpfStation(vKey, vDisplayName, rpf3Ep1SfxArchive!!))
                    presentDisplayNames.add(vDisplayName)
                }
            }
        } else if (isEflc) {
            GTRadioLogger.w("setupRpf3Group: EP1_SFX.rpf not found in '${folderDoc.name}' (checked root & TLAD/TBoGT) — EP1 virtual stations skipped")
        }

        if (isEflc && rpf3Ep2SfxArchive != null) {
            for ((vKey, vDisplayName) in Rpf3MetadataRepository.eflcVirtualStationsEp2) {
                if (vDisplayName !in presentDisplayNames) {
                    pendingStations.add(PendingRpfStation(vKey, vDisplayName, rpf3Ep2SfxArchive!!))
                    presentDisplayNames.add(vDisplayName)
                }
            }
        } else if (isEflc) {
            GTRadioLogger.w("setupRpf3Group: EP2_SFX.rpf not found in '${folderDoc.name}' (checked root & TLAD/TBoGT) — EP2 virtual stations skipped")
        }

        pendingStations.sortBy { it.displayName }

        for (item in pendingStations) {
            val stDisplayName = item.displayName
            val stMediaId = UUID.randomUUID().toString()

            val iconUri = themePack?.let { DynamicThemeManager.resolveStationIconUri(it.stationIconUris, stDisplayName) }

            val meta = MediaMetadata.Builder()
                .setTitle(stDisplayName)
                .setDisplayTitle(stDisplayName)
                .setSubtitle(groupName)
                .setArtist(groupName)
                .setAlbumTitle(groupName)
                .setIsPlayable(true)
                .setIsBrowsable(false)
                .apply {
                    if (iconUri != null) setArtworkUri(iconUri)
                }
                .setExtras(Bundle().apply {
                    putString("media_id", stMediaId)
                    putString("group_name", groupName)
                    putString("series_format", resolvedFormatType())
                    putString("series_sub_era", seriesSubEra)
                })
                .build()

            stationList.add(MediaItem.Builder().setMediaId(stMediaId).setMediaMetadata(meta).build())
            rpf3StationArchives[stMediaId] = item.archive
            rpf3StationArchives[stDisplayName] = item.archive
            rpf3StationKeys[stMediaId] = item.stationKey
            rpf3StationKeys[stDisplayName] = item.stationKey
        }

        if (stationList.isNotEmpty()) {
            isIndexing = false
            folderAutoLogoUri = findFolderLogoUri(allFiles)
            val groupMeta = MediaMetadata.Builder()
                .setTitle(groupName)
                .setDisplayTitle(groupName)
                .setIsPlayable(false)
                .setIsBrowsable(true)
                .apply {
                    if (logoUri != null) setArtworkUri(logoUri)
                }
                .setExtras(Bundle().apply {
                    putString("media_id", mediaId)
                    putInt("station_count", stationList.size)
                    putString("series_format", resolvedFormatType())
                    if (seriesSubEra.isNotBlank()) {
                        putString("series_sub_era", seriesSubEra)
                    }
                })
                .build()
            mediaItem = MediaItem.Builder().setMediaId(mediaId).setMediaMetadata(groupMeta).build()
            isValid = true
            syncAndApplyRadioConf(allFiles)
        }
    }

    fun createRpf3Station(
        stationGroupId: String,
        stMediaId: String,
        stMediaItem: MediaItem,
        player: GTRadioPlayer,
        ctx: Context,
        adsEnabled: Boolean,
        weatherChatterEnabled: Boolean,
        newsReportsEnabled: Boolean,
        rpf3EngineMode: Rpf3BroadcastEngineMode = Rpf3BroadcastEngineMode.ENHANCED_HYBRID
    ): RadioStation {
        val titleKey = stMediaItem.mediaMetadata.title?.toString() ?: ""
        val arch = rpf3StationArchives[stMediaId]
            ?: rpf3StationArchives[titleKey]
            ?: rpf3StationArchives.values.first()
        val stKey = rpf3StationKeys[stMediaId]
            ?: rpf3StationKeys[titleKey]
            ?: arch.rpfName.lowercase()
        val combinedSpec = rpf3CombinedSpecs[stMediaId] ?: rpf3CombinedSpecs[titleKey]
        return Rpf3RadioStation(
            stationGroupId = stationGroupId,
            mediaId = stMediaId,
            mediaItem = stMediaItem,
            stationKey = stKey,
            stationArchive = arch,
            extraTracksArchive = rpf3ExtraTracksArchive,
            ep1SfxArchive = rpf3Ep1SfxArchive,
            ep2SfxArchive = rpf3Ep2SfxArchive,
            advertsArchive = rpf3AdvertsArchive,
            newsArchive = rpf3NewsArchive,
            weatherArchive = rpf3WeatherArchive,
            player = player,
            context = ctx,
            adsEnabled = adsEnabled,
            weatherChatterEnabled = weatherChatterEnabled,
            newsReportsEnabled = newsReportsEnabled,
            engineMode = rpf3EngineMode,
            combinedSpec = combinedSpec
        )
    }

    private fun detectRpf7Rpfs(files: Array<SimpleFileInfo>): List<SimpleFileInfo> {
        val knownStationRpfs = Rpf7MetadataRepository.stationInfoByRpf.keys
        val matched = files.filter { !it.isDirectory && knownStationRpfs.contains(it.name.lowercase()) }
        if (matched.isNotEmpty()) {
            GTRadioLogger.log("detectRpf7Rpfs: Detected ${matched.size} GTA V RPF stations in '${folderDoc.name}'")
        }
        return matched
    }

    private fun resolveDlcSourceSpec(
        ownerKey: String,
        spec: Rpf7DlcSourceSpec,
        directDirs: Map<String, SimpleFileInfo>,
        getChildren: (String, SimpleFileInfo) -> Array<SimpleFileInfo>
    ): List<Rpf7ArchiveSource> {
        // Option B (preferred): extracted loose .awc subfolder (e.g. dlc_thelab/*.awc)
        val looseDir = directDirs[spec.looseFolderName.lowercase(Locale.ROOT)]
        if (looseDir != null) {
            val awcFiles = getChildren("loose:${looseDir.id}", looseDir).filter { f ->
                !f.isDirectory &&
                    f.name.lowercase(Locale.ROOT).endsWith(".awc") &&
                    matchesAllowedPattern(f.name.lowercase(Locale.ROOT), spec.allowedEntryNames)
            }
            if (awcFiles.isNotEmpty()) {
                GTRadioLogger.log("resolveDlcSourceSpec[$ownerKey]: Resolved via Option B loose folder '${looseDir.name}' (${awcFiles.size} .awc files)")
                return listOf(
                    Rpf7ArchiveSource(
                        rpfUri = looseDir.uri,
                        innerDirFilter = null,
                        allowedEntryNames = spec.allowedEntryNames,
                        looseAwcFiles = awcFiles,
                        entryNamePrefixOnCollision = spec.entryNamePrefixOnCollision
                    )
                )
            }
        }

        // Option C (fallback): raw <pack>/<rpfFile> or dlcpacks/<pack>/<rpfFile> or dlc_raw/<pack>/<rpfFile>
        val resolved = ArrayList<Rpf7ArchiveSource>()
        for (packName in spec.packNames) {
            val packLower = packName.lowercase(Locale.ROOT)
            val candidatePackDirs = ArrayList<Pair<String, SimpleFileInfo>>()
            directDirs[packLower]?.let { candidatePackDirs.add(it.name to it) }
            for (containerKey in DLC_CONTAINER_DIRS) {
                val containerDir = directDirs[containerKey] ?: continue
                val containerChildren = getChildren("container:${containerDir.id}", containerDir)
                containerChildren.firstOrNull {
                    it.isDirectory && (it.name.equals("dlc_radio_19_user", ignoreCase = true) || it.name.equals("radio_19_user", ignoreCase = true))
                }?.let { ignoredSub ->
                    GTRadioLogger.log("resolveDlcSourceSpec: Ignoring Self Radio folder '${containerDir.name}/${ignoredSub.name}' (excluded)")
                }
                val nestedPackDir = containerChildren.firstOrNull {
                    it.isDirectory && it.name.equals(packLower, ignoreCase = true)
                } ?: continue
                candidatePackDirs.add("${containerDir.name}/${nestedPackDir.name}" to nestedPackDir)
            }

            for ((packPathDesc, packDir) in candidatePackDirs) {
                val packFiles = getChildren("pack:${packDir.id}", packDir)
                for (rpfFileName in spec.rpfFileNames) {
                    val match = packFiles.firstOrNull {
                        !it.isDirectory && it.name.equals(rpfFileName, ignoreCase = true)
                    }
                    if (match != null) {
                        GTRadioLogger.log("resolveDlcSourceSpec[$ownerKey]: Resolved via Option C '$packPathDesc/${match.name}' (filter=${spec.innerDirFilter})")
                        resolved.add(
                            Rpf7ArchiveSource(
                                rpfUri = match.uri,
                                innerDirFilter = spec.innerDirFilter,
                                allowedEntryNames = spec.allowedEntryNames,
                                looseAwcFiles = null,
                                entryNamePrefixOnCollision = spec.entryNamePrefixOnCollision
                            )
                        )
                    }
                }
                if (resolved.isNotEmpty()) return resolved
            }
        }
        return emptyList()
    }

    fun getRpf3VenueArchivesByRole(): Map<String, Rpf3Archive?> = linkedMapOf(
        Rpf3VenueCatalog.ROLE_AMBIENT_STREAMS to rpf3AmbientStreamsArchive,
        Rpf3VenueCatalog.ROLE_LOADING to rpf3LoadingArchive,
        Rpf3VenueCatalog.ROLE_EP1_SFX to rpf3Ep1SfxArchive,
        Rpf3VenueCatalog.ROLE_EP2_SFX to rpf3Ep2SfxArchive
    )

    fun getOrCreateRpf7VenueArchive(): Rpf7Archive? {
        rpf7VenueArchive?.let { return it }
        val sources = rpf7VenueSources
        if (sources.isEmpty()) return null
        val first = sources.first()
        val extra = sources.drop(1)
        return Rpf7Archive(
            context = context,
            rpfName = "rpf7_venue_collections.rpf",
            sourceUri = first.rpfUri,
            innerDirFilter = first.innerDirFilter,
            allowedEntryNames = first.allowedEntryNames,
            looseAwcFiles = first.looseAwcFiles,
            extraSources = extra
        ).also { rpf7VenueArchive = it }
    }

    private fun buildRpf7DirIndex(
        allFiles: Array<SimpleFileInfo>,
        sharedDirChildrenCache: HashMap<String, Array<SimpleFileInfo>> = HashMap()
    ): Pair<HashMap<String, SimpleFileInfo>, (String, SimpleFileInfo) -> Array<SimpleFileInfo>> {
        val directDirs = HashMap<String, SimpleFileInfo>()
        for (f in allFiles) {
            if (f.isDirectory) {
                directDirs[f.name.lowercase(Locale.ROOT)] = f
            }
        }
        val getChildren: (String, SimpleFileInfo) -> Array<SimpleFileInfo> = { cacheKey, dirInfo ->
            sharedDirChildrenCache.getOrPut(cacheKey) { listChildFilesForDoc(folderDoc, context, dirInfo) }
        }
        // Support drop-in non-radio container subfolders (1 level deep) without hardcoding folder names
        for (f in allFiles) {
            if (!f.isDirectory) continue
            val lower = f.name.lowercase(Locale.ROOT)
            if (lower.startsWith(".") || lower.uppercase(Locale.ROOT) in SKIP_DIRS) continue
            if (lower in DLC_CONTAINER_DIRS || lower.startsWith("dlc_") || lower.startsWith("radio_") || lower == "prologue") continue
            val nested = getChildren("dropin:${f.id}", f)
            for (sub in nested) {
                if (!sub.isDirectory) continue
                val subLower = sub.name.lowercase(Locale.ROOT)
                if (subLower in RPF7_KNOWN_DROPIN_SUBDIRS && !directDirs.containsKey(subLower)) {
                    directDirs[subLower] = sub
                    GTRadioLogger.log("buildRpf7DirIndex: Discovered drop-in subfolder '${f.name}/${sub.name}'")
                }
            }
        }
        return directDirs to getChildren
    }

    private fun resolveRpf7VenueSources(
        allFiles: Array<SimpleFileInfo>,
        sharedDirChildrenCache: HashMap<String, Array<SimpleFileInfo>> = HashMap()
    ): List<Rpf7ArchiveSource> {
        val allowedBySubfolder = Rpf7VenueCatalog.getAllowedStemsBySubfolder(context)
        if (allowedBySubfolder.isEmpty()) return emptyList()
        val (directDirs, getChildren) = buildRpf7DirIndex(allFiles, sharedDirChildrenCache)
        val resolved = ArrayList<Rpf7ArchiveSource>()

        for ((subfolder, allowedSet) in allowedBySubfolder) {
            val packTriple = RPF7_VENUE_SUBFOLDER_PACKS[subfolder]
            val spec = Rpf7DlcSourceSpec(
                looseFolderName = subfolder,
                packNames = packTriple?.first ?: listOf(subfolder),
                rpfFileNames = packTriple?.second ?: listOf("dlc.rpf"),
                innerDirFilter = packTriple?.third ?: "",
                allowedEntryNames = allowedSet
            )
            val matched = resolveDlcSourceSpec("venue:$subfolder", spec, directDirs, getChildren)
            if (matched.isNotEmpty()) {
                resolved.addAll(matched)
            } else if (subfolder == "prologue") {
                // Option C fallback: root-level PROLOGUE.rpf directly in series directory
                val rootPrologue = allFiles.firstOrNull {
                    !it.isDirectory && it.name.equals("prologue.rpf", ignoreCase = true)
                }
                if (rootPrologue != null) {
                    GTRadioLogger.log("resolveRpf7VenueSources: Resolved root '${rootPrologue.name}'")
                    resolved.add(
                        Rpf7ArchiveSource(
                            rpfUri = rootPrologue.uri,
                            innerDirFilter = null,
                            allowedEntryNames = allowedSet,
                            looseAwcFiles = null
                        )
                    )
                }
            }
        }
        return resolved
    }

    private fun detectRpf7DlcStations(
        allFiles: Array<SimpleFileInfo>,
        sharedDirChildrenCache: HashMap<String, Array<SimpleFileInfo>> = HashMap()
    ): List<DetectedRpf7DlcStation> {
        val (directDirs, getChildren) = buildRpf7DirIndex(allFiles, sharedDirChildrenCache)

        directDirs.values.firstOrNull {
            val n = it.name.lowercase(Locale.ROOT)
            n == "dlc_radio_19_user" || n == "radio_19_user"
        }?.let { ignoredDir ->
            GTRadioLogger.log("detectRpf7DlcStations: Ignoring Self Radio folder '${ignoredDir.name}' (excluded)")
        }

        val detected = ArrayList<DetectedRpf7DlcStation>()
        for (desc in RPF7_DLC_REGISTRY) {
            val resolvedSources = ArrayList<Rpf7ArchiveSource>()
            for (spec in desc.sources) {
                resolvedSources.addAll(resolveDlcSourceSpec(desc.stationKey, spec, directDirs, getChildren))
            }
            if (resolvedSources.isNotEmpty()) {
                detected.add(DetectedRpf7DlcStation(descriptor = desc, resolvedSources = resolvedSources))
            }
        }
        return detected
    }

    private fun resolveRpf7BaseExpansions(
        allFiles: Array<SimpleFileInfo>,
        stationRpfFiles: List<SimpleFileInfo>,
        sharedDirChildrenCache: HashMap<String, Array<SimpleFileInfo>> = HashMap()
    ): Map<String, List<Rpf7ArchiveSource>> {
        if (stationRpfFiles.isEmpty()) return emptyMap()
        val presentKeys = stationRpfFiles.map { it.name.lowercase(Locale.ROOT) }.toSet()
        val relevant = RPF7_BASE_EXPANSIONS.filterKeys { it in presentKeys }
        if (relevant.isEmpty()) return emptyMap()

        val (directDirs, getChildren) = buildRpf7DirIndex(allFiles, sharedDirChildrenCache)
        val result = HashMap<String, List<Rpf7ArchiveSource>>()
        for ((stKey, specs) in relevant) {
            val sources = ArrayList<Rpf7ArchiveSource>()
            for (spec in specs) {
                sources.addAll(resolveDlcSourceSpec(stKey, spec, directDirs, getChildren))
            }
            if (sources.isNotEmpty()) {
                result[stKey] = sources
            }
        }
        return result
    }

    private fun detectIsEnhanced(allFiles: Array<SimpleFileInfo>, stationRpfFiles: List<SimpleFileInfo>): Boolean {
        val folderName = folderDoc.name?.lowercase(Locale.ROOT) ?: ""
        if (folderName.contains("enhanced") || folderName.contains("gen9")) return true

        for (f in allFiles) {
            val name = f.name.lowercase(Locale.ROOT)
            if (name == "gta5_enhanced.exe" || name.contains("enhanced.exe")) return true
        }

        // Check RPF size thresholds (Enhanced archives are compressed with MP3 and significantly smaller)
        for (f in allFiles) {
            val name = f.name.lowercase(Locale.ROOT)
            if (name == "radio_01_class_rock.rpf" || name == "radio_02_pop.rpf") {
                val sz = try {
                    context.contentResolver.openFileDescriptor(f.uri, "r")?.use { it.statSize } ?: -1L
                } catch (_: Exception) { -1L }
                if (sz in 1L until 300L * 1024L * 1024L) return true
            } else if (name == "radio_adverts.rpf") {
                val sz = try {
                    context.contentResolver.openFileDescriptor(f.uri, "r")?.use { it.statSize } ?: -1L
                } catch (_: Exception) { -1L }
                if (sz in 1L until 115L * 1024L * 1024L) return true
            }
        }

        return false
    }

    private fun setupRpf7Group(
        allFiles: Array<SimpleFileInfo>,
        stationRpfFiles: List<SimpleFileInfo>,
        dlcStations: List<DetectedRpf7DlcStation> = emptyList(),
        sharedDirChildrenCache: HashMap<String, Array<SimpleFileInfo>> = HashMap()
    ) {
        isRpf7Group = true
        generation = 3
        seriesSubEra = "gen3_rpf7"
        cachedFolderFingerprint = computeFolderFingerprint(folderDoc, context, allFiles) ?: ""
        val isEnhanced = detectIsEnhanced(allFiles, stationRpfFiles)
        groupName = resolveFolderDisplayName("Gen3.2 Radio")
        val idPrefix = if (isEnhanced) "rpf7_enh_" else "rpf7_"
        mediaId = "$idPrefix${UUID.randomUUID()}"

        // Automatic First-Startup Key Discovery
        if (!Rpf7KeyManager.isUnlocked(context)) {
            tryAutoImportKeys()
        }

        val themePack = DynamicThemeManager.getCachedThemeForSeries(groupName)
        val logoUri = findFolderLogoUri(allFiles) ?: themePack?.groupLogoUri

        for (f in allFiles) {
            if (f.isDirectory) continue
            when (f.name.lowercase()) {
                "radio_adverts.rpf" -> rpf7AdvertsArchive = Rpf7Archive(context, f.name, f.uri)
                "radio_news.rpf" -> rpf7NewsArchive = Rpf7Archive(context, f.name, f.uri)
            }
        }

        val baseExpansions = resolveRpf7BaseExpansions(allFiles, stationRpfFiles, sharedDirChildrenCache)
        rpf7VenueSources = resolveRpf7VenueSources(allFiles, sharedDirChildrenCache)
        rpf7VenueArchive = null

        data class PendingRpf7Station(val order: Int, val stKey: String, val arch: Rpf7Archive)
        val seenKeys = HashSet<String>()
        val candidates = ArrayList<PendingRpf7Station>(stationRpfFiles.size + dlcStations.size)

        for (stFile in stationRpfFiles) {
            val stKey = stFile.name.lowercase(Locale.ROOT)
            if (!seenKeys.add(stKey)) continue
            val orderMatch = Regex("radio_(\\d+)").find(stKey)?.groupValues?.get(1)?.toIntOrNull()
            val extraSources = baseExpansions[stKey].orEmpty()
            candidates.add(
                PendingRpf7Station(
                    order = orderMatch ?: 999,
                    stKey = stKey,
                    arch = Rpf7Archive(
                        context = context,
                        rpfName = stFile.name,
                        sourceUri = stFile.uri,
                        extraSources = extraSources
                    )
                )
            )
        }

        for (dlc in dlcStations) {
            val stKey = dlc.descriptor.stationKey.lowercase(Locale.ROOT)
            if (!seenKeys.add(stKey)) continue
            val first = dlc.resolvedSources.firstOrNull() ?: continue
            val extra = dlc.resolvedSources.drop(1)
            val arch = Rpf7Archive(
                context = context,
                rpfName = dlc.descriptor.stationKey,
                sourceUri = first.rpfUri,
                innerDirFilter = first.innerDirFilter,
                allowedEntryNames = first.allowedEntryNames,
                looseAwcFiles = first.looseAwcFiles,
                extraSources = extra
            )
            candidates.add(PendingRpf7Station(dlc.descriptor.orderIndex, stKey, arch))
        }

        // Sort in official station order (RADIO_01 through RADIO_18, then DLC 20+)
        val sortedCandidates = candidates.sortedWith(compareBy({ it.order }, { it.stKey }))

        for (cand in sortedCandidates) {
            val stKey = cand.stKey
            val arch = cand.arch
            val info = Rpf7MetadataRepository.getStationInfo(stKey)
            val stDisplayName = info?.stationName ?: arch.rpfName
            val stMediaId = "$idPrefix${UUID.randomUUID()}"

            val iconUri = themePack?.let { DynamicThemeManager.resolveStationIconUri(it.stationIconUris, stDisplayName) }

            val meta = MediaMetadata.Builder()
                .setTitle(stDisplayName)
                .setDisplayTitle(stDisplayName)
                .setSubtitle(groupName)
                .setArtist(groupName)
                .setAlbumTitle(groupName)
                .setIsPlayable(true)
                .setIsBrowsable(false)
                .apply {
                    if (iconUri != null) setArtworkUri(iconUri)
                }
                .setExtras(Bundle().apply {
                    putString("media_id", stMediaId)
                    putString("group_name", groupName)
                    putString("series_format", resolvedFormatType())
                    putString("series_sub_era", seriesSubEra)
                })
                .build()

            stationList.add(MediaItem.Builder().setMediaId(stMediaId).setMediaMetadata(meta).build())
            rpf7StationArchives[stMediaId] = arch
            rpf7StationArchives[stDisplayName] = arch
            rpf7StationKeys[stMediaId] = stKey
            rpf7StationKeys[stDisplayName] = stKey
        }

        if (stationList.isNotEmpty()) {
            isIndexing = false
            folderAutoLogoUri = findFolderLogoUri(allFiles)
            val groupMeta = MediaMetadata.Builder()
                .setTitle(groupName)
                .setDisplayTitle(groupName)
                .setIsPlayable(false)
                .setIsBrowsable(true)
                .apply {
                    if (logoUri != null) setArtworkUri(logoUri)
                }
                .setExtras(Bundle().apply {
                    putString("media_id", mediaId)
                    putInt("station_count", stationList.size)
                    putString("series_format", resolvedFormatType())
                    if (seriesSubEra.isNotBlank()) {
                        putString("series_sub_era", seriesSubEra)
                    }
                })
                .build()
            mediaItem = MediaItem.Builder().setMediaId(mediaId).setMediaMetadata(groupMeta).build()
            isValid = true
            syncAndApplyRadioConf(allFiles)
        }
    }

    private fun tryAutoImportRpf3Keys() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        // (a) Check saved Settings key folder URI
        val savedKeyUri = prefs.getString("game_key_folder_uri", null)
            ?: prefs.getString("gtav_key_folder_uri", null)
        if (!savedKeyUri.isNullOrBlank()) {
            try {
                DocumentFile.fromTreeUri(context, Uri.parse(savedKeyUri))?.let { keyDoc ->
                    if (keyDoc.isDirectory) {
                        val res = Rpf3KeyManager.importFromFolder(context, keyDoc)
                        if (res is Rpf3KeyManager.ImportResult.Success) {
                            GTRadioLogger.log("StationGroup[GTA IV]: Successfully unlocked keys from saved settings folder: ${keyDoc.uri}")
                            return
                        }
                    }
                }
            } catch (e: Exception) {
                GTRadioLogger.log("StationGroup[GTA IV]: Auto-import from saved key folder failed", e)
            }
        }

        // (b) Check GTA IV / EFLC folder itself
        try {
            val res = Rpf3KeyManager.importFromFolder(context, folderDoc)
            if (res is Rpf3KeyManager.ImportResult.Success) {
                GTRadioLogger.log("StationGroup[GTA IV]: Successfully unlocked keys from audio folder: ${folderDoc.uri}")
                return
            }
        } catch (e: Exception) {
            GTRadioLogger.log("StationGroup[GTA IV]: Auto-import from audio folder failed", e)
        }

        // (c) Check parent and parent's parent (for nested pc/audio/sfx layouts)
        try {
            folderDoc.parentFile?.let { p1 ->
                if (p1.isDirectory) {
                    val res1 = Rpf3KeyManager.importFromFolder(context, p1)
                    if (res1 is Rpf3KeyManager.ImportResult.Success) {
                        GTRadioLogger.log("StationGroup[GTA IV]: Successfully unlocked keys from parent folder: ${p1.uri}")
                        return
                    }
                    p1.parentFile?.let { p2 ->
                        if (p2.isDirectory) {
                            val res2 = Rpf3KeyManager.importFromFolder(context, p2)
                            if (res2 is Rpf3KeyManager.ImportResult.Success) {
                                GTRadioLogger.log("StationGroup[GTA IV]: Successfully unlocked keys from grandparent folder: ${p2.uri}")
                                return
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            GTRadioLogger.log("StationGroup[GTA IV]: Auto-import from parent folders failed", e)
        }
    }

    private fun tryAutoImportKeys() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        // (a) Check saved Settings key folder URI
        val savedKeyUri = prefs.getString("game_key_folder_uri", null)
            ?: prefs.getString("gtav_key_folder_uri", null)
        if (!savedKeyUri.isNullOrBlank()) {
            try {
                DocumentFile.fromTreeUri(context, Uri.parse(savedKeyUri))?.let { keyDoc ->
                    if (keyDoc.isDirectory) {
                        val res = Rpf7KeyManager.importFromFolder(context, keyDoc, allowMagicDownload = true)
                        if (res is ImportResult.Success) {
                            GTRadioLogger.log("StationGroup[GTA V]: Successfully unlocked keys from saved settings folder: ${keyDoc.uri}")
                            return
                        }
                    }
                }
            } catch (e: Exception) {
                GTRadioLogger.log("StationGroup[GTA V]: Auto-import from saved key folder failed", e)
            }
        }

        // (b) Check GTA V audio folder itself (e.g. where GTA5.exe or .dat files live alongside RADIO_*.rpf)
        try {
            val res = Rpf7KeyManager.importFromFolder(context, folderDoc, allowMagicDownload = true)
            if (res is ImportResult.Success) {
                GTRadioLogger.log("StationGroup[GTA V]: Successfully unlocked keys from audio folder: ${folderDoc.uri}")
                return
            }
        } catch (e: Exception) {
            GTRadioLogger.log("StationGroup[GTA V]: Auto-import from audio folder failed", e)
        }

        // (c) Check parent/root library folder (and grandparent folder for nested layouts)
        try {
            folderDoc.parentFile?.let { parentDoc ->
                if (parentDoc.isDirectory) {
                    val res = Rpf7KeyManager.importFromFolder(context, parentDoc, allowMagicDownload = true)
                    if (res is ImportResult.Success) {
                        GTRadioLogger.log("StationGroup[GTA V]: Successfully unlocked keys from parent folder: ${parentDoc.uri}")
                        return
                    }
                    parentDoc.parentFile?.let { grandDoc ->
                        if (grandDoc.isDirectory) {
                            val res2 = Rpf7KeyManager.importFromFolder(context, grandDoc, allowMagicDownload = true)
                            if (res2 is ImportResult.Success) {
                                GTRadioLogger.log("StationGroup[GTA V]: Successfully unlocked keys from grandparent folder: ${grandDoc.uri}")
                                return
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            GTRadioLogger.log("StationGroup[GTA V]: Auto-import from parent folder failed", e)
        }
    }

    fun createRpf7Station(
        stationGroupId: String,
        stMediaId: String,
        stMediaItem: MediaItem,
        player: GTRadioPlayer,
        ctx: Context,
        adsEnabled: Boolean,
        weatherChatterEnabled: Boolean,
        newsReportsEnabled: Boolean,
        rpf7EngineMode: Rpf7BroadcastEngineMode = Rpf7BroadcastEngineMode.ENHANCED_HYBRID
    ): RadioStation {
        val titleKey = stMediaItem.mediaMetadata.title?.toString() ?: ""
        val arch = rpf7StationArchives[stMediaId]
            ?: rpf7StationArchives[titleKey]
            ?: rpf7StationArchives.values.first()
        val stKey = rpf7StationKeys[stMediaId]
            ?: rpf7StationKeys[titleKey]
            ?: arch.rpfName.lowercase()
        return Rpf7RadioStation(
            stationGroupId = stationGroupId,
            mediaId = stMediaId,
            mediaItem = stMediaItem,
            stationKey = stKey,
            stationArchive = arch,
            advertsArchive = rpf7AdvertsArchive,
            newsArchive = rpf7NewsArchive,
            player = player,
            context = ctx,
            adsEnabled = adsEnabled,
            weatherChatterEnabled = weatherChatterEnabled,
            newsReportsEnabled = newsReportsEnabled,
            engineMode = rpf7EngineMode
        )
    }

    private fun detectGen2RawStreams(files: Array<SimpleFileInfo>): Boolean {
        val oswMatches = HashMap<String, Uri>()
        val pcMatches = HashMap<String, Uri>()

        for (f in files) {
            if (f.isDirectory) continue
            val cleanName = f.name.trim().uppercase()
            if (cleanName.endsWith(".OSW")) {
                val code = cleanName.removeSuffix(".OSW")
                if (code in GEN2_STREAM_CODES) {
                    oswMatches[code] = f.uri
                }
            } else if (!cleanName.contains(".")) {
                if (cleanName in GEN2_STREAM_CODES) {
                    pcMatches[cleanName] = f.uri
                }
            } else if (cleanName.endsWith(".WAV") || cleanName.endsWith(".OGG")) {
                val code = cleanName.substringBeforeLast(".")
                if (code in GEN2_STREAM_CODES) {
                    pcMatches[code] = f.uri
                }
            }
        }

        val radioOswCount = oswMatches.keys.count { it != "ADVERTS" }
        val radioPcCount = pcMatches.keys.count { it != "ADVERTS" }

        if (radioOswCount >= 1) {
            isGen2RawGroup = true
            rawContainerType = Gen2ContainerType.MOBILE_OSW
            rawStreamUris.putAll(oswMatches)
            generation = 2
            seriesSubEra = "gen2"
            groupName = resolveFolderDisplayName("Gen2 Radio")
            GTRadioLogger.log("detectGen2RawStreams: Detected Gen2 OSW in '${folderDoc.name}' (${oswMatches.keys})")
            return true
        } else if (radioPcCount >= 1) {
            isGen2RawGroup = true
            rawContainerType = Gen2ContainerType.PC_STREAM
            rawStreamUris.putAll(pcMatches)
            generation = 2
            seriesSubEra = "gen2"
            groupName = resolveFolderDisplayName("Gen2 Radio")
            GTRadioLogger.log("detectGen2RawStreams: Detected Gen2 Streams in '${folderDoc.name}' (${pcMatches.keys})")
            return true
        }
        return false
    }

    @Synchronized
    fun getOrCreateArchive(streamCode: String): Gen2StreamArchive? {
        val code = streamCode.uppercase()
        archiveCache[code]?.let { return it }
        val uri = rawStreamUris[code] ?: return null
        val type = rawContainerType ?: return null
        val arch = Gen2StreamArchive(context, code, uri, type)
        archiveCache[code] = arch
        return arch
    }

    private fun getGen2RawStationsList(): ArrayList<MediaItem> {
        val list = ArrayList<MediaItem>()

        val themePack = DynamicThemeManager.getCachedThemeForSeries(groupName)
        for ((code, _) in rawStreamUris) {
            if (code == "ADVERTS") continue
            val stName = Gen2MetadataRepository.defaultStations[code]?.first ?: code
            val mediaId = "${folderDoc.uri}#SA_RAW#$code"

            val iconUri = themePack?.let { DynamicThemeManager.resolveStationIconUri(it.stationIconUris, stName) }
            val metadata = MediaMetadata.Builder()
                .setTitle(stName)
                .setDisplayTitle(stName)
                .setSubtitle(groupName)
                .setArtist(groupName)
                .setAlbumTitle(groupName)
                .setIsPlayable(true)
                .setIsBrowsable(false)
                .apply {
                    if (iconUri != null) setArtworkUri(iconUri)
                }
                .setExtras(Bundle().apply {
                    putString("media_id", mediaId)
                    putString("group_name", groupName)
                    putString("series_format", resolvedFormatType())
                    putString("series_sub_era", seriesSubEra)
                })
                .build()
            list.add(MediaItem.Builder().setMediaId(mediaId).setMediaMetadata(metadata).build())
        }
        list.sortBy { it.mediaMetadata.title?.toString() ?: "" }
        return list
    }

    private fun getMediaItem(folderDoc: DocumentFile, simpleFiles: Array<SimpleFileInfo>, groupName: String): MediaItem {
        val themePack = DynamicThemeManager.getCachedThemeForSeries(groupName)
        val logoUri = findFolderLogoUri(simpleFiles) ?: themePack?.groupLogoUri

        val metadata = MediaMetadata.Builder()
            .setTitle(groupName)
            .setDisplayTitle(groupName)
            .setIsPlayable(false)
            .setIsBrowsable(true)
            .apply {
                if (logoUri != null) setArtworkUri(logoUri)
            }
            .setExtras(Bundle().apply {
                putString("media_id", folderDoc.uri.toString())
                putInt("station_count", stationList.size)
                putString("series_format", resolvedFormatType())
                if (seriesSubEra.isNotBlank()) {
                    putString("series_sub_era", seriesSubEra)
                }
            })
            .build()
        return MediaItem.Builder()
            .setMediaId(folderDoc.uri.toString())
            .setMediaMetadata(metadata)
            .build()
    }

    private fun setupDataFromJson(folderDoc: DocumentFile, simpleFiles: Array<SimpleFileInfo>) {
        val jsonUri = simpleFiles.find { !it.isDirectory && it.name.equals("stationGroupInfo.json", ignoreCase = true) }?.uri
            ?: folderDoc.findFile("stationGroupInfo.json")?.uri
            ?: return

        var jsonString = ""
        try {
            val stringBuilder = StringBuilder()
            context.contentResolver.openInputStream(jsonUri)?.use { inputStream ->
                BufferedReader(InputStreamReader(inputStream)).use { reader ->
                    var line: String? = reader.readLine()
                    while (line != null) {
                        stringBuilder.append(line)
                        line = reader.readLine()
                    }
                }
            }
            jsonString = stringBuilder.toString()
        } catch (e: Exception) {
            GTRadioLogger.log("setupDataFromJson: Error reading stationGroupInfo.json in '${folderDoc.name}'", e)
        }

        if (jsonString.isBlank()) return
        val jsonObj = JSONObject(jsonString)
        generation = try { jsonObj.getInt("generation") } catch (_: Exception) { -1 }
        upstreamJsonName = try { jsonObj.getString("name").trim().takeIf { it.isNotEmpty() } } catch (_: Exception) { null }
        groupName = upstreamJsonName ?: (folderDoc.name ?: "")
    }

    private fun getStationsList(folderDoc: DocumentFile): ArrayList<MediaItem> {
        val list = ArrayList<MediaItem>()
        if (generation !in 1..3) return list

        val subDirs = folderDoc.listFiles().filter { x -> x.isDirectory }
        for (subDir in subDirs) {
            if (generation in 2..3 && subDir.uri.lastPathSegment?.uppercase()?.contains("ADVERTS") == true) continue
            if (generation == 3 && subDir.uri.lastPathSegment?.uppercase()?.contains("NEWS") == true) continue
            if (generation == 3 && subDir.uri.lastPathSegment?.uppercase()?.contains("WEATHER") == true) continue

            val stationName = subDir.name ?: ""
            val logoUri = subDir.listSimpleFiles(context).find { x -> !x.isDirectory && x.name.uppercase().contains("LOGO") }?.uri

            if (stationName.isNotBlank()) {
                val metadata = MediaMetadata.Builder()
                    .setTitle(stationName)
                    .setDisplayTitle(stationName)
                    .setSubtitle(groupName)
                    .setArtist(groupName)
                    .setAlbumTitle(groupName)
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .apply {
                        if (logoUri != null) setArtworkUri(logoUri)
                    }
                    .setExtras(Bundle().apply {
                        putString("media_id", subDir.uri.toString())
                        putString("group_name", groupName)
                    })
                    .build()
                val item = MediaItem.Builder()
                    .setMediaId(subDir.uri.toString())
                    .setMediaMetadata(metadata)
                    .build()
                list.add(item)
            }
        }
        list.sortBy { x -> x.mediaMetadata.title?.toString() ?: "" }
        return list
    }

    fun getStationIndex(stationMediaId: String): Int {
        return stationList.indexOfFirst { x -> x.mediaId == stationMediaId }
    }

    @Volatile private var rpf9PrewarmInFlight: Boolean = false

    suspend fun prewarmGen3Archives(context: Context) {
        if (!isRpf7Group && !isRpf3Group && !isRpf9Group) return
        val startMs = SystemClock.uptimeMillis()
        if (isRpf9Group) {
            if (rpf9SeriesIndex != null) return
            val shouldLog = synchronized(rpf9IndexingLock) {
                if (rpf9SeriesIndex != null || rpf9PrewarmInFlight) {
                    false
                } else {
                    rpf9PrewarmInFlight = true
                    true
                }
            }
            if (!shouldLog) {
                // Another coroutine is already warming this RPF9 index; wait without duplicating work/logs
                withContext(StationDispatchers.prewarmDispatcher) {
                    ensureRpf9SeriesIndex(context)
                }
                return
            }
            try {
                withContext(StationDispatchers.prewarmDispatcher) {
                    ensureRpf9SeriesIndex(context)
                }
                GTRadioLogger.log("[SCAN] Pre-warmed RPF9 index for '$groupName' in ${SystemClock.uptimeMillis() - startMs}ms")
            } finally {
                synchronized(rpf9IndexingLock) {
                    rpf9PrewarmInFlight = false
                }
            }
            return
        }
        if (isRpf7Group) {
            if (!Rpf7KeyManager.isUnlocked(context)) {
                Rpf7KeyManager.ensureKeysLoaded(context)
            }
            if (!Rpf7KeyManager.isUnlocked(context)) return

            val shared = listOfNotNull(rpf7AdvertsArchive, rpf7NewsArchive).distinct()
            val stations = rpf7StationArchives.values.distinct()
            val all = (shared + stations).distinct()
            val unindexed = all.filter { !it.isIndexed }
            if (unindexed.isEmpty()) return

            GTRadioLogger.log("[SCAN] Pre-warming ${unindexed.size} RPF7 TOC(s) for '$groupName' (playback-priority gated)...")
            withContext(StationDispatchers.prewarmDispatcher) {
                Rpf7MetadataRepository.ensureLoaded(context)
                for (arch in unindexed) {
                    if (!isActive) break
                    if (arch.isIndexed) continue
                    RadioTelemetryBridge.awaitPrewarmSlot(allowSettledPlayback = true)
                    if (!isActive) break
                    arch.ensureIndexed()
                    if (RadioTelemetryBridge.isPlaybackOrTuneActive.get()) {
                        delay(150L)
                    } else {
                        yield()
                    }
                }
            }
            GTRadioLogger.log("[SCAN] Pre-warmed ${unindexed.size} RPF7 TOC(s) for '$groupName' in ${SystemClock.uptimeMillis() - startMs}ms")
        } else if (isRpf3Group) {
            if (!Rpf3KeyManager.isUnlocked(context)) {
                Rpf3KeyManager.ensureKeyLoaded(context)
            }
            if (!Rpf3KeyManager.isUnlocked(context)) return

            val shared = (listOfNotNull(
                rpf3AdvertsArchive,
                rpf3NewsArchive,
                rpf3WeatherArchive,
                rpf3ExtraTracksArchive,
                rpf3Ep1SfxArchive,
                rpf3Ep2SfxArchive
            ) + rpf3ExtraAdvertsArchives + rpf3ExtraNewsArchives + rpf3ExtraWeatherArchives).distinct()
            val stations = (rpf3StationArchives.values +
                rpf3CombinedSpecs.values.flatMap { listOfNotNull(it.baseStationArchive, it.episodicStationArchive, it.baseExtraTracksArchive, it.episodicExtraTracksArchive) }).distinct()
            val all = (shared + stations).distinct()
            val unindexed = all.filter { !it.isIndexed }
            if (unindexed.isEmpty()) return

            GTRadioLogger.log("[SCAN] Pre-warming ${unindexed.size} RPF3 TOC(s) for '$groupName' (playback-priority gated)...")
            withContext(StationDispatchers.prewarmDispatcher) {
                Rpf3MetadataRepository.ensureLoaded(context)
                for (arch in unindexed) {
                    if (!isActive) break
                    if (arch.isIndexed) continue
                    RadioTelemetryBridge.awaitPrewarmSlot(allowSettledPlayback = true)
                    if (!isActive) break
                    arch.ensureIndexed()
                    if (RadioTelemetryBridge.isPlaybackOrTuneActive.get()) {
                        delay(150L)
                    } else {
                        yield()
                    }
                }
            }
            GTRadioLogger.log("[SCAN] Pre-warmed ${unindexed.size} RPF3 TOC(s) for '$groupName' in ${SystemClock.uptimeMillis() - startMs}ms")
        }
    }

    fun toCachedDescriptor(): LibraryIndexCache.CachedGroupDescriptor {
        val format = resolvedFormatType()
        val shared = HashMap<String, String>()
        rpf9DataUri?.let { shared["rpf9_data"] = it.toString() }
        val srcForCache = rpf9ArchiveSource
        val cachedRpf9Packs = if (srcForCache != null && srcForCache.isModular && srcForCache.packFiles.isNotEmpty()) {
            srcForCache.packFiles.map { pf ->
                LibraryIndexCache.CachedRpf9PackFile(
                    packName = pf.packName,
                    uri = pf.uri.toString(),
                    kindOrdinal = pf.kind.ordinal
                )
            }
        } else {
            emptyList()
        }
        if (srcForCache != null) {
            srcForCache.configRpfUri?.let { shared["rpf9_audio"] = it.toString() }
            shared["rpf9_modular"] = if (srcForCache.isModular) "1" else "0"
            shared["rpf9_mode"] = srcForCache.sourceMode.ordinal.toString()
            srcForCache.looseConfig?.let { lc ->
                shared["rpf9_cfg_music"] = lc.musicRelUri.toString()
                shared["rpf9_cfg_sounds"] = lc.soundsRelUri.toString()
                lc.speech2RelUri?.let { shared["rpf9_cfg_speech2"] = it.toString() }
                lc.packListUri?.let { shared["rpf9_cfg_packlist"] = it.toString() }
            }
            srcForCache.textBundle?.let { tb ->
                tb.channelRosterUri?.let { shared["rpf9_tb_roster"] = it.toString() }
                tb.englishMainUri?.let { shared["rpf9_tb_english"] = it.toString() }
                tb.trackIdIndexUri?.let { shared["rpf9_tb_tid_idx"] = it.toString() }
                tb.trackIdStringsUri?.let { shared["rpf9_tb_tid_str"] = it.toString() }
            }
        } else {
            rpf9AudioUri?.let { shared["rpf9_audio"] = it.toString() }
        }
        rpf3ExtraTracksArchive?.sourceUri?.let { shared["extra_tracks"] = it.toString() }
        rpf3Ep1SfxArchive?.sourceUri?.let { shared["ep1_sfx"] = it.toString() }
        rpf3Ep2SfxArchive?.sourceUri?.let { shared["ep2_sfx"] = it.toString() }
        rpf3AmbientStreamsArchive?.sourceUri?.let { shared["ambient_streams"] = it.toString() }
        rpf3LoadingArchive?.sourceUri?.let { shared["loading"] = it.toString() }
        rpf3AdvertsArchive?.sourceUri?.let { shared["adverts"] = it.toString() }
        rpf3NewsArchive?.sourceUri?.let { shared["news"] = it.toString() }
        rpf3WeatherArchive?.sourceUri?.let { shared["weather"] = it.toString() }
        rpf7AdvertsArchive?.sourceUri?.let { shared["adverts"] = it.toString() }
        rpf7NewsArchive?.sourceUri?.let { shared["news"] = it.toString() }
        val cachedRpf7VenueSources = if (isRpf7Group && rpf7VenueSources.isNotEmpty()) {
            rpf7VenueSources.map { src ->
                LibraryIndexCache.CachedArchiveSource(
                    rpfUri = src.rpfUri.toString(),
                    innerDirFilter = src.innerDirFilter,
                    allowedEntryNames = src.allowedEntryNames?.sorted(),
                    looseAwcFiles = src.looseAwcFiles?.map { f ->
                        LibraryIndexCache.CachedSimpleFile(
                            uri = f.uri.toString(),
                            name = f.name,
                            id = f.id,
                            isDirectory = f.isDirectory
                        )
                    },
                    entryNamePrefixOnCollision = src.entryNamePrefixOnCollision
                )
            }
        } else {
            emptyList()
        }

        val cachedStations = stationList.map { st ->
            val meta = st.mediaMetadata
            val exMap = HashMap<String, String>()
            meta.extras?.let { b ->
                for (k in b.keySet()) {
                    b.getString(k)?.let { exMap[k] = it }
                }
            }
            var fUri = ""
            var archKey = ""
            var rpf = ""
            var innerFilter: String? = null
            var allowedNames: List<String>? = null
            var looseFiles: List<LibraryIndexCache.CachedSimpleFile>? = null
            var extraSourcesList: List<LibraryIndexCache.CachedArchiveSource>? = null
            if (isRpf3Group) {
                val a = rpf3StationArchives[st.mediaId]
                fUri = a?.sourceUri?.toString() ?: ""
                rpf = a?.rpfName ?: ""
                archKey = rpf3StationKeys[st.mediaId] ?: ""
            } else if (isRpf7Group) {
                val a = rpf7StationArchives[st.mediaId]
                fUri = a?.sourceUri?.toString() ?: ""
                rpf = a?.rpfName ?: ""
                archKey = rpf7StationKeys[st.mediaId] ?: ""
                innerFilter = a?.innerDirFilter
                allowedNames = a?.allowedEntryNames?.sorted()
                looseFiles = a?.looseAwcFiles?.map {
                    LibraryIndexCache.CachedSimpleFile(
                        uri = it.uri.toString(),
                        name = it.name,
                        id = it.id,
                        isDirectory = it.isDirectory
                    )
                }
                extraSourcesList = a?.extraSources?.takeIf { it.isNotEmpty() }?.map { src ->
                    LibraryIndexCache.CachedArchiveSource(
                        rpfUri = src.rpfUri.toString(),
                        innerDirFilter = src.innerDirFilter,
                        allowedEntryNames = src.allowedEntryNames?.sorted(),
                        looseAwcFiles = src.looseAwcFiles?.map { f ->
                            LibraryIndexCache.CachedSimpleFile(
                                uri = f.uri.toString(),
                                name = f.name,
                                id = f.id,
                                isDirectory = f.isDirectory
                            )
                        },
                        entryNamePrefixOnCollision = src.entryNamePrefixOnCollision
                    )
                }
            } else if (isRpf9Group) {
                val stHash = rpf9StationHashes[st.mediaId] ?: rpf9StationHashes[meta.title?.toString() ?: ""]
                fUri = rpf9ArchiveSource?.anchorConfigUri?.toString() ?: rpf9AudioUri?.toString() ?: ""
                archKey = stHash?.let { String.format(Locale.ROOT, "%08x", it) } ?: ""
                rpf = "audio.rpf"
            } else if (isGen1RawGroup) {
                val sfi = gen1StationFiles[st.mediaId]
                fUri = sfi?.uri?.toString() ?: ""
                archKey = sfi?.name ?: ""
            } else if (isGen2RawGroup) {
                val code = st.mediaId.substringAfter("#SA_RAW#")
                fUri = rawStreamUris[code]?.toString() ?: ""
                archKey = code
            } else {
                fUri = st.mediaId
            }
            LibraryIndexCache.CachedStationDescriptor(
                mediaId = st.mediaId,
                name = meta.title?.toString() ?: "",
                fileUri = fUri,
                archiveKey = archKey,
                rpfName = rpf,
                iconUri = meta.artworkUri?.toString(),
                extras = exMap,
                innerDirFilter = innerFilter,
                allowedEntryNames = allowedNames,
                looseAwcFiles = looseFiles,
                extraSources = extraSourcesList
            )
        }

        return LibraryIndexCache.CachedGroupDescriptor(
            groupId = mediaItem.mediaId,
            groupName = groupName,
            folderUri = folderDoc.uri.toString(),
            formatType = format,
            generation = generation,
            gameCode = gen1GameCode,
            rawContainerType = rawContainerType?.name,
            rawStreamUris = rawStreamUris.mapValues { it.value.toString() },
            sharedUris = shared,
            logoUri = if (::mediaItem.isInitialized) mediaItem.mediaMetadata.artworkUri?.toString() else null,
            stations = cachedStations,
            folderFingerprint = cachedFolderFingerprint,
            seriesSubEra = seriesSubEra,
            rpf9PackFiles = cachedRpf9Packs,
            seriesId = if (canonicalSeriesId.isBlank()) computeCanonicalSeriesId() else canonicalSeriesId,
            baseDisplayName = baseDisplayName.ifBlank { groupName },
            customDisplayName = customDisplayName,
            seriesLogoUri = radioConfSeriesLogoUri?.toString(),
            customIconUris = radioConfIconUris.mapValues { it.value.toString() },
            radioConfUri = radioConfUri?.toString(),
            radioConfIconFolder = radioConfIconFolder,
            rpf7VenueSources = cachedRpf7VenueSources
        )
    }
}
