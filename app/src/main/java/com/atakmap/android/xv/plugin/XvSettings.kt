package com.atakmap.android.xv.plugin

import android.content.SharedPreferences
import com.atakmap.android.xv.audio.TptTone
import com.atakmap.android.xv.radio.BridgeMeta
import com.atakmap.android.xv.radio.RadioBridgeConfig
import com.atakmap.android.xv.radio.RadioClass
import com.atakmap.android.xv.radio.RadioInterfaceKind
import com.atakmap.android.xv.radio.RadioService
import com.atakmap.android.xv.radio.ToneSpec
import com.atakmap.android.xv.radio.TxConditioner
import com.atakmap.android.xv.radio.TxMode
import com.atakmap.android.xv.transport.multicast.ChannelMulticastConfig
import com.atakmap.android.xv.transport.multicast.LegacyCryptoPolicyMigration
import com.atakmap.android.xv.transport.multicast.MulticastGroupDerivation

// Persistent settings for the XV plugin. Wraps a SharedPreferences
// provider so call sites read "settings.persistedX()" / "settings.persistX()"
// without threading a Context (or a nullable MapView) through every layer.
//
// Construction takes a `() -> SharedPreferences?` provider rather than a
// fixed SharedPreferences reference so the provider can return null
// during early lifecycle (before the MapView's context is attached) —
// every accessor gracefully degrades to the on-disk default in that
// window instead of NPE.
//
// Extracted from XvMapComponent during the L5+L6 split. Pure data
// surface — no Android dependencies beyond SharedPreferences itself.
class XvSettings(
    private val prefsProvider: () -> SharedPreferences?,
) {
    private fun prefs(): SharedPreferences? = prefsProvider()

    // Persisted across plugin loads in SharedPreferences (PREF_TAK_SERVER_HOST).
    // Null/blank = no explicit pick; TakServerDiscovery.pickPreferred falls
    // back to auto (first connected, else first configured). Written from
    // the Settings → Server picker; read by connectMumbleWithDefaults on
    // every plugin start and by connectedTakHost() for the live label.
    fun persistedPreferredTakHost(): String? = prefs()?.getString(PREF_TAK_SERVER_HOST, null)?.takeIf { it.isNotBlank() }

    fun persistPreferredTakHost(host: String?) {
        prefs()?.edit()?.apply {
            if (host.isNullOrBlank()) remove(PREF_TAK_SERVER_HOST) else putString(PREF_TAK_SERVER_HOST, host)
            apply()
        }
    }

    fun persistedAinaMac(): String? = prefs()?.getString(PREF_AINA_MAC, null)

    fun persistAinaMac(mac: String?) {
        prefs()?.edit()?.apply {
            if (mac == null) remove(PREF_AINA_MAC) else putString(PREF_AINA_MAC, mac)
            apply()
        }
    }

    // External button — an OPTIONAL second bonded BT PTT input whose
    // button drives slot 0 in parallel with the primary speakermic.
    // Button-only role: a BLE PTT puck (Pryme BT-PTT-Z, PTT-Z01, generic
    // BLE-HID). Motorcyclist use case: AINA helmet speakermic + Pryme
    // handlebar puck both keying VS1. Independent of the primary so the
    // operator can swap either side without affecting the other.
    // Null/blank = no external button selected (single-input behaviour).
    fun persistedExternalButtonMac(): String? =
        prefs()?.getString(PREF_EXTERNAL_BUTTON_MAC, null)?.takeIf { it.isNotBlank() }

    fun persistExternalButtonMac(mac: String?) {
        prefs()?.edit()?.apply {
            if (mac.isNullOrBlank()) remove(PREF_EXTERNAL_BUTTON_MAC) else putString(PREF_EXTERNAL_BUTTON_MAC, mac)
            apply()
        }
    }

    // The operator turned the Bluetooth button slot OFF (picked "Off").
    // Distinct from "never set up": while set, nothing auto-assigns a
    // button to the slot (launch auto-connect, the Settings picker, a
    // newly paired puck). Cleared only when the operator picks or adds a
    // button again.
    fun externalButtonOff(): Boolean = prefs()?.getBoolean(PREF_EXTERNAL_BUTTON_OFF, false) ?: false

    fun persistExternalButtonOff(off: Boolean) {
        prefs()?.edit()?.apply {
            if (off) putBoolean(PREF_EXTERNAL_BUTTON_OFF, true) else remove(PREF_EXTERNAL_BUTTON_OFF)
            apply()
        }
    }

    fun persistedExternalButtonKind(): String? =
        prefs()?.getString(PREF_EXTERNAL_BUTTON_KIND, null)?.takeIf { it.isNotBlank() }

    fun persistExternalButtonKind(kind: String?) {
        prefs()?.edit()?.apply {
            if (kind.isNullOrBlank()) remove(PREF_EXTERNAL_BUTTON_KIND) else putString(PREF_EXTERNAL_BUTTON_KIND, kind)
            apply()
        }
    }

    // Manually-added BLE PTT devices (HM-10-based buttons — PTT-Z01,
    // Pryme BT-PTT-Z, etc.). These buttons don't always show up in
    // adapter.bondedDevices with a classifier-friendly SDP UUID set
    // (PTT-Z01 in particular doesn't bond via system BT settings at
    // all), so the settings picker would otherwise never surface them.
    // We persist them here so the operator sees them in the picker on
    // every subsequent plugin launch until they explicitly remove one.
    //
    // Storage format: Set<String> where each element is "MAC|Name".
    // Name is best-effort — HM-10 modules sometimes advertise nothing,
    // in which case we fall back to the MAC as the display label.
    fun knownBlePttDevices(): List<Pair<String, String?>> {
        val raw = prefs()?.getStringSet(PREF_BLE_PTT_KNOWN, emptySet()) ?: emptySet()
        return raw.mapNotNull { entry ->
            val idx = entry.indexOf('|')
            if (idx < 0) {
                entry.takeIf { it.isNotBlank() }?.let { it to null }
            } else {
                val mac = entry.substring(0, idx)
                val name = entry.substring(idx + 1).takeIf { it.isNotBlank() }
                if (mac.isBlank()) null else mac to name
            }
        }.sortedBy { (mac, name) -> (name ?: mac).lowercase() }
    }

    fun addKnownBlePttDevice(
        mac: String,
        name: String?,
    ) {
        val normalized = mac.trim().uppercase().takeIf { it.isNotBlank() } ?: return
        val existing =
            prefs()
                ?.getStringSet(PREF_BLE_PTT_KNOWN, emptySet())
                ?.toMutableSet()
                ?: mutableSetOf()
        // Replace any existing entry for the same MAC so the name gets
        // updated if the operator re-added the device after learning
        // its advertised name.
        existing.removeAll { it.startsWith("$normalized|") || it == normalized }
        val cleanName = name?.trim()?.takeIf { it.isNotBlank() && !it.contains('|') }
        existing.add(if (cleanName != null) "$normalized|$cleanName" else normalized)
        prefs()?.edit()?.putStringSet(PREF_BLE_PTT_KNOWN, existing)?.apply()
    }

    fun removeKnownBlePttDevice(mac: String) {
        val normalized = mac.trim().uppercase().takeIf { it.isNotBlank() } ?: return
        val existing =
            prefs()
                ?.getStringSet(PREF_BLE_PTT_KNOWN, emptySet())
                ?.toMutableSet()
                ?: return
        val before = existing.size
        existing.removeAll { it.startsWith("$normalized|") || it == normalized }
        if (existing.size != before) {
            prefs()?.edit()?.putStringSet(PREF_BLE_PTT_KNOWN, existing)?.apply()
        }
    }

    // Operator preference: should XV auto-connect a compatible
    // speakermic / BLE PTT button it detects in the bond table on
    // plugin load? Default true so first-launch UX is "pair the device
    // in Android Settings → open ATAK → it just works." Operators who
    // don't want the auto-pick (e.g. running multiple speakermics for
    // testing) can flip this off and rely on the explicit AINA picker
    // in Settings → Preferences. Persists across launches.
    fun persistedAutoConnectBtEnabled(): Boolean =
        prefs()?.getBoolean(PREF_AUTO_CONNECT_BT, true) ?: true

    fun persistAutoConnectBtEnabled(enabled: Boolean) {
        prefs()?.edit()?.putBoolean(PREF_AUTO_CONNECT_BT, enabled)?.apply()
    }

    // Per-MAC protocol override used when the SDP-based classifier picks
    // wrong. Necessary because the AINA APTT v18 spec doesn't put the V2
    // BLE vendor service `127FACE1-...` in the BR/EDR SDP record — it's
    // only discoverable via a live GATT connect. For a dual-mode V2
    // device whose SDP cache shows SPP + HFP + battery (no vendor UUID),
    // `classifyButtonProtocol` falls back to SPP → V1, and the operator
    // never gets BLE button events. Once they've identified the device
    // as V2 (e.g. via the debug AINA_CONNECT --es kind v2 broadcast),
    // they persist a per-MAC override here so every subsequent connect
    // skips the misclassification. V1 devices that aren't overridden
    // continue using the auto-detect path — no regression risk.
    //
    // Valid values: "v1" (SPP), "v2" (BLE GATT), "ble-hid" (generic
    // BLE PTT), or null/empty to clear the override.
    fun persistedAinaProtocolOverride(mac: String?): String? {
        if (mac.isNullOrBlank()) return null
        return prefs()?.getString(prefAinaProtocolKeyFor(mac), null)?.takeIf { it.isNotBlank() }
    }

    fun persistAinaProtocolOverride(
        mac: String?,
        proto: String?,
    ) {
        if (mac.isNullOrBlank()) return
        val key = prefAinaProtocolKeyFor(mac)
        prefs()?.edit()?.apply {
            if (proto.isNullOrBlank()) remove(key) else putString(key, proto.lowercase())
            apply()
        }
    }

    // Removes any persisted override for [mac]. Called from the
    // BOND_NONE branch of the bond-state receiver so that a re-pair
    // (a likely operator response to a misbehaving AINA) starts from
    // a clean auto-detect rather than a stale override that might no
    // longer match the device's firmware. Idempotent: safe to call
    // for a MAC with no recorded override.
    fun clearAinaProtocolOverride(
        mac: String?,
        reason: String = "manual",
    ) {
        if (mac.isNullOrBlank()) return
        val key = prefAinaProtocolKeyFor(mac)
        prefs()?.edit()?.remove(key)?.apply()
        android.util.Log.i("XvSettings", "override cleared mac=${redactMacForLog(mac)} reason=$reason")
    }

    private fun redactMacForLog(mac: String): String {
        val parts = mac.split(":")
        if (parts.size != 6) return "??:XX:XX:XX:XX:??"
        return "${parts.first()}:XX:XX:XX:XX:${parts.last()}"
    }

    private fun prefAinaProtocolKeyFor(mac: String): String = PREF_AINA_PROTOCOL_PREFIX + mac.uppercase()

    fun persistedLatchedMode(): Boolean = prefs()?.getBoolean(PREF_LATCHED, false) ?: false

    fun persistLatchedMode(enabled: Boolean) {
        prefs()?.edit()?.putBoolean(PREF_LATCHED, enabled)?.apply()
    }

    fun persistedHotMicMode(): Boolean = prefs()?.getBoolean(PREF_HOT_MIC, false) ?: false

    fun persistHotMicMode(enabled: Boolean) {
        prefs()?.edit()?.putBoolean(PREF_HOT_MIC, enabled)?.apply()
    }

    fun persistedTptTone(): TptTone = TptTone.fromName(prefs()?.getString(PREF_TPT_TONE, null))

    fun persistTptTone(tone: TptTone) {
        prefs()?.edit()?.putString(PREF_TPT_TONE, tone.name)?.apply()
    }

    // PTT-timeout slider is pinned to 20–90 s in the UI (xv_settings.xml
    // SeekBar min/max). Default 30. Old persisted values from the prior
    // 0–120 range are coerced into the new range on read so an upgraded
    // install doesn't surface an out-of-range slider.
    fun persistedPttTimeout(): Int =
        (prefs()?.getInt(PREF_PTT_TIMEOUT, 30) ?: 30).coerceIn(PTT_TIMEOUT_MIN_SEC, PTT_TIMEOUT_MAX_SEC)

    fun persistPttTimeout(s: Int) {
        prefs()?.edit()?.putInt(PREF_PTT_TIMEOUT, s.coerceIn(PTT_TIMEOUT_MIN_SEC, PTT_TIMEOUT_MAX_SEC))?.apply()
    }

    fun persistedLatchedTimeout(): Int = prefs()?.getInt(PREF_LATCHED_TIMEOUT, 180) ?: 180

    fun persistLatchedTimeout(s: Int) {
        prefs()?.edit()?.putInt(PREF_LATCHED_TIMEOUT, s.coerceAtLeast(0))?.apply()
    }

    // Whether status tones (channel join/leave chirps) are enabled.
    // Default ON — matches the VX 2.1 default. User can toggle in
    // Preferences. Read on every play so live toggles take effect
    // immediately without a transport reconnect.
    fun persistedStatusTonesEnabled(): Boolean = prefs()?.getBoolean(PREF_STATUS_TONES, true) ?: true

    fun persistStatusTonesEnabled(enabled: Boolean) {
        prefs()?.edit()?.putBoolean(PREF_STATUS_TONES, enabled)?.apply()
    }

    // Last-joined primary channel. Written by onChannelChanged on
    // every slot-0 move (excluding "TAK PRIVATE - …" temp channels);
    // read by connectMumbleWithDefaults to override server-side default
    // channel placement on reconnect.
    fun persistedPrimaryChannel(): String = prefs()?.getString(PREF_PRIMARY_CHANNEL, "").orEmpty()

    fun persistPrimaryChannel(name: String) {
        prefs()?.edit()?.putString(PREF_PRIMARY_CHANNEL, name)?.apply()
    }

    // Channel 2 (VS2 / secondary slot). Blank = channel 2 off. Written on
    // every operator pick, completed swap, and server-confirmed slot-1
    // move (temp private-call channels excluded); read on connect so
    // channel 2 is restored alongside channel 1.
    fun persistedSecondaryChannel(): String = prefs()?.getString(PREF_SECONDARY_CHANNEL, "").orEmpty()

    fun persistSecondaryChannel(name: String) {
        prefs()?.edit()?.putString(PREF_SECONDARY_CHANNEL, name)?.apply()
    }

    // Left-handed layout: main-panel PTT buttons sit at the start (left)
    // of each channel row. Display-only; PTT → channel mapping unchanged.
    fun persistedPttOnLeft(): Boolean = prefs()?.getBoolean(PREF_PTT_ON_LEFT, false) ?: false

    /** Emergency-button alert (EmergencyAlertSetting): ATAK type name or OFF; default 911. */
    fun persistedEmergencyAlert(): String = com.atakmap.android.xv.emergency.EmergencyAlertSetting.normalize(
        prefs()?.getString(PREF_EMERGENCY_ALERT, null)
    )

    fun persistEmergencyAlert(choice: String) {
        prefs()?.edit()?.putString(PREF_EMERGENCY_ALERT, choice)?.apply()
    }

    fun persistPttOnLeft(onLeft: Boolean) {
        prefs()?.edit()?.putBoolean(PREF_PTT_ON_LEFT, onLeft)?.apply()
    }

    // On-map PTT buttons (map HUD). ON by default: a fresh install shows
    // them; operators can turn them off in Settings › TX/RX.
    fun persistedMapPttEnabled(): Boolean = prefs()?.getBoolean(PREF_MAP_PTT, true) ?: true

    fun persistMapPttEnabled(enabled: Boolean) {
        prefs()?.edit()?.putBoolean(PREF_MAP_PTT, enabled)?.apply()
    }

    // Map PTT button size: SMALL / MEDIUM / LARGE (share of the screen's
    // shorter side). Default MEDIUM.
    fun persistedMapPttSize(): String = prefs()?.getString(PREF_MAP_PTT_SIZE, "MEDIUM") ?: "MEDIUM"

    fun persistMapPttSize(size: String) {
        prefs()?.edit()?.putString(PREF_MAP_PTT_SIZE, size)?.apply()
    }

    // Snapshot of the server's channel directory, refreshed while
    // Mumble is connected (1 Hz tick, write-on-change). This is what
    // makes registration configure EVERY channel for offline use: when
    // the server later becomes unreachable, the picker and the mesh
    // failover layer still know the full channel set — not just the
    // last-joined one.
    fun persistedKnownChannels(): List<String> = prefs()?.getStringSet(PREF_KNOWN_CHANNELS, null)?.sorted().orEmpty()

    fun persistKnownChannels(names: Collection<String>) {
        prefs()?.edit()?.putStringSet(PREF_KNOWN_CHANNELS, names.toSet())?.apply()
    }

    // Remove a single channel from the known-channel directory (by
    // canonical name, so a display-spelling difference still matches).
    // "Forget" needs this: without it the directory keeps re-listing a
    // channel the operator removed. A live server channel legitimately
    // reappears on the next directory snapshot; an ad-hoc/offline one
    // stays gone.
    fun removeKnownChannel(name: String) {
        val canonical = MulticastGroupDerivation.canonicalChannelName(name)
        val existing =
            prefs()
                ?.getStringSet(PREF_KNOWN_CHANNELS, emptySet())
                ?.toMutableSet()
                ?: return
        val before = existing.size
        existing.removeAll { MulticastGroupDerivation.canonicalChannelName(it) == canonical }
        if (existing.size != before) {
            prefs()?.edit()?.putStringSet(PREF_KNOWN_CHANNELS, existing)?.apply()
        }
        removeChannelServer(name)
    }

    // Wipe the whole known-channel directory + every per-channel
    // multicast override — the storage half of "forget all channels".
    // The master toggles and keys are handled by the caller.
    fun clearKnownChannels() {
        prefs()?.edit()?.remove(PREF_KNOWN_CHANNELS)?.remove(PREF_CHANNEL_SERVER)?.apply()
    }

    // Originating-server directory: canonical channel name → server host.
    // Channel identity is really (server, channel) — the same name on two
    // servers is two different multicast channels — but the known-channel
    // set is a flat name list, so this parallel map records which server a
    // channel was last seen on for the grouped/hierarchical picker.
    // Stored as a Set of "<host> <canonical>" entries — host FIRST because a
    // hostname has no spaces, so the first space splits cleanly even when
    // the channel name contains spaces. Ad-hoc / peer-discovered channels
    // have no entry (unknown server).
    fun channelServer(name: String): String? {
        val canonical = MulticastGroupDerivation.canonicalChannelName(name)
        return prefs()
            ?.getStringSet(PREF_CHANNEL_SERVER, emptySet())
            ?.firstOrNull { it.substringAfter(' ', "") == canonical }
            ?.substringBefore(' ')
            ?.takeIf { it.isNotBlank() }
    }

    fun persistChannelServer(
        name: String,
        host: String,
    ) {
        if (host.isBlank()) return
        val canonical = MulticastGroupDerivation.canonicalChannelName(name)
        if (canonical.isBlank()) return
        val existing =
            prefs()
                ?.getStringSet(PREF_CHANNEL_SERVER, emptySet())
                ?.toMutableSet()
                ?: mutableSetOf()
        existing.removeAll { it.substringAfter(' ', "") == canonical }
        existing.add("$host $canonical")
        prefs()?.edit()?.putStringSet(PREF_CHANNEL_SERVER, existing)?.apply()
    }

    fun removeChannelServer(name: String) {
        val canonical = MulticastGroupDerivation.canonicalChannelName(name)
        val existing =
            prefs()
                ?.getStringSet(PREF_CHANNEL_SERVER, emptySet())
                ?.toMutableSet()
                ?: return
        if (existing.removeAll { it.substringAfter(' ', "") == canonical }) {
            prefs()?.edit()?.putStringSet(PREF_CHANNEL_SERVER, existing)?.apply()
        }
    }

    fun clearAllChannelMulticastConfigs() {
        prefs()?.edit()?.remove(PREF_CHANNEL_MULTICAST)?.apply()
    }

    // Global mesh-voice (multicast) master toggle. When ON, every
    // joined Mumble channel gets an auto-derived multicast failover
    // leg (FAILOVER mode, XV-native encrypted) unless a per-channel
    // config below overrides it. Default OFF for the first release
    // carrying the feature — operators opt in deliberately while the
    // failover path soaks; flipping the default is a one-line change.
    fun persistedMeshVoiceEnabled(): Boolean = prefs()?.getBoolean(PREF_MESH_VOICE_ENABLED, false) ?: false

    fun persistMeshVoiceEnabled(enabled: Boolean) {
        prefs()?.edit()?.putBoolean(PREF_MESH_VOICE_ENABLED, enabled)?.apply()
    }

    // Mission auto-channels master toggle. When ON, the operator's active
    // ATAK Data Sync mission drives the primary voice channel: XV derives
    // a deterministic channel name from the mission, creates it on the
    // server if the server allows and it doesn't exist, and joins it — so
    // a whole mission team lands on one voice channel with no manual
    // coordination (and, with mesh voice on, its failover leg follows for
    // free). Default OFF; opt-in like mesh voice. See
    // MissionChannelProvisioner for the reconciliation policy.
    fun persistedMissionChannelsEnabled(): Boolean = prefs()?.getBoolean(PREF_MISSION_CHANNELS_ENABLED, false) ?: false

    fun persistMissionChannelsEnabled(enabled: Boolean) {
        prefs()?.edit()?.putBoolean(PREF_MISSION_CHANNELS_ENABLED, enabled)?.apply()
    }

    // Per-channel multicast overrides, stored as a Set<String> of
    // canonical-JSON ChannelMulticastConfig entries (one JSON object
    // per element — same shape the comms-plan bundle embeds). Absence
    // of an entry for a channel means "use the auto-derived default",
    // NOT "multicast off"; see ChannelMulticastConfig.defaultFor.
    // Entries that fail to parse (e.g. written by a newer XV with an
    // enum this build doesn't know) are skipped, degrading that
    // channel to the default rather than failing channel setup.
    //
    // Every config read here is normalized to the mesh-policy invariant
    // (ChannelMulticastConfig.meshPolicyNormalized), so a stale PREFERRED /
    // CLEARTEXT XV-native entry (e.g. written by an older build after the
    // one-time migration ran) can never reach a live leg.
    fun channelMulticastConfigs(): List<ChannelMulticastConfig> = rawChannelMulticastConfigs().map { it.meshPolicyNormalized() }

    private fun rawChannelMulticastConfigs(): List<ChannelMulticastConfig> {
        val raw = prefs()?.getStringSet(PREF_CHANNEL_MULTICAST, emptySet()) ?: emptySet()
        return raw
            .mapNotNull { ChannelMulticastConfig.fromJson(it) }
            .sortedBy { it.channelName }
    }

    fun channelMulticastConfigFor(channelName: String): ChannelMulticastConfig? {
        val canonical = MulticastGroupDerivation.canonicalChannelName(channelName)
        return channelMulticastConfigs().firstOrNull { it.channelName == canonical }
    }

    // Upsert by canonical channel name: at most one override per
    // channel, and a re-save replaces the prior one.
    fun persistChannelMulticastConfig(cfg: ChannelMulticastConfig) {
        val canonical =
            cfg
                .copy(channelName = MulticastGroupDerivation.canonicalChannelName(cfg.channelName))
                .meshPolicyNormalized()
        val existing =
            prefs()
                ?.getStringSet(PREF_CHANNEL_MULTICAST, emptySet())
                ?.toMutableSet()
                ?: mutableSetOf()
        existing.removeAll { ChannelMulticastConfig.fromJson(it)?.channelName == canonical.channelName }
        existing.add(canonical.toJson())
        prefs()?.edit()?.putStringSet(PREF_CHANNEL_MULTICAST, existing)?.apply()
    }

    fun removeChannelMulticastConfig(channelName: String) {
        val canonical = MulticastGroupDerivation.canonicalChannelName(channelName)
        val existing =
            prefs()
                ?.getStringSet(PREF_CHANNEL_MULTICAST, emptySet())
                ?.toMutableSet()
                ?: return
        val before = existing.size
        existing.removeAll { ChannelMulticastConfig.fromJson(it)?.channelName == canonical }
        if (existing.size != before) {
            prefs()?.edit()?.putStringSet(PREF_CHANNEL_MULTICAST, existing)?.apply()
        }
    }

    // The config a channel actually runs on: its stored override, else the
    // auto-derived default. Its cryptoPolicy is the ONLY per-channel crypto
    // posture; UI, interop prompt and the multicast leg all read it here.
    fun effectiveChannelMulticastConfig(channelName: String): ChannelMulticastConfig =
        channelMulticastConfigFor(channelName) ?: ChannelMulticastConfig.defaultFor(channelName)

    // Once-only (flag-guarded) storage rewrite to the mesh-policy invariant
    // (XV-native legs always REQUIRED, cleartext only on interop legs) plus
    // deletion of the retired `xv_crypto_policy_<channel>` prefs. Reads and
    // writes already normalize (channelMulticastConfigs /
    // persistChannelMulticastConfig), so this only makes disk match. The
    // report's unconvertible list is current on every call.
    fun migrateMeshCryptoPolicy(): LegacyCryptoPolicyMigration.Report {
        val p = prefs()
        // With no prefs there are no stored configs, so this is the empty report.
        val report = LegacyCryptoPolicyMigration.plan(rawChannelMulticastConfigs())
        return when {
            p == null -> report
            p.getBoolean(PREF_MESH_POLICY_MIGRATED, false) -> report.copy(normalized = emptyList())
            else -> {
                rewriteToMeshPolicy(p, report)
                report
            }
        }
    }

    private fun rewriteToMeshPolicy(
        p: SharedPreferences,
        report: LegacyCryptoPolicyMigration.Report,
    ) {
        report.normalized.forEach { persistChannelMulticastConfig(it) }
        val prefix = LegacyCryptoPolicyMigration.LEGACY_PREF_PREFIX
        val legacyKeys = p.all.keys.filter { it.startsWith(prefix) }
        p.edit().apply {
            legacyKeys.forEach { remove(it) }
            putBoolean(PREF_MESH_POLICY_MIGRATED, true)
            apply()
        }
    }

    // Sealed per-channel key vault. The bytes stored here are the output
    // of KeystoreSecretBox.seal(MeshKeyVault.serialize(...)) — i.e. GCM
    // ciphertext of the binary key blob, never the keys themselves. We
    // Base64 it only because SharedPreferences stores strings; the
    // confidentiality lives in the Keystore-held AES key, not here.
    // java.util.Base64 (API 26+, matches minSdk) keeps this unit-testable
    // off-device, unlike android.util.Base64's stubbed test double.
    fun persistSealedMeshKeyVault(sealed: ByteArray?) {
        prefs()?.edit()?.apply {
            if (sealed == null || sealed.isEmpty()) {
                remove(PREF_MESH_KEY_VAULT)
            } else {
                putString(PREF_MESH_KEY_VAULT, java.util.Base64.getEncoder().encodeToString(sealed))
            }
        }?.apply()
    }

    // Radio bridge (RF interface) configuration. Stored as individual keys, enums by wire
    // name so the on-disk values stay stable. The station ID is operator configuration
    // (call sign / unit ID) and lives only here.
    fun persistedRadioBridge(): RadioBridgeConfig {
        val p = prefs() ?: return RadioBridgeConfig()
        val service = RadioService.fromCode(p.getString(PREF_RB_SERVICE, null)) ?: RadioService.P97
        val cls = RadioClass.fromWire(p.getString(PREF_RB_CLASS, null))?.takeIf { it in service.classes }
            ?: service.defaultClass
        return RadioBridgeConfig(
            enabled = p.getBoolean(PREF_RB_ENABLED, false),
            netName = p.getString(PREF_RB_NET, "") ?: "",
            bridgeId = p.getString(PREF_RB_ID, null)?.takeIf { BridgeMeta.isValidId(it) } ?: "B1",
            service = service,
            radioClass = cls,
            stationId = p.getString(PREF_RB_STATION, "") ?: "",
            channelLabel = p.getString(PREF_RB_CHANNEL_LABEL, "") ?: "",
            tone = ToneSpec.parse(p.getString(PREF_RB_TONE, null)) ?: ToneSpec.None,
            txMode = TxMode.fromWire(p.getString(PREF_RB_TX, null)) ?: service.defaultTx,
            radioChannel = p.getString(PREF_RB_RADIO_CHANNEL, "") ?: "",
            iface = RadioInterfaceKind.fromWire(p.getString(PREF_RB_IFACE, null)) ?: RadioInterfaceKind.USB_CABLE,
            txTimeoutSec = RadioBridgeConfig.clampTimeout(p.getInt(PREF_RB_TIMEOUT, 60)),
            rxLevelPct = RadioBridgeConfig.clampLevel(p.getInt(PREF_RB_RX_LEVEL, RadioBridgeConfig.DEFAULT_RX_LEVEL_PCT)),
            txLevelPct = RadioBridgeConfig.clampLevel(p.getInt(PREF_RB_TX_LEVEL, TxConditioner.DEFAULT_LEVEL_PCT)),
            radioSlot = if (p.getInt(PREF_RB_SLOT, 2) == 1) 1 else 2,
            autoGain = p.getBoolean(PREF_RB_AGC, true),
            noiseReduction = p.getBoolean(PREF_RB_NR, true),
        )
    }

    /** What the radio channel displaced from a voice slot ("slot|name"); restored when the bridge goes off. */
    fun persistedRadioDisplaced(): RadioChannelPin.Displaced? {
        val raw = prefs()?.getString(PREF_RB_DISPLACED, null) ?: return null
        val i = raw.indexOf('|')
        val slot = raw.substring(0, i.coerceAtLeast(0)).toIntOrNull() ?: return null
        return RadioChannelPin.Displaced(slot, raw.substring(i + 1))
    }

    fun persistRadioDisplaced(d: RadioChannelPin.Displaced?) {
        val e = prefs()?.edit() ?: return
        if (d == null) e.remove(PREF_RB_DISPLACED) else e.putString(PREF_RB_DISPLACED, "${d.slot}|${d.name}")
        e.apply()
    }

    fun persistRadioBridge(cfg: RadioBridgeConfig) {
        prefs()?.edit()
            ?.putBoolean(PREF_RB_ENABLED, cfg.enabled)
            ?.putString(PREF_RB_ID, cfg.bridgeId)
            ?.putString(PREF_RB_NET, cfg.netName.trim())
            ?.putString(PREF_RB_SERVICE, cfg.service.code)
            ?.putString(PREF_RB_CLASS, cfg.radioClass.wire)
            ?.putString(PREF_RB_STATION, cfg.stationId.trim())
            ?.putString(PREF_RB_CHANNEL_LABEL, cfg.channelLabel.trim())
            ?.putString(PREF_RB_TONE, cfg.tone.wire)
            ?.putString(PREF_RB_TX, cfg.txMode.wire)
            ?.putString(PREF_RB_RADIO_CHANNEL, cfg.radioChannel.trim())
            ?.putString(PREF_RB_IFACE, cfg.iface.wire)
            ?.putInt(PREF_RB_TIMEOUT, cfg.txTimeoutSec)
            ?.putInt(PREF_RB_RX_LEVEL, cfg.rxLevelPct)
            ?.putInt(PREF_RB_TX_LEVEL, cfg.txLevelPct)
            ?.putInt(PREF_RB_SLOT, if (cfg.radioSlot == 1) 1 else 2)
            ?.putBoolean(PREF_RB_AGC, cfg.autoGain)
            ?.putBoolean(PREF_RB_NR, cfg.noiseReduction)
            ?.apply()
    }

    fun sealedMeshKeyVault(): ByteArray? {
        val enc = prefs()?.getString(PREF_MESH_KEY_VAULT, null)?.takeIf { it.isNotBlank() } ?: return null
        return try {
            java.util.Base64.getDecoder().decode(enc)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    companion object {
        // SharedPreferences file name. Lives under the plugin's own
        // Context so we don't pollute ATAK's prefs file.
        const val PREFS_NAME = "xv_settings"

        // Persistent keys.
        private const val PREF_AINA_MAC = "aina_mac"

        // Radio bridge. Do NOT change the string values: they are the on-disk keys.
        private const val PREF_RB_ENABLED = "radio_bridge_enabled"
        private const val PREF_RB_NET = "radio_bridge_net_name"
        private const val PREF_RB_ID = "radio_bridge_id"
        private const val PREF_RB_SERVICE = "radio_bridge_service"
        private const val PREF_RB_CLASS = "radio_bridge_class"
        private const val PREF_RB_STATION = "radio_bridge_station_id"
        private const val PREF_RB_CHANNEL_LABEL = "radio_bridge_channel_label"
        private const val PREF_RB_TONE = "radio_bridge_tone"
        private const val PREF_RB_TX = "radio_bridge_tx_mode"
        private const val PREF_RB_RADIO_CHANNEL = "radio_bridge_radio_channel"
        private const val PREF_RB_IFACE = "radio_bridge_iface"
        private const val PREF_RB_TIMEOUT = "radio_bridge_tx_timeout_sec"
        private const val PREF_RB_RX_LEVEL = "radio_bridge_rx_level_pct"
        private const val PREF_RB_TX_LEVEL = "radio_bridge_tx_level_pct"
        private const val PREF_RB_SLOT = "radio_bridge_slot"
        private const val PREF_RB_AGC = "radio_bridge_agc"
        private const val PREF_RB_NR = "radio_bridge_noise_reduction"
        private const val PREF_RB_DISPLACED = "radio_bridge_displaced"

        // v2 supersedes the dev-only v1 flag, which preserved explicit PREFERRED.
        private const val PREF_MESH_POLICY_MIGRATED = "xv_mesh_policy_enforced_v2"

        // External-button input pair — see persistedExternalButtonMac.
        //
        // On-disk key names retain the historical `_secondary` suffix
        // intentionally: this constant was renamed from
        // PREF_AINA_MAC_SECONDARY / PREF_AINA_KIND_SECONDARY as part
        // of the "Secondary → External button" concept rename, but the
        // stored String value is preserved so existing installs keep
        // auto-connecting the persisted MAC without a prefs migration.
        // Do NOT change the string values.
        private const val PREF_EXTERNAL_BUTTON_MAC = "aina_mac_secondary"
        private const val PREF_EXTERNAL_BUTTON_KIND = "aina_kind_secondary"

        // Operator turned the button slot off — see externalButtonOff.
        private const val PREF_EXTERNAL_BUTTON_OFF = "external_button_off"

        // Manually-added BLE PTT devices — see knownBlePttDevices.
        // Set<String> with "MAC|Name" entries.
        private const val PREF_BLE_PTT_KNOWN = "ble_ptt_known"

        // BT auto-connect on plugin load (default true). See
        // persistedAutoConnectBtEnabled.
        private const val PREF_AUTO_CONNECT_BT = "auto_connect_bt"

        // Per-MAC AINA protocol override; key suffix is the upper-cased
        // MAC. Value is "v1" / "v2" / "ble-hid" or absent for auto-detect.
        // See [persistedAinaProtocolOverride] for the rationale.
        private const val PREF_AINA_PROTOCOL_PREFIX = "aina_proto_override:"
        private const val PREF_LATCHED = "latched_mode"
        private const val PREF_PTT_TIMEOUT = "ptt_timeout_sec"
        private const val PREF_HOT_MIC = "hot_mic_mode"
        private const val PREF_TPT_TONE = "tpt_tone"
        private const val PREF_LATCHED_TIMEOUT = "latched_timeout_sec"
        private const val PREF_STATUS_TONES = "status_tones_enabled"

        // TAK server picker — empty/missing means auto-pick (first
        // connected, else first configured); else the explicit host
        // string the operator chose in Settings.
        private const val PREF_TAK_SERVER_HOST = "tak_server_host"

        // Last-joined primary channel. Used for auto-rejoin override
        // on reconnect.
        private const val PREF_PRIMARY_CHANNEL = "primary_channel"

        // Last channel-2 (secondary slot) pick. Restored on connect.
        private const val PREF_SECONDARY_CHANNEL = "secondary_channel"

        // Left-handed main-panel layout (PTT buttons on the left).
        private const val PREF_PTT_ON_LEFT = "ptt_on_left"
        private const val PREF_EMERGENCY_ALERT = "emergency_alert"

        // On-map PTT overlay (default on).
        private const val PREF_MAP_PTT = "map_ptt_enabled"
        private const val PREF_MAP_PTT_SIZE = "map_ptt_size"

        // Mesh-voice (multicast) master toggle + per-channel overrides.
        // See persistedMeshVoiceEnabled / channelMulticastConfigs.
        private const val PREF_MESH_VOICE_ENABLED = "mesh_voice_enabled"
        private const val PREF_KNOWN_CHANNELS = "known_channels"
        private const val PREF_CHANNEL_MULTICAST = "channel_multicast_configs"

        // Parallel "<host> <canonical>" directory tagging each known channel
        // with the server it was last seen on. See channelServer.
        private const val PREF_CHANNEL_SERVER = "channel_server_map"

        // Keystore-sealed per-channel key vault (Base64 of GCM
        // ciphertext). See persistSealedMeshKeyVault. Lives in the
        // plugin's own prefs file under ATAK's data dir, so ATAK
        // "Clear data" wipes it alongside the configs.
        private const val PREF_MESH_KEY_VAULT = "mesh_key_vault_sealed"

        // Mission auto-channels master toggle. See
        // persistedMissionChannelsEnabled.
        private const val PREF_MISSION_CHANNELS_ENABLED = "mission_channels_enabled"

        // PTT-timeout slider clamp. Bottom prevents an operator from
        // setting a timeout so short the warning chirp + cutoff tone
        // overlap; top is the longest single transmission anyone has
        // a real-world need for (FCC accidental-stuck-mic etiquette).
        const val PTT_TIMEOUT_MIN_SEC: Int = 20
        const val PTT_TIMEOUT_MAX_SEC: Int = 90
    }
}
