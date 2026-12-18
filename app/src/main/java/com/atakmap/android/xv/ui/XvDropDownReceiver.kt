package com.atakmap.android.xv.ui

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import com.atakmap.android.dropdown.DropDown.OnStateListener
import com.atakmap.android.dropdown.DropDownReceiver
import com.atakmap.android.maps.MapView
import com.atakmap.android.xv.R
import com.atakmap.android.xv.aina.AinaDeviceInfo
import com.atakmap.android.xv.audio.OutputRoute
import com.atakmap.android.xv.audio.TptTone
import com.atakmap.android.xv.radio.BridgeLink
import com.atakmap.android.xv.radio.RadioBridgeConfig
import com.atakmap.android.xv.radio.RadioBridgeStatus
import com.atakmap.android.xv.radio.RadioService
import com.atakmap.android.xv.radio.ToneSpec
import com.atakmap.android.xv.radio.TxConditioner
import com.atakmap.android.xv.radio.TxMode
import com.atakmap.android.xv.radio.usb.UsbAudioCable
import com.atakmap.android.xv.transport.MumbleTransport
import com.atakmap.android.xv.transport.SlotSharing
import com.atakmap.android.xv.transport.multicast.MulticastGroupDerivation
import com.atakmap.android.xv.transport.mumble.MumbleSession.ChannelInfo.Participation

// Main XV control panel. Inspired by FlexRadio + modern SDR UIs:
//   - Info-density without clutter on the front screen (server/channel,
//     audio route, TPT, current speaker).
//   - One big touch-target for HOLD-TO-TX.
//   - Low-noise typography (monospace for values, dim labels).
// Secondary screens (Settings) carry less-frequent controls.
class XvDropDownReceiver(
    mapView: MapView,
    private val pluginContext: Context,
    private val controller: Controller,
) : DropDownReceiver(mapView),
    OnStateListener {
    // Live reconnect-attempt state surfaced to the UI by
    // ReconnectingMumbleTransport. `attempt` counts attempts since the
    // last clean (re)connect — 1 on the first retry, growing as backoff
    // climbs. `nextDelayMs` is the scheduled wait before the next try.
    data class ReconnectInfo(
        val attempt: Int,
        val nextDelayMs: Long,
    )

    // Live mesh-voice state for the main panel status line.
    // [label] is the short human string (e.g. "MESH ACTIVE · BRIDGE");
    // [cleartext] drives the safety-critical unencrypted warning colour
    // so an operator can never transmit in the clear over the mesh
    // without an unmistakable on-screen cue.
    data class MeshStatus(
        val label: String,
        val cleartext: Boolean,
        // Active mesh leg's derived/pinned "group:port" (e.g.
        // "239.231.14.2:16842"), or null when no leg is live. Surfaced so
        // an operator can read/copy it to interoperate with OpenManet or
        // legacy-VX peers who can't run the XV derivation themselves.
        val groupEndpoint: String? = null,
        // A mesh leg is carrying voice right now (server down / failover).
        val active: Boolean = false,
        // Peers are encrypted and we hold no key: we can't hear them.
        val keyNeeded: Boolean = false,
    )

    interface Controller {
        fun isMumbleConnected(): Boolean

        // True while a private call is active (Telecom call in
        // ACTIVE/RINGING state for one of our XvConnections). Used by
        // the channel picker to lock channel-switching during calls so
        // the operator can't accidentally drop themselves out by
        // tapping a channel header.
        fun isInCall(): Boolean = false

        // Non-null only while the wrapper is between attempts. Lets
        // refreshMain colour the dot amber and label the channel
        // "reconnecting…" without the operator thinking the session
        // is gone for good.
        fun mumbleReconnectInfo(): ReconnectInfo?

        // Why the voice server last refused us for good (short wording),
        // or null. Cleared on the next successful connect.
        fun mumbleRefusedReason(): String? = null

        // Currently-joined channel, the destination of slot-0 (VS1) talk.
        fun currentChannelName(): String?

        // Configured secondary (VS2) channel name. Null = none configured.
        fun secondaryChannelName(): String?

        // Channel 2 sharing channel 1's audio (server link or same
        // channel): channel 2 is drawn dimmed and marked, and PTT2 talks on
        // channel 1.
        fun channel2Sharing(): com.atakmap.android.xv.transport.SlotSharing =
            com.atakmap.android.xv.transport.SlotSharing.NONE

        // True only when the server-side VoiceTarget for VS2 has been
        // registered AND its target channel ≠ the primary's channel.
        // The UI uses this to dim the VS2 PTT button until VS2 is live.
        fun secondaryRegistered(): Boolean

        // Channel 2 is carried by its mesh leg (server down, failover on).
        fun secondaryOnMesh(): Boolean = false

        // Live mesh group:port of [slot]'s channel, or null (no leg).
        fun meshEndpointForSlot(slot: Int): String? = null

        // True if the operator can transmit on the slot's currently-
        // joined channel. Driven by the suppress flag on our own
        // Mumble UserState (set by OTS direction enforcement when our
        // group's direction is OUT, or by Mumble admin mute). The UI
        // uses this to label the PTT card "(listen only)" and grey
        // the PTT button.
        fun canSpeakOnSlot(slot: Int): Boolean

        /** True while TX is active on the given slot — set on PTT-down
         *  (after PRIMING completes) and cleared on stop(). The UI uses
         *  this to switch the PTT button into the "transmitting" theme:
         *  red background + "● TRANSMITTING" label, so the operator
         *  gets unambiguous visual feedback that they're on the air. */
        fun isTransmittingOnSlot(slot: Int): Boolean = false

        // Channel directory from the server, sorted by participation
        // tier (PARTICIPATE → LISTEN → UNKNOWN → UNAUTHORIZED) then
        // name. Each entry carries the per-channel permission verdict
        // so the picker can colour-code and gate selection. Empty until
        // first ChannelStates arrive.
        fun availableChannels(): List<com.atakmap.android.xv.transport.mumble.MumbleSession.ChannelInfo>

        // Names of peers currently transmitting on the given slot
        // (0=VS1, 1=VS2). Empty list = nothing on the air right now.
        fun activeSpeakers(slot: Int): List<String>

        fun connectedTakHost(): String?

        // ---- Multi-TAK-server picker (Settings → Server) ----
        // Snapshot of every TAK server ATAK has enrolled, with state for
        // the picker UI. Re-queried on every picker open; the underlying
        // TAKServerListener exposes no observer API.
        fun availableTakHosts(): List<TakHostInfo> = emptyList()

        // Currently-saved preference. Null = "auto" (pick first connected,
        // else first configured). When set, [connectMumbleWithDefaults]
        // honors this exact host string; on a no-longer-enrolled host the
        // call silently falls back to auto without clearing the pref (the
        // operator may be mid-reconfig and we don't want to forget for
        // them).
        fun preferredTakHost(): String? = null

        // Persist a TAK host selection. Null = clear / revert to auto.
        // Should also trigger a Mumble reconnect when the picked host
        // differs from the currently-connected one — UI surfaces a toast
        // so the operator knows traffic is moving.
        fun setPreferredTakHost(host: String?) {}

        fun audioStateText(): String

        fun routeText(): String

        fun tptTone(): TptTone

        fun setTptTone(tone: TptTone)

        fun outputRoute(): OutputRoute

        fun setOutputRoute(route: OutputRoute)

        // Optional BT audio override. Lets the operator pick a
        // specific BT audio device (car BT, headphones) that wins
        // over the AINA's HFP audio path. Empty list means no BT
        // audio devices currently connected; null override means
        // "no override — follow PTT device + route preference."
        fun availableBtOutputs(): List<com.atakmap.android.xv.audio.AudioRouter.BtOutput>

        fun outputBtOverrideMac(): String?

        fun setOutputBtOverrideMac(mac: String?)

        // slot 0 = VS1 (primary, current channel), slot 1 = VS2 (secondary).
        // True when the press can key now; false = refused (the caller
        // flashes a deny state). The service plays its own deny tone.
        fun startTx(slot: Int): Boolean

        // Release must name the same slot the press used: the service's
        // PTT dispatcher keys held state by slot, so a slot-1 press
        // released as slot 0 would leave channel 2 transmitting.
        fun stopTx(slot: Int)

        fun playTptPreview()

        fun connectMumble()

        fun disconnectMumble()

        // Disconnect choices. Server only: end the server sessions; the
        // mesh keeps carrying channel 1 as backup (like losing a gateway
        // on a MANET radio). All voice off: server AND mesh stop until the
        // operator connects again.
        fun disconnectServerOnly() = disconnectMumble()

        fun disconnectAllVoice() = disconnectMumble()

        // The operator chose "All voice off" (mesh stopped too).
        fun allVoiceOff(): Boolean = false

        fun connectAina()

        fun disconnectAina()

        // Move our session into [name]. Updates VS1's destination.
        fun setPrimaryChannel(name: String)

        // Re-target VS2. Empty/blank clears. (Channel 1 has no clear —
        // it can never be blank.)
        fun setSecondaryChannel(name: String)

        // Exchange channel 1 and channel 2 on the live sessions. The
        // only way to "invert" the speaker-mic buttons: PTT1 is fixed
        // to channel 1, PTT2 to channel 2.
        fun swapChannels() {}

        // Null when swap can run now; otherwise a short operator-facing
        // reason (transmitting, in a direct call, no channel 2, …) for
        // greying out the control.
        fun swapUnavailableReason(): String? = "Not available"

        // Users per server channel id, for the channel list's meta line.
        fun channelUserCounts(): Map<Int, Int> = emptyMap()

        // Left-handed main panel: PTT buttons at the start of each row.
        fun pttOnLeft(): Boolean = false

        fun setPttOnLeft(onLeft: Boolean) {}

        // On-map PTT buttons (map HUD); on by default.
        fun mapPttEnabled(): Boolean = true

        fun setMapPttEnabled(enabled: Boolean) {}

        // Map PTT size: "SMALL" / "MEDIUM" / "LARGE".
        fun mapPttSize(): String = "MEDIUM"

        fun setMapPttSize(size: String) {}

        // ---- AINA speakermic picker (Settings → Preferences) ----
        // Bonded devices whose name looks like an AINA. Each entry's
        // generation is derived from BluetoothDevice.getType() so the UI
        // can label V1 vs V2 unambiguously.
        fun availableAinaDevices(): List<AinaDeviceInfo>

        // MAC of the AINA the user has explicitly chosen (or that the
        // saved selection points at). Null = none / disconnected.
        fun selectedAinaMac(): String?

        // True when [selectedAinaMac] is currently connected (BLE GATT
        // up for V2, SPP RFCOMM up for V1). Used by the UI to show a
        // status row under the spinner.
        fun ainaConnectionUp(): Boolean

        // Pick a device by MAC (null = disconnect). Persists across
        // launches; auto-connect on plugin load uses this MAC if set.
        fun setSelectedAina(mac: String?)

        // Change the button-input protocol on the CURRENTLY-selected
        // primary AINA. Nullable to represent "no buttons / on-screen
        // only" — the operator keeps the speakermic's audio path but
        // XV stops listening for button events on that device.
        //
        // Semantics:
        //  - Always persists (via the per-MAC protocol override) so a
        //    later disconnect / reconnect edge picks up the new value.
        //  - If the primary AINA is currently connected AND the new
        //    kind differs from the running reader, tears the current
        //    reader down and (for a real reader kind) spins up a new
        //    one under the new kind — so the operator doesn't have to
        //    disconnect + reconnect to make the change take effect.
        //  - Idempotent under rapid A → B → A toggles (same-kind
        //    writes short-circuit; "no reader → no reader" transitions
        //    don't churn).
        //
        // Intentionally does NOT touch the external-button reader
        // path — that's a separate reader lifecycle.
        fun setAinaButtonProtocol(kind: AinaDeviceInfo.ButtonProtocol?) {}

        // ---- External button (Settings → Preferences) ----
        // Optional BLE PTT puck (Pryme BT-PTT-Z, PTT-Z01, generic
        // BLE-HID) whose button keys slot 0 in parallel with the
        // primary speakermic. Button-only role. Motorcyclist use case:
        // helmet speakermic + handlebar puck both keying VS1 without
        // one cutting the other off. Independent of the primary so
        // either can be swapped without affecting the other.
        fun availableExternalButtonDevices(): List<AinaDeviceInfo> = emptyList()

        fun selectedExternalButtonMac(): String? = null

        // Bluetooth PTT input problem on a Devices card, or null.
        fun pttInputIssue(card: PttInputHealth.Card): PttInputHealth.Issue? = null

        // A device finished bonding (the operator re-paired it).
        fun onBluetoothBonded(mac: String) {}

        // A phone call (cellular / ringing) is up: channel RX is ignored.
        fun phoneCallActive(): Boolean = false

        // Speaker-mic emergency button: ATAK alert type name, or OFF.
        fun emergencyAlert(): String = com.atakmap.android.xv.emergency.EmergencyAlertSetting.DEFAULT

        fun setEmergencyAlert(choice: String) {}

        fun externalButtonConnectionUp(): Boolean = false

        fun setSelectedExternalButton(mac: String?) {}

        // The operator turned the Bluetooth button slot off ("Off").
        fun externalButtonOff(): Boolean = false

        // May the Settings picker assign a button to the empty slot by
        // itself? False while the slot is off or auto-connect is off.
        fun externalButtonAutoAssignAllowed(): Boolean = false

        // Assign a scan-discovered BLE PTT button to the primary or
        // external-button PTT slot. Both persist the MAC + kind="ble-hid"
        // and hand off to the existing service-side connect path
        // (IXvVoice.connectAina / connectExternalButton), which uses
        // PrymeBleReader on top of the HM-10 transparent-UART service.
        // The device does NOT need to be bonded — BluetoothAdapter's
        // getRemoteDevice(mac) constructs a BluetoothDevice from the
        // MAC alone and BluetoothGatt.connectGatt works over an
        // unbonded LE link. Returns null on success, or a short
        // operator-actionable error string on failure.
        // Add a scan-discovered BLE PTT button to the known-devices
        // library. Does NOT assign it to a slot — the operator picks
        // it from the primary or external-button picker afterwards,
        // subject to the existing "primary MAC != external-button MAC"
        // rule. Returns null on success or a short operator-actionable
        // error.
        fun addBlePttDevice(
            mac: String,
            name: String?,
        ): String? = "not implemented"

        // BLE PTT devices the operator has added via the scan-and-pick
        // dialog. Surfaced so the "Remove PTT button" dialog can list
        // them without exposing the raw SharedPreferences store. Empty
        // list when nothing has been added.
        fun knownBlePttDevices(): List<AinaDeviceInfo> = emptyList()

        // Clear a persisted BLE PTT device by MAC. Also clears it from
        // the primary / external-button slot if the operator had
        // assigned it there. Returns null on success or an
        // operator-actionable error string. No-op if the MAC isn't in
        // the known-devices store.
        fun removeBlePttDevice(mac: String): String? = "not implemented"

        // ---- BT auto-connect toggle ----
        // When ON (default), XV auto-connects the first compatible
        // bonded speakermic / BLE PTT button it finds on plugin load.
        // When OFF, the operator must pick from the AINA picker by
        // hand. Persists across launches.
        fun autoConnectBtEnabled(): Boolean = true

        fun setAutoConnectBtEnabled(enabled: Boolean) {}

        // ---- Samsung ruggedized-device Active Key ----
        // True only when the current device is a Samsung Tab Active5
        // / XCover6 Pro / XCover7 / Tab Active4 Pro / Tab Active3 that
        // carries the programmable Active Key. Consulted at Settings-
        // row inflation time — the row is hidden (`View.GONE`) on
        // every device where this returns false so operators on non-
        // Samsung hardware never see the toggle at all. Default false
        // so a lazy Controller impl on a non-Samsung dev host still
        // hides the row.
        fun samsungActiveKeySupported(): Boolean = false

        // True when Samsung's "Use Active button with app" setting is on
        // and points at XV — the state that makes the key reach XV while
        // ATAK is backgrounded or the screen is locked. Read-only from
        // the Controller's perspective: only the operator can change it,
        // in Samsung's own settings screen.
        fun samsungActiveKeyAssignedToXv(): Boolean = false

        // Launch Samsung's Active button settings screen so the operator
        // can assign the key to XV (or take it back).
        fun openSamsungActiveKeySettings() {}

        // ---- TX / RX preferences (Settings → TX/RX) ----
        // Latched (full-duplex) call mode. While on, channel stays
        // open in both directions. Off = standard half-duplex PTT.
        fun latchedMode(): Boolean

        fun setLatchedMode(enabled: Boolean)

        // Auto-release a stuck PTT after this many seconds. 0 disables.
        fun pttTimeoutSec(): Int

        fun setPttTimeoutSec(seconds: Int)

        // Auto-end a latched call after this many idle seconds. 0 disables.
        fun latchedTimeoutSec(): Int

        fun setLatchedTimeoutSec(seconds: Int)

        // Low latency mode (internally "hot mic"): keeps the Bluetooth
        // voice link open for LowLatencyMode.HOLD_MS after joining and
        // after each TX, so the next press skips the BT start-up. Not an
        // open mic. Costs media, audio quality and battery while open.
        fun hotMicMode(): Boolean

        fun setHotMicMode(enabled: Boolean)

        // A Bluetooth speaker-mic / headset is the voice route.
        fun bluetoothVoiceRoute(): Boolean = false

        // Mesh voice (multicast) master toggle. When ON, every joined
        // channel gets an auto-derived multicast failover leg; the mesh
        // manager re-reads the pref on its ~1 Hz tick, so flipping the
        // switch takes effect within a second — no reconnect.
        fun meshVoiceEnabled(): Boolean

        fun setMeshVoiceEnabled(enabled: Boolean)

        // Radio bridge (RF radio on a USB audio cable). Defaults keep
        // other Controller implementations source-compatible.
        fun radioBridgeConfig(): RadioBridgeConfig = RadioBridgeConfig()

        fun setRadioBridgeConfig(cfg: RadioBridgeConfig) {}

        fun radioBridgeLink(): BridgeLink = BridgeLink.OFF

        // Mission auto-channels: the operator's active ATAK Data Sync
        // mission drives the primary voice channel (name derived from
        // the mission, created server-side when allowed). Reconciled
        // on the same ~1 Hz tick as mesh voice.
        fun missionChannelsEnabled(): Boolean

        fun setMissionChannelsEnabled(enabled: Boolean)

        // True while the active ATAK mission is what put channel 1 where
        // it is (row 1 shows a mission marker).
        fun missionDrivesChannel1(): Boolean = false

        // Offline channel selection. When Mumble can't connect the
        // picker has no server directory to list, but mesh voice can
        // still run: candidates are the operator's last-joined channel
        // plus any channels heard in peer discovery beacons. Selecting
        // one binds the mesh leg (and persists it as the primary, so a
        // later Mumble reconnect lands on the same channel).
        fun meshChannelCandidates(): List<String> = emptyList()

        // Canonical name of the channel the mesh leg is currently
        fun meshActiveChannelCanonical(): String? = null

        fun serverForChannel(name: String): String? = null

        fun selectMeshChannel(name: String) {}

        // Forget a stored channel: removes its saved multicast override
        // (pin / interop / crypto) and its shareable key, so it stops
        // being offered and stops applying its override. The plain
        // name-derived default still works if rejoined later.
        fun forgetMeshChannel(name: String) {}

        // Forget every stored channel at once (the fast way to clear a
        // list cluttered with ad-hoc test channels): wipes the directory,
        // overrides, keys, and live legs. Server channels re-populate from
        // the next directory snapshot while connected; offline/ad-hoc ones
        // stay gone.
        fun forgetAllMeshChannels() {}

        // Panic wipe: zeroize every stored mesh channel key + config and
        // delete the Keystore key that seals them at rest, shredding the
        // on-disk vault without a full ATAK data clear. Destructive and
        // irreversible — the UI gates it behind a double slide-to-confirm.
        fun wipeMeshKeys() {}

        // Live mesh state for the main panel, or null when mesh voice
        // is dormant (off, or no leg up). Rendered as a status line so
        // the operator can see failover/bridge state at a glance — and,
        // critically, the [MeshStatus.cleartext] flag so an unencrypted
        // mesh transmission is never invisible.
        fun meshStatus(): MeshStatus? = null

        // Provisioning path 2 ("create a channel", zero config): generate
        // a named, auto-encrypted channel (endpoint derived from the
        // name — no IP/port to enter), persist + key + join it, and turn
        // mesh voice on. Returns the created channel name, or null on
        // failure. Also enables the mesh master toggle.
        fun provisionMeshChannel(): String? = null

        // True when this device holds the key for at least one channel
        // (provisioned or imported), so there is something shareable.
        fun canShareChannelPlan(): Boolean = false

        // Display names of every channel this device could share, in a
        // stable order — the choices offered by the selective-share
        // picker. Empty when there is nothing to share.
        fun shareableChannels(): List<String> = emptyList()

        // Teammates to offer in the share picker: uid (to address) → callsign
        // (to show). Empty when no XV peers are known (share to Everyone).
        fun shareTargets(): List<Pair<String, String>> = emptyList()

        // Broadcast a "join my channel(s)" CoT nudge to the chosen teammates
        // (empty targetUids = everyone). No passphrase, no string, no key on
        // the wire — the recipient derives the endpoint and auto-exchanges
        // the key. Returns false when it couldn't be dispatched (e.g. no
        // device UID / offline), so the UI can offer the offline QR instead.
        fun shareChannels(
            channelNames: List<String>,
            targetUids: List<String>,
        ): Boolean = false

        // True iff the offline carrier for [selected] must be passphrase-
        // locked (any selected channel resolves to a held key). Keyless /
        // config-only plans go in the clear, so the UI can skip the prompt.
        fun channelPlanNeedsPassphrase(selected: List<String>): Boolean = false

        // Build a comms-plan carrier string for the
        // chosen subset of channels (by display name), or null if the
        // selection is empty / unresolvable. The plan carries the
        // pre-shared keys only when a channel holds one; a config-only plan
        // is emitted clear. Pass a null passphrase to accept clear when
        // keyless. Used only by the offline / other-platform fallback.
        fun buildChannelPlanCarrier(
            passphrase: CharArray?,
            selected: List<String>,
        ): String? = null

        // Import a comms-plan carrier string (pasted, scanned, received).
        // Persists each channel's config, installs its key, joins the
        // first, and enables mesh voice. Returns a short human summary
        // on success; throws IllegalArgumentException with an operator-
        // readable message on any failure (unknown format, wrong
        // passphrase, unsupported schema).
        fun importChannelPlanCarrier(
            text: String,
            passphrase: CharArray?,
        ): String = throw UnsupportedOperationException()

        // Provisioning path 3 ("configure manually" / interop): save a
        // channel with an operator-chosen name and, optionally, a pinned
        // group/port + wire format + crypto policy for interop with an
        // external system (VX, an ATAK VX talkgroup). Leaving the
        // group/port blank keeps the automatic derivation. Returns null
        // on success (saved + keyed + joined), or an operator-readable
        // validation error.
        fun meshChannelConfig(name: String): com.atakmap.android.xv.transport.multicast.ChannelMulticastConfig?

        // The "group:port" a channel name resolves to (pinned override
        // else v1 derivation against the current server identity), or null
        // for a blank name. Lets the config dialog echo the automatic
        // endpoint operators otherwise never see, so it can be shared for
        // OpenManet / legacy-VX interop.
        fun previewEndpoint(channelName: String): String?

        fun saveChannelConfig(config: com.atakmap.android.xv.transport.multicast.ChannelMulticastConfig): String?

        // editing = true re-saves an existing channel: keeps its key, mode,
        // patch leg and primary selection; false provisions a new channel.
        // Either way the channel is XV-native and always encrypted.
        fun saveMeshChannel(
            name: String,
            group: String?,
            port: String?,
            editing: Boolean,
        ): String? = "not supported"

        fun applyPatchToCurrentChannel(group: String, port: String): String?

        fun meshActiveChannelPatchConfig(): Pair<String, String>?

        // ---- key rotation / revocation (#92 / #95) ----
        // Operator "rotate key now" remediation for a channel: a device
        // lost, a passphrase overheard → rotate and cert-less guests are
        // cut off at the next epoch. Returns true if a rotation was
        // issued (false on a cleartext / unknown / not-yet-keyed channel).
        fun rotateChannelKeyNow(name: String): Boolean = false

        // Revoke [uids] from a channel and rotate so they lose access.
        // When [hard], the previous-epoch grace is dropped immediately
        // (confirmed compromise; brief audio loss beats a live key).
        // Returns true if a rotation was issued.
        fun revokeChannelPeers(
            name: String,
            uids: Set<String>,
            hard: Boolean,
        ): Boolean = false

        // ---- H5: permission revocation surface ----
        // User-friendly names of permissions XV needs but doesn't
        // currently have. Empty when everything is granted. Used to
        // surface a toast banner when the dropdown opens so the
        // operator notices the revocation before they try to TX and
        // hit silent SecurityException failures.
        fun missingPermissionLabels(): List<String> = emptyList()

        // Launch the runtime-permission prompt for missing entries.
        fun requestMissingPermissions() {}

        // ---- Channel Members picker ----
        // Per-slot roster of everyone currently on the channel the slot
        // is joined to, enriched with XV presence + jump suggestions.
        // Map key is slot index (0=VS1, 1=VS2); slots that aren't
        // connected are omitted from the map (caller renders an empty
        // column for those). Used by the title-bar 🕒 picker (both
        // slots side-by-side) and the per-PTT 👥 button
        // ([channelMembersForSlot] returns just one slot's list).
        fun channelMembersBySlot(): Map<Int, SlotMembers> = emptyMap()

        // Single-slot variant for the per-PTT 👥 button. Returns the
        // same SlotMembers shape; null when the slot isn't connected.
        fun channelMembersForSlot(slot: Int): SlotMembers? = null

        // Pan + zoom the map to a peer's CoT marker. Operator action
        // from the channel members list — no-op + log if the marker
        // doesn't exist anymore (peer dropped offline, ATAK closed
        // their CoT layer between the picker open and the tap, etc).
        fun findOnMap(deviceUid: String) {}

        // Short human label for the active audio route — "AINA APTT",
        // "Speaker", "Earpiece", "Wired headset", "Auto". The dropdown
        // shows this in the main view so the operator can see at a
        // glance whether they're on AINA or built-in audio without
        // checking the headset LED.
        fun currentAudioRouteLabel(): String = "Auto"

        // In-app escape hatch for an active call. Fired from the
        // always-visible "End Call" bar in xv_main when isInCall()==true,
        // independent of the system CallStyle notification's Hang Up
        // action — so the operator is never stranded if the shade is
        // locked, the heads-up was dismissed, or the OEM dropped the
        // notification. Implementation should drive the same teardown
        // path the notification's Hang Up does (Telecom Connection
        // setDisconnected → externalTeardownListener cleanup).
        fun endCall() {}
    }

    /** One row in the TAK-server picker. `isPreferred` marks the row the
     *  operator explicitly chose (null pref → no row is preferred and the
     *  "(auto)" sentinel row is the active one). `connected` mirrors
     *  ATAK's live state so the picker can show ●/○ without re-querying. */
    data class TakHostInfo(
        val description: String,
        val host: String,
        val connected: Boolean,
        val isPreferred: Boolean,
    )

    enum class ConnectionSource {
        SERVER,
        LOCAL_MESH,
        BOTH
    }

    /** Display row for the Channel Members picker. One per Mumble user
     *  currently on the slot's joined channel. Non-XV peers (Mumla, VX
     *  clients without a `<__xv>` advertisement) have isXvPeer=false,
     *  deviceUid=null, availableJumpChannels=emptyList — the UI greys
     *  the row and disables tap-to-map / move-to-channel for those. */
    data class ChannelMember(
        val mumbleSessionId: Int?,
        val callsign: String,
        val slot: Int,
        val isXvPeer: Boolean,
        val deviceUid: String?,
        val talkingNow: Boolean,
        val availableJumpChannels: List<JumpChannel>,
        val connectionSource: ConnectionSource = ConnectionSource.SERVER,
    )

    /** A channel a peer is on AND that we have PARTICIPATE permission
     *  for. Long-press on a row offers "Channel 1 → [name]" /
     *  "Channel 2 → [name]" for each entry. The same list applies to both
     *  slots in the offered actions; gating is local-ACL only — we
     *  can't verify the REMOTE peer's permissions. */
    data class JumpChannel(
        val channelId: Int,
        val channelName: String,
        val description: String? = null,
    )

    /** Bundle returned by [Listener.channelMembersBySlot] /
     *  [Listener.channelMembersForSlot]. [channelName] is the slot's
     *  currently-joined channel; [members] are the people on it (may
     *  be empty if it's just us). */
    data class SlotMembers(
        val slot: Int,
        val channelName: String,
        val members: List<ChannelMember>,
    )

    @Volatile
    private var mainView: View? = null

    // Open channel-picker tracking (#10): which slot's picker is on screen
    // (null = none) and a signature of the channel set it was built from,
    // so the refresh loop can re-populate it when Mumble drops/reconnects
    // mid-picker instead of leaving a stale list the operator taps into.
    private var openPickerSlot: Int? = null
    private var openPickerSignature: Int = 0

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Force an immediate refreshMain() pass on the UI thread. Called by
     * the plugin when something fast-moving changes that shouldn't wait
     * for the next 2s poll tick — currently the TX-state edge (PTT-down
     * → "● TRANSMITTING" / PTT-up → "HOLD TO TX") because anything
     * slower than ~50ms there feels sluggish to the operator. Safe to
     * spam: the actual refreshMain work coalesces at the View level
     * (TextView.setText / setBackgroundResource short-circuit when the
     * value is unchanged).
     */
    // On-map PTT buttons (approved map-HUD mockup). Shown while this panel
    // is collapsed, hidden while it's open; uses the same fixed PTT1/PTT2
    // mapping as the panel and the speaker-mic.
    private var mapHud: XvMapHud? = null

    // Which XV pane ATAK is showing. The map PTT buttons give way only to
    // the main panel (it has its own PTT); Settings, the channel list and
    // the members view keep them so the operator can still key up while
    // tweaking. A pane that is hidden (swiped away) but not closed is not
    // on screen: it must not hide the buttons, and must not be resized
    // (a resize makes ATAK show it again — pressing a map PTT refreshed
    // the main panel, re-fitted it, and popped it back up over the map,
    // which then hid the button being held).
    private var paneVisible = false
    private var mainPaneShowing = false

    private fun syncMapHud() {
        mapHud?.setPanelOpen(paneVisible && mainPaneShowing)
    }

    // An XV pane is open and on screen (not closed, not swiped away).
    private fun paneOnScreen(): Boolean = paneVisible && !isClosed()

    // [v] is the pane being tracked as [current] and is still attached.
    private fun isShownPane(
        v: View,
        current: View?,
    ): Boolean = current === v && v.isAttachedToWindow

    // The main panel [v] is the pane on screen right now.
    private fun mainPaneOnScreen(v: View): Boolean = mainPaneShowing && paneOnScreen() && isShownPane(v, mainView)

    // Settings / channel list / members: keep the map PTT buttons.
    private fun showSecondaryDropDown(v: View) {
        mainPaneShowing = false
        paneVisible = true
        syncMapHud()
        showDropDown(v, FIVE_TWELFTHS_WIDTH, FULL_HEIGHT, FULL_WIDTH, HALF_HEIGHT, this)
    }

    /** ATAK paused / stopped: release any held map PTT. */
    fun onHostPaused() {
        mapHud?.releaseForLifecycle("host paused")
    }

    fun attachMapHud() {
        if (mapHud != null) return
        mapHud =
            XvMapHud(
                mapView = mapView,
                pluginContext = pluginContext,
                pttDown = { slot -> controller.startTx(slot) },
                pttUp = { slot -> controller.stopTx(slot) },
                state = { mapHudSnapshot() },
            ).also { it.attach() }
    }

    private fun mapHudSnapshot(): XvMapHud.Snapshot {
        val ch2 = controller.secondaryChannelName()?.takeIf { it.isNotBlank() }
        val linked = controller.isMumbleConnected() || controller.meshStatus()?.active == true
        return XvMapHud.Snapshot(
            enabled = controller.mapPttEnabled(),
            leftHanded = controller.pttOnLeft(),
            size = MapHudPolicy.Size.parse(controller.mapPttSize()),
            slot1 =
            hudSlot(
                0,
                controller.currentChannelName(),
                SlotRowPolicy.channel1Live(controller.currentChannelName(), linked, false),
                onMesh = !controller.isMumbleConnected() && controller.meshStatus()?.active == true,
            ),
            slot2 =
            ch2?.let {
                val onMesh = !controller.secondaryRegistered() && controller.secondaryOnMesh()
                // Sharing channel 1: PTT2 keys channel 1, so the hex stays
                // pressable whenever channel 1 is live, drawn dim as LINKED.
                val shared = controller.channel2Sharing() != SlotSharing.NONE
                val ch1Live = SlotRowPolicy.channel1Live(controller.currentChannelName(), linked, false)
                hudSlot(
                    1,
                    it,
                    controller.secondaryRegistered() || onMesh || (shared && ch1Live),
                    onMesh = onMesh,
                    sharesChannel1 = shared,
                )
            },
            notice = ptt1Hint(0) ?: hudNotice(linked),
        )
    }

    private fun hudSlot(
        slot: Int,
        channel: String?,
        live: Boolean,
        onMesh: Boolean = false,
        sharesChannel1: Boolean = false,
    ) = MapHudPolicy.SlotState(
        slot = slot,
        channel = channel?.let { MumbleTransport.lobbyLabel(it) },
        live = live,
        listenOnly = live && !controller.canSpeakOnSlot(slot),
        transmitting = live && controller.isTransmittingOnSlot(slot),
        talkers = if (live && !sharesChannel1) controller.activeSpeakers(slot) else emptyList(),
        onMesh = live && onMesh,
        sharesChannel1 = sharesChannel1,
    )

    fun refreshNow() {
        mapHud?.refreshNow()
        mainHandler.post {
            refreshMain()
            // A swap landing / channel-2 change must reach an open channel
            // list now, not on the next 2 s tick.
            channelListNeedingRepaint()?.let { populateChannelList(it) }
        }
    }

    // The Settings → Devices panel root, tracked while it's attached so
    // the plugin can ask us to repopulate the device pickers when a
    // speakermic connection settles. Set/cleared in wireBtOffBanner's
    // attach/detach listener.
    private var settingsPanelView: View? = null

    // Tracks the MAC we last auto-surfaced the OS-bonded-button fix dialog
    // for, so a rebuild storm (bond-change → repopulate) doesn't re-pop
    // the dialog on every refresh. Reset to null when the assigned button
    // is no longer OS-bonded, or when the Settings panel detaches, so a
    // fresh open (or a re-bond) prompts again.
    private var lastAutoPromptedBondedButtonMac: String? = null

    private val settingsPickerConnectivityRefresh =
        Runnable {
            val panel = settingsPanelView ?: return@Runnable
            renderInputHealthChips(panel)
            renderLowLatencyVisibility(panel)
            try {
                wireAinaPicker(panel)
            } catch (t: Throwable) {
                android.util.Log.w("XvSettings", "connectivity picker refresh (aina) threw", t)
            }
            try {
                wireExternalButtonPicker(panel)
            } catch (t: Throwable) {
                android.util.Log.w("XvSettings", "connectivity picker refresh (ext) threw", t)
            }
        }

    // Called by the plugin when the AINA speakermic connection state
    // settles. The device pickers are snapshot-in-time — availability +
    // status are baked in at wire time — and the only other refresh
    // triggers are BT adapter on/off + bond changes, both of which fire
    // BEFORE a post-power-cycle reconnect completes and thus freeze the
    // picker on a stale "disconnected / unavailable" snapshot. Debounced
    // so the connect/disconnect churn of a BT power-cycle coalesces into
    // a single rebuild reflecting the settled state. No-op when Settings
    // isn't open (settingsPanelView is null).
    fun onDeviceConnectivityChanged() {
        mainHandler.removeCallbacks(settingsPickerConnectivityRefresh)
        mainHandler.postDelayed(settingsPickerConnectivityRefresh, CONNECTIVITY_REFRESH_DEBOUNCE_MS)
    }

    private val refreshTask =
        object : Runnable {
            override fun run() {
                refreshMain()
                // Keep an open channel picker current: if the channel set
                // changed since it was built (Mumble dropped or reconnected
                // mid-picker — common on a failover product), rebuild it so
                // the operator isn't tapping a stale list. Cheap: only fires
                // when the signature actually flips.
                // In-call guard: showChannelList refuses to open during a
                // call (toast + return), so a rebuild attempt would toast
                // every tick for the whole call. Defer; the rebuild fires on
                // the first tick after the call ends.
                channelListNeedingRepaint()?.let { populateChannelList(it) }
                mainHandler.postDelayed(this, REFRESH_MS)
            }
        }

    // The open channel list's root when it is stale and safe to repaint
    // (list open, not in a call, rendered inputs changed); else null.
    private fun channelListNeedingRepaint(): View? {
        val root = channelListRoot ?: return null
        val open = openPickerSlot != null && !controller.isInCall()
        return root.takeIf { open && channelPickerSignature() != openPickerSignature }
    }

    // Signature of everything the channel picker renders, so a change
    // (server channels appearing/disappearing on drop/reconnect, or an
    // offline/mesh channel added) is detectable without diffing views.
    private fun channelPickerSignature(): Int {
        var h = controller.availableChannels().joinToString(" ") { it.name }.hashCode()
        h = 31 * h + (controller.connectedTakHost()?.hashCode() ?: 0)
        h = 31 * h + controller.meshChannelCandidates().hashCode()
        // Slot assignment + per-channel occupancy, so a swap landing or a
        // join/leave repaints the open list.
        h = 31 * h + (controller.currentChannelName()?.hashCode() ?: 0)
        h = 31 * h + (controller.secondaryChannelName()?.hashCode() ?: 0)
        h = 31 * h + controller.channelUserCounts().hashCode()
        h = 31 * h + (controller.swapUnavailableReason()?.hashCode() ?: 0)
        h = 31 * h + controller.availableChannels().joinToString { "${it.participation}" }.hashCode()
        // Talkers, so "<peer> talking" on a row appears and clears live.
        h = 31 * h + controller.activeSpeakers(0).hashCode()
        h = 31 * h + controller.activeSpeakers(1).hashCode()
        h = 31 * h + controller.isMumbleConnected().hashCode()
        return h
    }

    fun show() {
        mainPaneShowing = true
        paneVisible = true
        syncMapHud()
        mainHandler.post {
            val v = inflateMain()
            showMainDropDown(v)
            startRefreshLoop()
            warnIfPermissionsRevoked()
        }
    }

    private fun warnIfPermissionsRevoked() {
        val missing = controller.missingPermissionLabels()
        if (missing.isEmpty()) return
        val pretty = missing.joinToString(", ")
        android.widget.Toast
            .makeText(
                pluginContext,
                "XV permissions revoked: $pretty — opening grant prompt",
                android.widget.Toast.LENGTH_LONG,
            ).show()
        controller.requestMissingPermissions()
    }

    override fun disposeImpl() {
        mapHud?.detach()
        mapHud = null
        stopRefreshLoop()
        mainView = null
        openPickerSlot = null
        channelListRoot = null
    }

    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        // Tool drawer dispatch — we receive SHOW_XV via AtakBroadcast.
        show()
    }

    // DropDown.OnStateListener callbacks XV doesn't act on: XV has no map
    // selection, and pane sizing is chosen at show time.
    override fun onDropDownSelectionRemoved() = Unit

    override fun onDropDownClose() {
        // The old pane's PTT buttons are gone either way.
        releaseAnyOnScreenPtt("panel closed")
        // XV moving between its own panes (panel → channel list, list →
        // Settings) also closes the pane being replaced, AFTER the new
        // one recorded its state. Clearing then nulled channelListRoot
        // and stopped the refresh loop, so the open list never repainted
        // (channel 2 add/remove looked like it didn't take). Decide once
        // the transition settles: only a real close clears.
        mainHandler.post {
            if (isClosed()) {
                paneVisible = false
                mainPaneShowing = false
                syncMapHud()
                stopRefreshLoop()
                // Don't keep (or later repaint) a detached channel list,
                // and don't carry an old search into the next visit.
                openPickerSlot = null
                channelListRoot = null
                channelListQuery = ""
            } else {
                // Moved to another XV pane; its show already set the flags.
                syncMapHud()
                startRefreshLoop()
            }
        }
    }

    override fun onDropDownSizeChanged(
        p0: Double,
        p1: Double,
    ) = Unit

    override fun onDropDownVisible(visible: Boolean) {
        // The main panel on screen hides the map PTT buttons (and releases
        // a held one); other XV panes keep them.
        paneVisible = visible
        syncMapHud()
        if (!visible) releaseAnyOnScreenPtt("panel hidden")
        if (visible) startRefreshLoop() else stopRefreshLoop()
    }

    private fun startRefreshLoop() {
        mainHandler.removeCallbacks(refreshTask)
        mainHandler.post(refreshTask)
    }

    private fun stopRefreshLoop() {
        mainHandler.removeCallbacks(refreshTask)
    }

    private fun inflateMain(): View {
        // Any path that builds the main view means no picker is on screen.
        openPickerSlot = null
        channelListRoot = null
        val inflater = LayoutInflater.from(pluginContext)
        val v = inflater.inflate(R.layout.xv_main, null)
        // ◀ from any screen comes back to where the operator left off.
        (v as? android.widget.ScrollView)?.setOnScrollChangeListener { _, _, y, _, _ -> mainScrollY = y }
        v.findViewById<View>(R.id.xv_btn_settings).setOnClickListener { showSettings() }
        // The small "👥 N" count on each row opens that channel's member
        // list (tap a member → map, long-press → move a slot to their
        // channel). There is deliberately no separate Members button.
        v.findViewById<View>(R.id.xv_members_1).setOnClickListener { showSlotMembersPicker(0) }
        v.findViewById<View>(R.id.xv_members_2).setOnClickListener { showSlotMembersPicker(1) }
        v.findViewById<Button>(R.id.xv_btn_end_call).setOnClickListener {
            controller.endCall()
            // Push an immediate refresh so the bar hides without
            // waiting for the 2s poll tick — Telecom teardown is async
            // but the user expects the affordance to disappear right
            // after their tap, otherwise the next tap fires another
            // teardown on a call that's already ending.
            refreshNow()
        }
        // On-screen PTT: button 1 is fixed to channel 1 (slot 0), button 2
        // to channel 2 (slot 1) — the same fixed mapping as the speaker-mic.
        for ((id, slot) in listOf(R.id.xv_btn_ptt to 0, R.id.xv_btn_ptt2 to 1)) {
            val btn = v.findViewById<Button>(id)
            btn.setOnTouchListener(pttListener(slot = slot, label = "PTT${slot + 1}"))
            excludeFromSystemGestures(btn)
            btn.addOnAttachStateChangeListener(
                object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(view: View) = Unit

                    override fun onViewDetachedFromWindow(view: View) {
                        releaseOnScreenPtt(slot, "PTT${slot + 1} detached")
                    }
                },
            )
        }
        // Tapping a row's name (or the add-channel-2 pill) opens the
        // unified channel list, where both slots and Swap live.
        v.findViewById<View>(R.id.xv_ptt_header_1).setOnClickListener { showChannelList() }
        v.findViewById<View>(R.id.xv_ptt_header_2).setOnClickListener { showChannelList() }
        v.findViewById<View>(R.id.xv_btn_add_vs2).setOnClickListener { showChannelList() }
        // Left-handed: move each PTT to the start of its row (display
        // only — PTT1 still keys channel 1, PTT2 channel 2).
        if (controller.pttOnLeft()) {
            for ((card, ptt) in listOf(R.id.xv_ptt_card_1 to R.id.xv_btn_ptt, R.id.xv_ptt_card_2 to R.id.xv_btn_ptt2)) {
                val row = v.findViewById<android.widget.LinearLayout>(card)
                val btn = v.findViewById<View>(ptt)
                row.removeView(btn)
                row.addView(btn, 0)
                (btn.layoutParams as android.widget.LinearLayout.LayoutParams).apply {
                    marginStart = 0
                    marginEnd = (8 * pluginContext.resources.displayMetrics.density).toInt()
                }
            }
        }
        // Long names shrink to fit instead of marquee-scrolling (marquee
        // was jittery and hid the tail of long names).
        val unitSp = android.util.TypedValue.COMPLEX_UNIT_SP
        for (id in intArrayOf(R.id.xv_ptt_channel_1, R.id.xv_ptt_channel_2)) {
            v.findViewById<TextView>(id).setAutoSizeTextTypeUniformWithConfiguration(12, 16, 1, unitSp)
        }
        mainView = v
        refreshMain()
        return v
    }

    // On-screen PTT state: one held button at a time (OnScreenPttGate).
    private val onScreenPtt = OnScreenPttGate()
    private var heldPttButton: View? = null

    // PTT touch handler factory. Slot is fixed at the time the listener
    // is wired (one per button), so a stray slot-1 press while VS2 is
    // unregistered still calls startTx(1) — the transport falls back to
    // primary, which is the desired graceful behavior.
    //
    // Anti-stuck: the other button is ignored while one is held; release
    // is matched to the pressing slot; sliding off past touch slop, CANCEL,
    // panel hide/close, view detach, and disabling a held button all
    // release. performClick only on a real UP.
    private fun pttListener(
        slot: Int,
        label: String,
    ): View.OnTouchListener =
        View.OnTouchListener { btn, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> pttDown(btn, slot, label)
                MotionEvent.ACTION_MOVE -> {
                    val slop = android.view.ViewConfiguration.get(btn.context).scaledTouchSlop.toFloat()
                    if (OnScreenPttGate.slidOff(ev.x, ev.y, btn.width, btn.height, slop)) {
                        releaseOnScreenPtt(slot, "$label slide-off")
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (releaseOnScreenPtt(slot, "$label UP")) btn.performClick()
                }
                MotionEvent.ACTION_CANCEL -> releaseOnScreenPtt(slot, "$label CANCEL")
            }
            true
        }

    private fun pttDown(
        btn: View,
        slot: Int,
        label: String,
    ) {
        if (!onScreenPtt.down(slot)) {
            android.util.Log.i("XV_PTT", ">>> ON-SCREEN $label (slot=$slot) ignored — another PTT is held <<<")
            return
        }
        android.util.Log.i("XV_PTT", ">>> ON-SCREEN $label (slot=$slot) DOWN <<<")
        // Keep the gesture: a parent (or ATAK's pane) must not steal the
        // touch stream mid-transmission.
        btn.parent?.requestDisallowInterceptTouchEvent(true)
        heldPttButton = btn
        // Flip the pressed state by hand so the red selector shows now,
        // not after mic priming / TPT / Telecom serialize (~700 ms).
        btn.isPressed = true
        if (!controller.startTx(slot)) flashDeny(btn as Button, slot)
    }

    // Brief "DENIED" on a refused press (listen-only, channel 2 not live,
    // swap in flight). The service plays the deny tone; this is the
    // visual half. The next refresh restores the normal label.
    private fun flashDeny(
        btn: Button,
        slot: Int,
    ) {
        btn.text = "DENIED"
        btn.setBackgroundResource(R.drawable.xv_ptt_bg_deny)
        btn.contentDescription = "Push to talk on channel ${slot + 1}: refused"
        mainHandler.postDelayed({ refreshNow() }, DENY_FLASH_MS)
    }

    // Release the on-screen PTT if [slot] is the held one. True if released.
    private fun releaseOnScreenPtt(
        slot: Int,
        why: String,
    ): Boolean {
        val released = onScreenPtt.release(slot) ?: return false
        endOnScreenTx(released, why)
        return true
    }

    // Release whatever on-screen PTT is held (panel hidden/closed/detached).
    private fun releaseAnyOnScreenPtt(why: String) {
        onScreenPtt.releaseAny()?.let { endOnScreenTx(it, why) }
    }

    private fun endOnScreenTx(
        slot: Int,
        why: String,
    ) {
        android.util.Log.i("XV_PTT", ">>> ON-SCREEN PTT${slot + 1} (slot=$slot) UP ($why) <<<")
        heldPttButton?.isPressed = false
        heldPttButton = null
        // Release exactly the slot that was pressed: the service's
        // PttDispatcher keys held state by slot (#145).
        controller.stopTx(slot)
    }

    // Edge-docked PTT buttons sit inside Android 10+'s back-gesture zone;
    // exclude them so a thumb drifting inward doesn't fire system Back.
    private fun excludeFromSystemGestures(btn: View) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return
        btn.addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ ->
            v.systemGestureExclusionRects = listOf(android.graphics.Rect(0, 0, r - l, b - t))
        }
    }

    // Radio-bridge line: hidden unless the bridge is enabled here. Severity
    // maps to the brand semantics (OK green, active honey, warn red).
    private fun renderRadioStatus(v: View) {
        val tv = v.findViewById<TextView>(R.id.xv_radio_status) ?: return
        val st = RadioBridgeStatus.compute(controller.radioBridgeConfig(), controller.radioBridgeLink(), usbAudioRoutingDisabled())
        if (!st.visible) {
            tv.visibility = View.GONE
            return
        }
        val color =
            when (st.severity) {
                RadioBridgeStatus.Severity.OK -> R.color.xv_ok
                RadioBridgeStatus.Severity.ACTIVE -> R.color.xv_accent
                RadioBridgeStatus.Severity.WARN -> R.color.xv_warn
                RadioBridgeStatus.Severity.NEUTRAL -> R.color.xv_text_dim
            }
        tv.visibility = View.VISIBLE
        tv.text = st.chip + "\n" + (st.warning ?: st.detail)
        tv.setTextColor(pluginContext.resources.getColor(color, null))
    }

    private fun refreshMain() {
        val v = mainView ?: return
        // In-call escape bar — surfaces above everything else when a
        // private call is up so the operator always has a visible exit
        // path even if the system CallStyle notification didn't render.
        renderCallBar(v)
        val connected = controller.isMumbleConnected()
        val reconnect = if (connected) null else controller.mumbleReconnectInfo()
        val dot = v.findViewById<View>(R.id.xv_status_dot)
        // System / network state is Bluebonnet: solid when live, half
        // strength while ReconnectingMumbleTransport retries, dim when down.
        val netColor = if (connected || reconnect != null) R.color.xv_net else R.color.xv_text_dim
        dot.background?.colorFilter =
            PorterDuffColorFilter(
                pluginContext.resources.getColor(netColor, null),
                PorterDuff.Mode.SRC_IN,
            )
        dot.alpha = if (reconnect != null) 0.5f else 1.0f
        v.findViewById<TextView>(R.id.xv_server_label).setTextColor(pluginContext.resources.getColor(netColor, null))
        v.findViewById<TextView>(R.id.xv_audio_route).setTextColor(pluginContext.resources.getColor(netColor, null))
        renderServerLabel(v.findViewById(R.id.xv_server_label), connected, reconnect)

        // Audio route indicator (right side of the connection line).
        // Themed leading icon + label so it reads at a glance: mic for
        // external mic-bearing devices (BT/wired/USB headsets), speaker
        // for built-in speaker, handset for earpiece.
        val routeLabel = controller.currentAudioRouteLabel()
        val routeIcon =
            when (routeLabel) {
                "Speaker", "Auto" -> R.drawable.ic_xv_audio_speaker
                "Earpiece" -> R.drawable.ic_xv_audio_earpiece
                else -> R.drawable.ic_xv_audio_mic
            }
        v.findViewById<TextView>(R.id.xv_audio_route).let {
            it.text = routeLabel
            XvGlyphs.setLeadingIcon(it, routeIcon, dpSize = 14)
        }

        // Mesh-voice status line. Hidden entirely in the common
        // (mesh-off / no leg) case so it adds no clutter; when a leg is
        // live it shows failover/bridge state, and renders a red
        // "· CLEAR" when any leg is unencrypted so the operator can
        // never transmit in the clear over the mesh unaware. This is the
        // one on-screen signal that voice is still flowing when the
        // connection line above reads "no TAK server".
        val meshStatusView = v.findViewById<TextView>(R.id.xv_mesh_status)
        val mesh = controller.meshStatus()
        if (mesh == null) {
            meshStatusView.visibility = View.GONE
        } else {
            meshStatusView.visibility = View.VISIBLE
            val meshColor = meshStatusColor(mesh)
            meshStatusView.text = mesh.label
            XvGlyphs.setLeadingIcon(
                meshStatusView,
                R.drawable.ic_xv_mesh,
                dpSize = 14,
                tintColorRes = meshColor,
            )
            meshStatusView.setTextColor(
                pluginContext.resources.getColor(meshColor, null),
            )
            meshStatusView.setTypeface(null, if (mesh.cleartext) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            meshStatusView.setOnLongClickListener(null)
        }

        renderRadioStatus(v)

        // Channel rows. One row per slot: hex badge · name + who's
        // talking · PTT. Slot 0 always renders (channel 1 is never
        // blank); slot 1 renders only when channel 2 is on, otherwise
        // the "+ Add channel 2" pill takes its place.
        val primary = controller.currentChannelName()
        // A remembered channel name isn't a live link: channel 1 is live
        // only with the server up or a mesh leg carrying voice.
        val meshCarrying = controller.meshStatus()?.active == true
        renderSlotRow(
            v,
            slot = 0,
            channel = primary,
            live = SlotRowPolicy.channel1Live(primary, connected, meshCarrying),
            connected = connected,
        )
        val secondaryName = controller.secondaryChannelName()
        val vs2Card = v.findViewById<View>(R.id.xv_ptt_card_2)
        val addVs2Btn = v.findViewById<View>(R.id.xv_btn_add_vs2)
        if (secondaryName.isNullOrBlank()) {
            vs2Card.visibility = View.GONE
            addVs2Btn.visibility = View.VISIBLE
        } else {
            vs2Card.visibility = View.VISIBLE
            addVs2Btn.visibility = View.GONE
            // Sharing channel 1 (server link / same channel): PTT2 talks on
            // channel 1, so it's usable whenever channel 1 is, even with no
            // channel 2 session of its own.
            val share = controller.channel2Sharing()
            val ch1Live = SlotRowPolicy.channel1Live(primary, connected, meshCarrying)
            val ownLive = controller.secondaryRegistered() || controller.secondaryOnMesh()
            renderSlotRow(
                v,
                slot = 1,
                channel = secondaryName,
                live = ownLive || (share != SlotSharing.NONE && ch1Live),
                connected = connected,
                share = share,
            )
        }
        fitMainToContent(v)
    }

    // Portrait main pane height last asked of ATAK (fraction of the screen).
    private var mainPaneFraction = 0.0

    // Keep the portrait main pane fitted to its content: ATAK keeps the
    // previous pane's size when Settings or the channel list return here,
    // and rows come and go (call bar, channel 2, the mesh line). Only
    // while the main panel is the pane on screen.
    private fun fitMainToContent(v: View) {
        if (!isPortrait() || !mainPaneOnScreen(v)) return
        val fraction = mainPanelPortraitHeight(v)
        if (kotlin.math.abs(fraction - mainPaneFraction) < MAIN_PANEL_RESIZE_STEP) return
        mainPaneFraction = fraction
        callResize(FULL_WIDTH, fraction)
    }

    // Map HUD notice with nobody talking: the server's refusal (shared by
    // both channels) wins over the generic offline cue.
    private fun hudNotice(linked: Boolean): String? {
        val refused = controller.mumbleRefusedReason()
        return when {
            refused != null && !controller.isMumbleConnected() -> "Voice: $refused"
            linked -> null
            else -> "Voice offline"
        }
    }

    // Status line text + tap action. Connected / reconnecting: the host or
    // the retry countdown, no tap. Refused: the reason, tap opens Server.
    // Voice off: an explicit "tap to connect" so a disconnected panel never
    // reads as merely quiet.
    private fun renderServerLabel(
        label: TextView,
        connected: Boolean,
        reconnect: ReconnectInfo?,
    ) {
        val host = controller.connectedTakHost()
        val refused = if (connected) null else controller.mumbleRefusedReason()
        val state =
            when {
                connected -> ServerLine.CONNECTED
                reconnect != null -> ServerLine.RECONNECTING
                refused != null -> ServerLine.REFUSED
                host == null -> ServerLine.NO_TAK_SERVER
                else -> ServerLine.VOICE_OFF
            }
        label.text =
            when (state) {
                ServerLine.CONNECTED -> host ?: "connected"
                ServerLine.RECONNECTING -> {
                    val r = reconnect!!
                    "reconnecting in ${(r.nextDelayMs + 999L) / 1000L}s (#${r.attempt})"
                }
                ServerLine.REFUSED -> "refused: $refused · tap to fix"
                ServerLine.NO_TAK_SERVER -> "no TAK server · tap to set up"
                ServerLine.VOICE_OFF ->
                    if (controller.allVoiceOff()) "All voice off — tap to connect" else "Server off — tap to connect"
            }
        if (state == ServerLine.REFUSED) {
            label.setTextColor(pluginContext.resources.getColor(R.color.xv_err, null))
        }
        // Red text is bold (Texas Red is ~3:1 on Hive Black).
        label.setTypeface(
            android.graphics.Typeface.MONOSPACE,
            if (state ==
                ServerLine.REFUSED
            ) {
                android.graphics.Typeface.BOLD
            } else {
                android.graphics.Typeface.NORMAL
            }
        )
        when (state) {
            ServerLine.REFUSED, ServerLine.NO_TAK_SERVER ->
                label.setOnClickListener { showSettings(SETTINGS_TAB_SERVER) }
            ServerLine.VOICE_OFF -> label.setOnClickListener { controller.connectMumble() }
            else -> {
                label.setOnClickListener(null)
                label.isClickable = false
            }
        }
    }

    // One bar for both kinds of call. An XV direct call gets End Call;
    // a phone call is informational only (hang up on the phone). Either
    // way channel audio is paused (operator rule: no channel RX during
    // any phone call; the direct call rides channel 1's session).
    private fun renderCallBar(v: View) {
        val xvCall = controller.isInCall()
        val phoneCall = !xvCall && controller.phoneCallActive()
        v.findViewById<View>(R.id.xv_in_call_bar).visibility = if (xvCall || phoneCall) View.VISIBLE else View.GONE
        v.findViewById<View>(R.id.xv_btn_end_call).visibility = if (xvCall) View.VISIBLE else View.GONE
        val ch2On = !controller.secondaryChannelName().isNullOrBlank()
        v.findViewById<TextView>(R.id.xv_in_call_label).text =
            when {
                xvCall && ch2On -> "● IN CALL · channel 2 paused"
                xvCall -> "● IN CALL"
                else -> "On a phone call · channel audio paused"
            }
    }

    private enum class ServerLine { CONNECTED, RECONNECTING, REFUSED, NO_TAK_SERVER, VOICE_OFF }

    // Red only for CLEAR (we'd send unencrypted); KEY NEEDED (we can't
    // hear encrypted peers yet) is a Honey caution; otherwise Bluebonnet.
    private fun meshStatusColor(mesh: MeshStatus): Int =
        when (SlotRowPolicy.meshTone(mesh.cleartext, mesh.keyNeeded)) {
            SlotRowPolicy.MeshTone.CLEAR -> R.color.xv_err
            SlotRowPolicy.MeshTone.KEY_NEEDED -> R.color.xv_warn
            SlotRowPolicy.MeshTone.OK -> R.color.xv_net
        }

    // Per-slot view ids for the compact main panel.
    private class SlotViews(
        val badge: Int,
        val name: Int,
        val members: Int,
        val activity: Int,
        val ptt: Int,
    )

    private fun slotViews(slot: Int): SlotViews =
        if (slot == 0) {
            SlotViews(
                R.id.xv_slot_badge_1,
                R.id.xv_ptt_channel_1,
                R.id.xv_members_1,
                R.id.xv_ptt_activity_1,
                R.id.xv_btn_ptt,
            )
        } else {
            SlotViews(
                R.id.xv_slot_badge_2,
                R.id.xv_ptt_channel_2,
                R.id.xv_members_2,
                R.id.xv_ptt_activity_2,
                R.id.xv_btn_ptt2,
            )
        }

    // Render one channel row. [live] = the slot's session is joined and
    // keyable (slot 1 waits for the secondary identity). Listen-only
    // (server suppress) dims the PTT and labels it LISTEN so the operator
    // knows before pressing. The PTT background stays Texas Red for the
    // whole transmit window, not just while the finger is down.
    private fun renderSlotRow(
        v: View,
        slot: Int,
        channel: String?,
        live: Boolean,
        connected: Boolean,
        share: SlotSharing = SlotSharing.NONE,
    ) {
        val ids = slotViews(slot)
        val listenOnly = live && !controller.canSpeakOnSlot(slot)
        // Server down, a mesh leg carrying the slot: Bluebonnet accents.
        val onMesh = live && !connected
        val shared = share != SlotSharing.NONE
        renderSlotHeader(v, ids, slot, channel, live, onMesh, share)
        // TalkBack: the slot badge is decorative, so the header names the slot.
        v.findViewById<View>(if (slot == 0) R.id.xv_ptt_header_1 else R.id.xv_ptt_header_2).contentDescription =
            "Channel ${slot + 1}: ${channel?.let { MumbleTransport.lobbyLabel(it) } ?: "none"}. Opens the channel list."
        val idle = slotIdle(slot, live, connected, listenOnly)
        // On the mesh the row names its own leg's address ("mesh · group:port");
        // long-press copies it for an interop peer.
        val meshEp = if (idle.first == SlotRowPolicy.Idle.MESH.text) controller.meshEndpointForSlot(slot) else null
        v.findViewById<TextView>(ids.activity).setOnLongClickListener(
            meshEp?.let { ep ->
                View.OnLongClickListener {
                    copyToClipboard("XV mesh group", ep)
                    meshToast("Copied $ep")
                    true
                }
            },
        )
        renderSlotActivity(
            v.findViewById(ids.activity),
            speakers = if (live && !shared) controller.activeSpeakers(slot) else emptyList(),
            idleText =
            sharedIdleText(share)
                ?: ptt1Hint(slot)
                ?: meshEp?.let { "${idle.first} · $it" }
                ?: idle.first,
            idleColor = if (!shared && ptt1Hint(slot) != null) R.color.xv_voice else idle.second,
        )
        renderSlotPtt(
            v.findViewById(ids.ptt),
            slot = slot,
            live = live,
            listenOnly = listenOnly,
            transmitting = live && controller.isTransmittingOnSlot(slot),
            onMesh = onMesh,
            shared = shared,
        )
    }

    // Badge, channel name and member count for one row.
    private fun renderSlotHeader(
        v: View,
        ids: SlotViews,
        slot: Int,
        channel: String?,
        live: Boolean,
        onMesh: Boolean,
        share: SlotSharing = SlotSharing.NONE,
    ) {
        val res = pluginContext.resources
        // Sharing channel 1: channel 2 keeps its full look and its own
        // channel name; a link badge on its hex marks it (as on iOS).
        val shared = share != SlotSharing.NONE
        if (slot == 1) v.findViewById<View>(R.id.xv_link_badge_2)?.visibility = if (shared) View.VISIBLE else View.GONE
        v.findViewById<TextView>(ids.badge).apply {
            setBackgroundResource(
                when {
                    !live -> R.drawable.xv_hex_badge_off
                    onMesh -> R.drawable.xv_hex_badge_mesh
                    else -> R.drawable.xv_hex_badge
                },
            )
            setTextColor(res.getColor(if (live) R.color.xv_bg else R.color.xv_text_dim, null))
        }
        val display = channel?.let { MumbleTransport.lobbyLabel(it) } ?: "Pick a channel"
        val mission = slot == 0 && channel != null && controller.missionDrivesChannel1()
        v.findViewById<TextView>(ids.name).apply {
            // ⚑ = channel 1 follows the active mission (Settings › Server).
            text = if (mission) "⚑ $display  ▾" else "$display  ▾"
            contentDescription =
                when {
                    mission -> "Channel ${slot + 1}: $display, set by the active mission"
                    shared -> "Channel ${slot + 1}: $display, ${sharedIdleText(share)}"
                    else -> null
                }
            setTextColor(res.getColor(if (live) R.color.xv_text else R.color.xv_text_dim, null))
        }
        val memberCount = controller.channelMembersForSlot(slot)?.members?.size ?: 0
        v.findViewById<TextView>(ids.members).apply {
            // INVISIBLE, not GONE, and a fixed width (xv_main.xml): the
            // PTT beside it shares the row by weight, so a count that
            // appears, hides or changes width must never move the button.
            visibility = if (live) View.VISIBLE else View.INVISIBLE
            text = "👥 $memberCount"
            contentDescription = "$memberCount ${if (memberCount == 1) "member" else "members"} on channel ${slot + 1}"
        }
    }

    // Channel 2's idle line while it shares channel 1's audio, else null.
    private fun sharedIdleText(share: SlotSharing): String? =
        when (share) {
            SlotSharing.LINKED -> "linked · talks on channel 1"
            SlotSharing.SAME_CHANNEL -> "same channel · talks on channel 1"
            SlotSharing.NONE -> null
        }

    // Idle line text + colour. Mesh carrying voice with the server down
    // reads "mesh" in Bluebonnet (system state) and the row stays usable.
    private fun slotIdle(
        slot: Int,
        live: Boolean,
        connected: Boolean,
        listenOnly: Boolean,
    ): Pair<String, Int> {
        // A credential rejection on either session shows on every row
        // whose own session is down (channel 2's session is "up" when it
        // is registered; channel 1's when the transport is connected).
        val refusedReason = controller.mumbleRefusedReason()
        val slotUp = if (slot == 0) connected else controller.secondaryRegistered()
        val idle =
            SlotRowPolicy.idle(
                SlotRowPolicy.SlotStatus(slot, live, connected, listenOnly, refused = refusedReason != null, slotServerUp = slotUp)
            )
        return when (idle) {
            SlotRowPolicy.Idle.REFUSED -> "unavailable · $refusedReason" to R.color.xv_err
            SlotRowPolicy.Idle.MESH -> idle.text to R.color.xv_net
            else -> idle.text to R.color.xv_text_dim
        }
    }

    // Activity line: talkers in Honey with the waveform glyph, else the
    // dim idle text.
    private fun renderSlotActivity(
        activity: TextView,
        speakers: List<String>,
        idleText: String,
        idleColor: Int,
    ) {
        val talking = speakers.isNotEmpty()
        activity.text = if (talking) speakers.joinToString(", ") else idleText
        activity.setTextColor(pluginContext.resources.getColor(if (talking) R.color.xv_voice else idleColor, null))
        activity.setTypeface(
            android.graphics.Typeface.MONOSPACE,
            if (talking) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL,
        )
        if (talking) {
            XvGlyphs.setLeadingIcon(activity, R.drawable.ic_xv_signal, dpSize = 14, tintColorRes = R.color.xv_voice)
        } else {
            activity.setCompoundDrawablesRelative(null, null, null, null)
        }
    }

    private fun renderSlotPtt(
        ptt: Button,
        slot: Int,
        live: Boolean,
        listenOnly: Boolean,
        transmitting: Boolean,
        onMesh: Boolean = false,
        // Channel 2 sharing channel 1: it keys channel 1 (TalkBack says so).
        shared: Boolean = false,
    ) {
        val enabled = live || slot == 0
        // A disabled view gets no UP/CANCEL: release before disabling it.
        if (!enabled) releaseOnScreenPtt(slot, "PTT${slot + 1} disabled while held")
        ptt.isEnabled = enabled
        ptt.text =
            when {
                listenOnly -> "LISTEN"
                transmitting -> "TX"
                else -> "PTT"
            }
        ptt.alpha =
            when {
                !live -> 0.4f
                listenOnly -> 0.5f
                else -> 1.0f
            }
        // Held (finger down, not yet on the air): draw the pressed look
        // explicitly. Relying on the view's pressed state lost it when this
        // refresh re-set the background during the TPT / priming wait.
        val held = onScreenPtt.heldSlot == slot
        ptt.setBackgroundResource(
            when {
                transmitting -> R.drawable.xv_ptt_bg_tx
                held && onMesh -> R.drawable.xv_ptt_bg_pressed_mesh
                held -> R.drawable.xv_ptt_bg_pressed
                onMesh -> R.drawable.xv_ptt_bg_mesh
                else -> R.drawable.xv_ptt_bg
            },
        )
        ptt.isPressed = held && !transmitting
        val state =
            when {
                transmitting -> ", transmitting"
                listenOnly -> ", listen only"
                !live -> ", not available"
                shared -> ", talks on channel 1"
                else -> ""
            }
        ptt.contentDescription = "Push to talk on channel ${slot + 1}$state"
    }

    // Tab the next Settings open lands on (Devices unless a caller asks).
    private var pendingSettingsTab = 0

    private fun showSettings(tab: Int = 0) {
        pendingSettingsTab = tab
        val inflater = LayoutInflater.from(pluginContext)
        val v = inflater.inflate(R.layout.xv_settings, null)
        wireSettings(v)
        showSecondaryDropDown(v)
    }

    // Unified channel list (replaces the two per-slot pickers). One
    // searchable list with [1]/[2] pills per row, Swap in the assignment
    // bar, subchannels indented, mesh options on long-press. The refresh
    // loop repopulates the rows in place when the directory or the slot
    // assignment changes (drop/reconnect, a swap landing), keeping the
    // search text.
    private var channelListRoot: View? = null
    private var channelListQuery: String = ""

    private fun showChannelList() {
        if (controller.isInCall()) {
            android.widget.Toast
                .makeText(
                    pluginContext,
                    "Channel selector is locked during a call — hang up first",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            return
        }
        val v = LayoutInflater.from(pluginContext).inflate(R.layout.xv_channel_list, null)
        v.findViewById<android.widget.ScrollView>(R.id.xv_channels_scroll).apply {
            val y = channelListScrollY
            post { scrollTo(0, y) }
            setOnScrollChangeListener { _, _, sy, _, _ -> channelListScrollY = sy }
        }
        v.findViewById<Button>(R.id.xv_channels_back).setOnClickListener {
            mainHandler.post { inflateMainAndShow() }
        }
        v.findViewById<Button>(R.id.xv_channels_swap).setOnClickListener {
            swapWithUndo(v)
            // The swap lands asynchronously (two server acks); the
            // refresh loop repaints when the assignment flips.
            populateChannelList(v)
        }
        val search = v.findViewById<android.widget.EditText>(R.id.xv_channels_search)
        // Every visit starts unfiltered.
        channelListQuery = ""
        search.setText(channelListQuery)
        search.addTextChangedListener(
            AfterTextChanged { text ->
                channelListQuery = text
                populateChannelList(v)
            },
        )
        // The keyboard covers the bottom of the screen; in portrait the list
        // pane is the bottom half, so typing hid every result. While the
        // search box has focus, grow the pane to full height (results sit
        // between the search box and the keyboard); Done / leaving it
        // shrinks the pane back.
        search.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        search.setOnFocusChangeListener { _, focused ->
            // Focus is also lost when the pane closes (the device Back
            // button). Resizing then made ATAK re-open an EMPTY grey pane
            // with no way to dismiss it. Decide after the close has
            // settled, and only resize while this list is still showing.
            mainHandler.post {
                if (isPortrait() && paneOnScreen() && isShownPane(v, channelListRoot)) {
                    callResize(FULL_WIDTH, if (focused) FULL_HEIGHT else HALF_HEIGHT)
                }
            }
        }
        search.setOnEditorActionListener { field, action, _ ->
            if (action == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                field.clearFocus()
                (pluginContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                    ?.hideSoftInputFromWindow(field.windowToken, 0)
            }
            false
        }
        channelListRoot = v
        openPickerSlot = CHANNEL_LIST_OPEN
        populateChannelList(v)
        showSecondaryDropDown(v)
    }

    // ---- Undo for Swap (one tap acts, 5 s to take it back) ----

    private var undoToken = 0

    private fun showUndo(
        list: View,
        text: String,
        undo: () -> Unit,
    ) {
        val bar = list.findViewById<View>(R.id.xv_undo_bar) ?: return
        val token = ++undoToken
        list.findViewById<TextView>(R.id.xv_undo_text).text = text
        list.findViewById<Button>(R.id.xv_undo_action).setOnClickListener {
            bar.visibility = View.GONE
            undo()
            mainHandler.postDelayed({ if (channelListRoot === list) populateChannelList(list) }, 400L)
        }
        bar.visibility = View.VISIBLE
        mainHandler.postDelayed({ if (token == undoToken) bar.visibility = View.GONE }, UNDO_MS)
    }

    // The list waiting on a forward swap's outcome to offer Undo (null =
    // none, or the swap in flight is itself an Undo: no undo-of-undo).
    private var swapAwaitingUndo: View? = null

    private fun swapWithUndo(list: View) {
        if (controller.swapUnavailableReason() != null) {
            controller.swapChannels() // toasts the reason
            return
        }
        // Undo is offered once the swap has actually landed (both server
        // moves acked), not on the tap: tapping Undo while it's still in
        // flight would be refused and burn the bar.
        swapAwaitingUndo = list
        controller.swapChannels()
        armPtt1Hint()
    }

    /** The plugin reports a swap's outcome (completed / rolled back / failed). */
    fun onSwapSettled(completed: Boolean) {
        mainHandler.post {
            val list = swapAwaitingUndo
            swapAwaitingUndo = null
            if (list == null || channelListRoot !== list) return@post
            if (!completed) {
                undoToken++
                list.findViewById<View>(R.id.xv_undo_bar)?.visibility = View.GONE
                return@post
            }
            showUndo(list, "Channels 1 and 2 swapped") {
                // The reverse swap offers no further Undo.
                controller.swapChannels()
                armPtt1Hint()
            }
        }
    }

    // After a swap, show "PTT1 → <new channel 1>" for a few seconds on the
    // panel row and the map buttons, so the operator knows what PTT1 keys.
    private var ptt1HintArmedAt = 0L
    private var ptt1HintChannel: String? = null
    private var ptt1HintUntil = 0L

    private fun armPtt1Hint() {
        ptt1HintArmedAt = System.currentTimeMillis()
        ptt1HintChannel = controller.currentChannelName()
    }

    private fun ptt1Hint(slot: Int): String? {
        if (slot != 0) return null
        val now = System.currentTimeMillis()
        val ch1 = controller.currentChannelName()
        // Armed and channel 1 has changed since: start the hint window.
        if (ptt1HintArmedAt > 0 && ch1 != null && ch1 != ptt1HintChannel) {
            ptt1HintArmedAt = 0
            ptt1HintUntil = now + PTT1_HINT_MS
            mainHandler.postDelayed({ refreshNow() }, PTT1_HINT_MS + 100)
        }
        if (ptt1HintArmedAt > 0 && now - ptt1HintArmedAt > UNDO_MS) ptt1HintArmedAt = 0
        return if (now < ptt1HintUntil && ch1 != null) "PTT1 → ${MumbleTransport.lobbyLabel(ch1)}" else null
    }

    private fun channelListInput(): List<ChannelListPolicy.Channel> {
        val server =
            controller.availableChannels().map {
                ChannelListPolicy.Channel(
                    id = it.id,
                    name = it.name,
                    parentId = it.parentId,
                    access =
                    when (it.participation) {
                        com.atakmap.android.xv.transport.mumble.MumbleSession.ChannelInfo.Participation.LISTEN ->
                            ChannelListPolicy.Access.LISTEN
                        com.atakmap.android.xv.transport.mumble.MumbleSession.ChannelInfo.Participation.UNAUTHORIZED ->
                            ChannelListPolicy.Access.NONE
                        else -> ChannelListPolicy.Access.FULL
                    },
                )
            }
        if (!controller.meshVoiceEnabled()) return server
        // Offline / mesh-only channels (ad-hoc, comms-plan imports, or the
        // whole directory while the server is unreachable).
        val serverCanon = server.map { MulticastGroupDerivation.canonicalChannelName(it.name) }.toSet()
        val offline =
            controller
                .meshChannelCandidates()
                .filter { MulticastGroupDerivation.canonicalChannelName(it) !in serverCanon }
                .map { ChannelListPolicy.Channel(-1, it, -1, ChannelListPolicy.Access.FULL, offline = true) }
        return server + offline
    }

    // Per-repaint snapshot the row builder reads, so each row doesn't
    // re-query the controller.
    private class ChannelListState(
        val ch1: String?,
        val ch2: String?,
        val counts: Map<Int, Int>,
        val speakers1: List<String>,
        val speakers2: List<String>,
        val online: Boolean,
        // The panel's 👥 counts for channels 1 / 2 (server + mesh peers),
        // so an assigned channel shows the same number in both places.
        val slotCounts: Pair<Int?, Int?> = null to null,
    ) {
        fun memberCount(
            display: String,
            ch: ChannelListPolicy.Channel,
        ): Int =
            ChannelListPolicy.memberCount(
                serverCount = counts[ch.id] ?: 0,
                assignedSlotCount =
                when {
                    matches(display, ch1) -> slotCounts.first
                    matches(display, ch2) -> slotCounts.second
                    else -> null
                },
            )

        fun talkingOn(display: String): List<String> =
            when {
                matches(display, ch1) -> speakers1
                matches(display, ch2) -> speakers2
                else -> emptyList()
            }

        private fun matches(
            display: String,
            slotChannel: String?,
        ): Boolean = slotChannel != null && display.equals(MumbleTransport.lobbyLabel(slotChannel), ignoreCase = true)
    }

    private fun populateChannelList(v: View) {
        val ch2 = controller.secondaryChannelName()?.takeIf { it.isNotBlank() }
        val state =
            ChannelListState(
                // Root → "Lobby" so a slot saved as "Root" still lights
                // the Lobby row.
                ch1 = controller.currentChannelName()?.let { MumbleTransport.lobbyLabel(it) },
                ch2 = ch2?.let { MumbleTransport.lobbyLabel(it) },
                counts = controller.channelUserCounts(),
                speakers1 = controller.activeSpeakers(0),
                speakers2 = if (ch2 != null) controller.activeSpeakers(1) else emptyList(),
                online = controller.isMumbleConnected(),
                slotCounts =
                controller.channelMembersForSlot(0)?.members?.size to
                    ch2?.let { controller.channelMembersForSlot(1)?.members?.size },
            )
        renderAssignmentBar(v, state)

        val rowsHost = v.findViewById<android.widget.LinearLayout>(R.id.xv_channels_rows)
        rowsHost.removeAllViews()
        val rows = ChannelListPolicy.filter(ChannelListPolicy.order(channelListInput()), channelListQuery)
        var lastSectionOffline: Boolean? = null
        for (row in rows) {
            if (row.channel.offline != lastSectionOffline) {
                lastSectionOffline = row.channel.offline
                rowsHost.addView(sectionHeader(channelSectionTitle(row.channel.offline)))
            }
            rowsHost.addView(buildChannelRow(v, rowsHost, row, state))
        }
        if (rows.isEmpty()) {
            rowsHost.addView(
                sectionHeader(if (channelListQuery.isBlank()) "No channels yet — connect to a server" else "No match"),
            )
        }
        openPickerSignature = channelPickerSignature()
    }

    private fun channelSectionTitle(offline: Boolean): String =
        if (offline) "OFFLINE · MESH" else "SERVER · ${controller.connectedTakHost() ?: "not connected"}"

    // Current slot assignment + Swap at the top of the list.
    private fun renderAssignmentBar(
        v: View,
        state: ChannelListState,
    ) {
        val res = pluginContext.resources
        // Channel 2 sharing channel 1 (link / same channel) keeps its name,
        // marked with 🔗 like the panel's link badge.
        val share = if (state.ch2 != null) controller.channel2Sharing() else SlotSharing.NONE
        val on2 = state.ch2 != null
        v.findViewById<TextView>(R.id.xv_channels_slot_1).text = state.ch1?.let { MumbleTransport.lobbyLabel(it) } ?: "—"
        v.findViewById<TextView>(R.id.xv_channels_slot_2).apply {
            val name = state.ch2?.let { MumbleTransport.lobbyLabel(it) }
            text =
                when {
                    name == null -> "off"
                    share != SlotSharing.NONE -> "🔗 $name"
                    else -> name
                }
            contentDescription = sharedIdleText(share)?.let { "Channel 2: $name, $it" }
            setTextColor(res.getColor(if (on2) R.color.xv_text else R.color.xv_text_dim, null))
        }
        v.findViewById<TextView>(R.id.xv_channels_slot_2_badge).apply {
            setBackgroundResource(if (on2) R.drawable.xv_hex_badge else R.drawable.xv_hex_badge_off)
            // Dark text only on the filled badge; on the outline it vanishes.
            setTextColor(res.getColor(if (on2) R.color.xv_bg else R.color.xv_text_dim, null))
        }
        val swapOk = controller.swapUnavailableReason() == null
        v.findViewById<Button>(R.id.xv_channels_swap).apply {
            // Tappable even when unavailable: the tap toasts the reason
            // (keyed, in a call, no channel 2, …) instead of failing silently.
            alpha = if (swapOk) 1.0f else 0.45f
            setBackgroundResource(if (swapOk) R.drawable.xv_pill_off else R.drawable.xv_pill_disabled)
        }
    }

    // One channel row: indented name, meta line, [1]/[2] pills, long-press.
    private fun buildChannelRow(
        list: View,
        parent: android.view.ViewGroup,
        row: ChannelListPolicy.Row,
        state: ChannelListState,
    ): View {
        val ch = row.channel
        val res = pluginContext.resources
        val rv = LayoutInflater.from(pluginContext).inflate(R.layout.xv_channel_row, parent, false)
        rv.setPaddingRelative(
            ((12 + 20 * row.depth) * res.displayMetrics.density).toInt(),
            rv.paddingTop,
            rv.paddingEnd,
            rv.paddingBottom,
        )
        val display = MumbleTransport.lobbyLabel(ch.name)
        val noAccess = ch.access == ChannelListPolicy.Access.NONE
        rv.findViewById<TextView>(R.id.xv_row_name).apply {
            text = display
            setTextColor(res.getColor(if (noAccess) R.color.xv_text_dim else R.color.xv_text, null))
        }
        val talking = state.talkingOn(display)
        rv.findViewById<TextView>(R.id.xv_row_meta).text = channelRowMetaStyled(ch, state.memberCount(display, ch), talking)
        for (slot in 0..1) {
            val pill = rv.findViewById<TextView>(if (slot == 0) R.id.xv_row_pill_1 else R.id.xv_row_pill_2)
            val pillState = ChannelListPolicy.pillState(slot, ch, state.ch1, state.ch2, state.online)
            stylePill(pill, pillState)
            pill.isSelected = pillState == ChannelListPolicy.Pill.ON
            pill.contentDescription = pillDescription(slot, display, pillState)
            // Read the slots at tap time, not when the row was built: a
            // quick second tap on a not-yet-repainted row must act on the
            // current assignment (it used to toggle channel 2 back off).
            pill.setOnClickListener { onChannelPillTap(list, slot, ch) }
        }
        rv.setOnLongClickListener {
            showChannelOptions(list, ch)
            true
        }
        return rv
    }

    private fun pillDescription(
        slot: Int,
        display: String,
        state: ChannelListPolicy.Pill,
    ): String {
        val what =
            when (state) {
                ChannelListPolicy.Pill.ON -> "is channel ${slot + 1}"
                ChannelListPolicy.Pill.OFF -> "make channel ${slot + 1}"
                ChannelListPolicy.Pill.DISABLED -> "can't be channel ${slot + 1}"
            }
        return "$display: $what"
    }

    // Meta line with the talker names in Honey (voice activity).
    private fun channelRowMetaStyled(
        ch: ChannelListPolicy.Channel,
        users: Int,
        talking: List<String>,
    ): CharSequence {
        val text = channelRowMeta(ch, users, talking)
        val span = if (talking.isEmpty()) null else "${talking.joinToString(", ")} talking"
        val start = span?.let { text.indexOf(it) } ?: -1
        return if (span == null || start < 0) {
            text
        } else {
            android.text.SpannableString(text).apply {
                setSpan(
                    android.text.style.ForegroundColorSpan(pluginContext.resources.getColor(R.color.xv_voice, null)),
                    start,
                    start + span.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
    }

    private fun stylePill(
        pill: TextView,
        state: ChannelListPolicy.Pill,
    ) {
        val (bg, fg) =
            when (state) {
                ChannelListPolicy.Pill.ON -> R.drawable.xv_pill_on to R.color.xv_bg
                ChannelListPolicy.Pill.OFF -> R.drawable.xv_pill_off to R.color.xv_text
                ChannelListPolicy.Pill.DISABLED -> R.drawable.xv_pill_disabled to R.color.xv_text_dim
            }
        pill.setBackgroundResource(bg)
        pill.setTextColor(pluginContext.resources.getColor(fg, null))
    }

    private fun channelRowMeta(
        ch: ChannelListPolicy.Channel,
        users: Int,
        talking: List<String>,
    ): String {
        val parts = mutableListOf<String>()
        if (ch.offline) {
            parts += "mesh only"
        } else {
            parts +=
                when (users) {
                    0 -> "empty"
                    1 -> "1 user"
                    else -> "$users users"
                }
        }
        if (talking.isNotEmpty()) parts += "${talking.joinToString(", ")} talking"
        when (ch.access) {
            ChannelListPolicy.Access.LISTEN -> parts += "listen only"
            ChannelListPolicy.Access.NONE -> return "no access"
            ChannelListPolicy.Access.FULL -> {}
        }
        return parts.joinToString(" · ")
    }

    private fun sectionHeader(text: String): TextView =
        TextView(pluginContext).apply {
            this.text = text
            setTextColor(pluginContext.resources.getColor(R.color.xv_text_dim, null))
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            letterSpacing = 0.1f
            val d = pluginContext.resources.displayMetrics.density
            setPadding((12 * d).toInt(), (14 * d).toInt(), (12 * d).toInt(), (4 * d).toInt())
        }

    private fun onChannelPillTap(
        v: View,
        slot: Int,
        ch: ChannelListPolicy.Channel,
    ) {
        val ch1 = controller.currentChannelName()?.let { MumbleTransport.lobbyLabel(it) }
        val ch2 = controller.secondaryChannelName()?.let { MumbleTransport.lobbyLabel(it) }
        when (val action = ChannelListPolicy.onPillTap(slot, ch, ch1, ch2, online = controller.isMumbleConnected())) {
            is ChannelListPolicy.Action.SetPrimary -> controller.setPrimaryChannel(action.name)
            is ChannelListPolicy.Action.SetSecondary -> controller.setSecondaryChannel(action.name)
            // Channel 2 off is one direct tap (operator: no Undo step):
            // both PTT buttons go back to channel 1.
            ChannelListPolicy.Action.ClearSecondary -> controller.setSecondaryChannel("")
            is ChannelListPolicy.Action.Explain ->
                android.widget.Toast.makeText(pluginContext, action.message, android.widget.Toast.LENGTH_SHORT).show()
        }
        // Channel 2 add/remove updates the plugin's slot state
        // synchronously: repaint now so the pills and header show it
        // immediately, then again once the server confirms a move.
        if (channelListRoot === v) populateChannelList(v)
        mainHandler.postDelayed({ if (channelListRoot === v) populateChannelList(v) }, 400L)
    }

    // Long-press menu: mesh options for any channel; Forget for
    // offline/mesh-only channels (a server channel would just reappear).
    private fun showChannelOptions(
        v: View,
        ch: ChannelListPolicy.Channel,
    ) {
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions += "Mesh options…" to { promptConfigureChannel(v, ch.name) { populateChannelList(v) } }
        // Share from the channel itself (the same flow as Settings › Mesh ›
        // Share channel plan, pre-selected to this channel).
        controller
            .shareableChannels()
            .firstOrNull { MulticastGroupDerivation.canonicalChannelName(it) == MulticastGroupDerivation.canonicalChannelName(ch.name) }
            ?.let { shareName -> actions += "Share this channel…" to { promptPickTeammatesThenShare(listOf(shareName)) } }
        if (ch.offline) {
            actions += "Forget channel" to { confirmForgetOfflineChannel(ch.name) }
        }
        android.app.AlertDialog
            .Builder(mapViewContext())
            .setTitle(MumbleTransport.lobbyLabel(ch.name))
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .setNegativeButton("Cancel", null)
            .showXv(pluginContext)
    }

    private fun confirmForgetOfflineChannel(name: String) {
        android.app.AlertDialog
            .Builder(mapView.context)
            .setTitle("Forget “$name”?")
            .setMessage("Removes this channel\'s saved settings and key from this device. It won\'t affect anyone else.")
            .setPositiveButton("Forget") { _, _ ->
                controller.forgetMeshChannel(name)
                meshToast("Forgot “$name”.")
                channelListRoot?.let { root -> mainHandler.post { populateChannelList(root) } }
            }.setNegativeButton("Cancel", null)
            .showXv(pluginContext, destructive = true)
    }

    private fun promptConfigureChannel(v: View, channel: String, onSaved: () -> Unit = { refreshMeshSection(v) }) {
        val existingConfig =
            controller.meshChannelConfig(channel) ?: com.atakmap.android.xv.transport.multicast.ChannelMulticastConfig.defaultFor(channel)
        val ctx = mapView.context
        val view = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val density = ctx.resources.displayMetrics.density
            val pad = (20 * density).toInt()
            setPadding(pad, pad, pad, pad)
        }

        val overrideText = android.widget.TextView(ctx).apply {
            text = "Mesh leg  ·  Off = none · Backup = only when the server is down · Both = always"
            setTextColor(pluginContext.resources.getColor(R.color.xv_text_dim, null))
            textSize = 12f
            val density = ctx.resources.displayMetrics.density
            setPadding(0, (8 * density).toInt(), 0, (4 * density).toInt())
        }
        view.addView(overrideText)

        // Same three choices, same order, as the Mesh card segments.
        val modes =
            listOf(
                com.atakmap.android.xv.transport.multicast.MulticastMode.OFF,
                com.atakmap.android.xv.transport.multicast.MulticastMode.FAILOVER,
                com.atakmap.android.xv.transport.multicast.MulticastMode.ALWAYS
            )
        val overrideSpinner = android.widget.Spinner(ctx).apply {
            this.adapter = XvDialogStyle.textAdapter(ctx, pluginContext, listOf("Off", "Backup", "Both"))
            setSelection(modes.indexOf(existingConfig.mode).coerceAtLeast(0))
        }
        view.addView(overrideSpinner)

        val host = controller.connectedTakHost()
        val derivedEndpoint = if (host != null) {
            runCatching {
                com.atakmap.android.xv.transport.multicast.MulticastGroupDerivation.derive(
                    com.atakmap.android.xv.transport.multicast.ServerIdentity.fromHostname(host),
                    channel
                )
            }.getOrNull()
        } else {
            null
        }

        val nativeText = android.widget.TextView(ctx).apply {
            text = "Native Mesh Endpoint (Auto-derived)"
            setTextColor(pluginContext.resources.getColor(R.color.xv_text_dim, null))
            textSize = 12f
            val density = ctx.resources.displayMetrics.density
            setPadding(0, (16 * density).toInt(), 0, (4 * density).toInt())
        }
        view.addView(nativeText)

        val infoText = android.widget.TextView(ctx).apply {
            text = if (derivedEndpoint != null) {
                "Group: ${derivedEndpoint.groupAddress}\nPort: ${derivedEndpoint.port}\nFormat: RTP (XV_NATIVE)"
            } else {
                "Cannot derive endpoint (no server connection)."
            }
            setTextColor(pluginContext.resources.getColor(R.color.xv_text, null))
            textSize = 14f
            val density = ctx.resources.displayMetrics.density
            setPadding(0, 0, 0, (8 * density).toInt())
        }
        view.addView(infoText)

        // No policy choice: the XV-native mesh leg is always encrypted
        // (REQUIRED). Cleartext exists only on the interop patch leg below.
        val cryptoText = android.widget.TextView(ctx).apply {
            text =
                if (existingConfig.wireFormat == com.atakmap.android.xv.transport.multicast.WireFormat.XV_NATIVE) {
                    "Encryption (Native Mesh): always on"
                } else {
                    // Only reachable for an interop primary whose patch slot
                    // is taken; clearing the patch below lets the save move
                    // it back to an encrypted XV-native primary.
                    "Primary uses cleartext interop framing. Clear the patch below and save to " +
                        "make the primary encrypted XV mesh again."
                }
            setTextColor(pluginContext.resources.getColor(R.color.xv_text_dim, null))
            textSize = 12f
            val density = ctx.resources.displayMetrics.density
            setPadding(0, (8 * density).toInt(), 0, (4 * density).toInt())
        }
        view.addView(cryptoText)

        val patchText = android.widget.TextView(ctx).apply {
            text = "Interop patch (OpenMANET RTP)  ·  this device only, never shared  ·  unencrypted"
            setTextColor(pluginContext.resources.getColor(R.color.xv_text_dim, null))
            textSize = 12f
            val density = ctx.resources.displayMetrics.density
            setPadding(0, (16 * density).toInt(), 0, (4 * density).toInt())
        }
        view.addView(patchText)

        val patchGroup = android.widget.EditText(ctx).apply {
            hint = "Group IP (e.g. 224.0.0.1)"
            setSingleLine()
            setText(existingConfig.patchGroup ?: "")
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        view.addView(patchGroup)

        val patchPort = android.widget.EditText(ctx).apply {
            hint = "Port (e.g. 5007)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setSingleLine()
            setText(existingConfig.patchPort?.toString() ?: "")
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        view.addView(patchPort)

        android.app.AlertDialog.Builder(ctx)
            .setTitle("Configure: $channel")
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                val mode = modes.getOrElse(overrideSpinner.selectedItemPosition) { existingConfig.mode }
                val pg = patchGroup.text.toString().trim().ifEmpty { null }
                val pp = patchPort.text.toString().trim().ifEmpty { null }?.toIntOrNull()

                if (pg != null && pp == null) {
                    meshToast("Invalid patch port.")
                    return@setPositiveButton
                }

                // Persisting normalizes to the mesh-policy invariant
                // (XV-native primary always REQUIRED; an interop primary
                // with a free patch slot becomes encrypted primary +
                // cleartext patch), so no policy is chosen here.
                val newConfig = existingConfig.copy(
                    mode = mode,
                    patchGroup = pg,
                    patchPort = pp,
                    // A newly pinned/changed patch endpoint defaults to the
                    // OpenMANET RTP profile (raw Opus is dropped by
                    // openmanetd); an unchanged endpoint keeps its format.
                    patchWireFormat =
                    if (pg != null && (pg != existingConfig.patchGroup || pp != existingConfig.patchPort)) {
                        com.atakmap.android.xv.transport.multicast.WireFormat.OPENMANET_RTP
                    } else {
                        existingConfig.patchWireFormat
                    },
                )

                val err = controller.saveChannelConfig(newConfig)
                if (err != null) {
                    meshToast("Validation failed: $err")
                } else {
                    meshToast(if (pg == null) "Saved — no interop patch." else "Saved.")
                    onSaved()
                }
            }
            .setNeutralButton("Clear patch") { _, _ ->
                val err = controller.saveChannelConfig(existingConfig.copy(patchGroup = null, patchPort = null))
                meshToast(err?.let { "Validation failed: $it" } ?: "Interop patch cleared.")
                if (err == null) onSaved()
            }
            .setNegativeButton("Cancel", null)
            .showXv(pluginContext)
    }

    // Channel Members — everyone on a slot's channel right now (live
    // Mumble roster + mesh peers). Opened from the small "👥 N" count on
    // each main-panel row. Empty-state distinguishes "no peers" from "no
    // map" so the operator has a clear next action.
    /** Per-row 👥 entry — the two-column layout with the opposite slot's
     *  column hidden, so the tapped slot takes the full width. */
    private fun showSlotMembersPicker(slot: Int) {
        val sm = controller.channelMembersForSlot(slot)
        if (slot == 0) {
            showChannelMembersDialog(vs1 = sm, vs2 = null)
        } else {
            showChannelMembersDialog(vs1 = null, vs2 = sm)
        }
    }

    private fun showChannelMembersDialog(
        vs1: SlotMembers?,
        vs2: SlotMembers?,
    ) {
        val inflater = LayoutInflater.from(pluginContext)
        val v = inflater.inflate(R.layout.xv_channel_members, null)
        v.findViewById<Button>(R.id.xv_picker_back).setOnClickListener {
            mainHandler.post { inflateMainAndShow() }
        }
        // Title reflects which columns are visible: both = "Channel
        // Members", single = "[slot] Channel Members" so the operator
        // knows which slot they tapped on.
        v.findViewById<TextView>(R.id.xv_picker_title).text =
            when {
                vs1 != null && vs2 != null -> "Channel members"
                vs1 != null -> "Channel 1 members"
                vs2 != null -> "Channel 2 members"
                else -> "Channel members"
            }
        populateMembersColumn(
            colRoot = v.findViewById(R.id.xv_members_col_ch1),
            headerView = v.findViewById(R.id.xv_members_header_ch1),
            listView = v.findViewById(R.id.xv_members_list_ch1),
            data = vs1,
            slotLabel = "Channel 1",
        )
        populateMembersColumn(
            colRoot = v.findViewById(R.id.xv_members_col_ch2),
            headerView = v.findViewById(R.id.xv_members_header_ch2),
            listView = v.findViewById(R.id.xv_members_list_ch2),
            data = vs2,
            slotLabel = "Channel 2",
        )
        showSecondaryDropDown(v)
    }

    private fun populateMembersColumn(
        colRoot: View,
        headerView: TextView,
        listView: android.widget.LinearLayout,
        data: SlotMembers?,
        slotLabel: String,
    ) {
        if (data == null) {
            // Slot not connected → hide column entirely. The remaining
            // column's layout_weight=1 makes it occupy the full row.
            colRoot.visibility = View.GONE
            return
        }
        colRoot.visibility = View.VISIBLE
        val serverCount = data.members.count {
            it.connectionSource == ConnectionSource.SERVER ||
                it.connectionSource == ConnectionSource.BOTH
        }
        val localCount = data.members.count {
            it.connectionSource == ConnectionSource.LOCAL_MESH ||
                it.connectionSource == ConnectionSource.BOTH
        }
        headerView.text =
            android.text.SpannableStringBuilder(
                "$slotLabel · ${MumbleTransport.lobbyLabel(data.channelName)} ",
            ).append(XvGlyphs.countSuffix(pluginContext, serverCount, localCount))
        listView.removeAllViews()
        if (data.members.isEmpty()) {
            val tv =
                TextView(pluginContext).apply {
                    text = "Nobody else here yet — you're the only one on this channel."
                    setTextAppearance(R.style.XV_Text_Caption)
                    val pad = (12 * pluginContext.resources.displayMetrics.density).toInt()
                    setPadding(0, pad, 0, pad)
                }
            listView.addView(tv)
            return
        }
        for (member in data.members) {
            listView.addView(buildChannelMemberRow(member))
        }
    }

    /** Per-row button. Tap = pan map to peer's marker (XV peers only).
     *  Long-press = bottom sheet with "Move VSn → channel" actions if
     *  the peer's <__xv> advertises channels the local operator can
     *  enter. Non-XV peers get a greyed style + a toast on tap, and
     *  no long-press actions. */
    private fun buildChannelMemberRow(member: ChannelMember): Button {
        val btn = Button(pluginContext)
        val talkingDot = if (member.talkingNow) "$RX_DOT " else "    "
        val tag = if (member.isXvPeer) "" else "   (non-XV)"
        val onServer = member.connectionSource == ConnectionSource.SERVER ||
            member.connectionSource == ConnectionSource.BOTH
        val onMesh = member.connectionSource == ConnectionSource.LOCAL_MESH ||
            member.connectionSource == ConnectionSource.BOTH
        btn.text = XvGlyphs.memberRow(pluginContext, talkingDot, onServer, onMesh, "${member.callsign}$tag")
        btn.textSize = 14f
        btn.isAllCaps = false
        btn.gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
        val density = pluginContext.resources.displayMetrics.density
        btn.setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
        // Honey while talking (voice activity); dim for non-XV peers.
        val textColor =
            when {
                member.talkingNow -> R.color.xv_voice
                member.isXvPeer -> R.color.xv_text
                else -> R.color.xv_text_dim
            }
        btn.setTextColor(pluginContext.resources.getColor(textColor, null))
        btn.setBackgroundResource(R.drawable.xv_card_bg)
        btn.contentDescription =
            buildString {
                append(member.callsign)
                if (member.talkingNow) append(", talking")
                if (!member.isXvPeer) append(", not an XV device")
                if (member.deviceUid != null) append(". Tap to find on the map, long-press for actions")
            }
        val lp =
            android.widget.LinearLayout
                .LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    (48 * density).toInt(),
                ).apply {
                    topMargin = (6 * density).toInt()
                }
        btn.layoutParams = lp
        btn.setOnClickListener {
            val uid = member.deviceUid
            if (uid == null) {
                android.widget.Toast
                    .makeText(
                        pluginContext,
                        "No map fix for non-XV peer ${member.callsign}",
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                return@setOnClickListener
            }
            controller.findOnMap(uid)
            try {
                closeDropDown()
            } catch (t: Throwable) {
                mainHandler.post { inflateMainAndShow() }
            }
        }
        // Same as channel rows: tap acts, long-press opens the actions.
        if (member.deviceUid != null || member.availableJumpChannels.isNotEmpty()) {
            btn.setOnLongClickListener {
                showJumpChannelSheet(member)
                true
            }
        }
        return btn
    }

    fun jumpToPeer(uid: String) {
        val byslot = controller.channelMembersBySlot()
        val members = mutableListOf<ChannelMember>()
        byslot.values.forEach { members.addAll(it.members) }
        val member = members.find { it.deviceUid == uid } ?: return

        if (member.availableJumpChannels.isEmpty()) {
            android.widget.Toast.makeText(
                pluginContext,
                "No channels available to join for ${member.callsign}",
                android.widget.Toast.LENGTH_SHORT,
            ).show()
            return
        }

        if (member.availableJumpChannels.size == 1) {
            val jc = member.availableJumpChannels[0]
            val chDisplay = MumbleTransport.lobbyLabel(jc.channelName)
            val nameDisplay = if (jc.description != null) "$chDisplay (${jc.description})" else chDisplay
            android.widget.Toast.makeText(
                pluginContext,
                "Joining $nameDisplay...",
                android.widget.Toast.LENGTH_SHORT,
            ).show()
            controller.setPrimaryChannel(jc.channelName)
        } else {
            showJumpChannelSheet(member)
        }
    }

    /** Long-press follow-up. Lists "Channel 1 → [channel]" / "Channel 2 →
     *  [channel]" for every channel the peer is on that the local
     *  operator has PARTICIPATE permission on. Tap to issue the join. */
    private fun showJumpChannelSheet(member: ChannelMember) {
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        member.deviceUid?.let { uid -> actions += "Find on map" to { controller.findOnMap(uid) } }
        for (jc in member.availableJumpChannels) {
            // Two actions per channel — one per local slot. Operator
            // picks which slot to move. Channel name surfaces in the
            // action label so the operator doesn't have to remember
            // peer-channel-mapping at a glance.
            val chDisplay = MumbleTransport.lobbyLabel(jc.channelName)
            val nameDisplay = if (jc.description != null) "$chDisplay (${jc.description})" else chDisplay
            actions +=
                "Channel 1 → $nameDisplay" to {
                    controller.setPrimaryChannel(jc.channelName)
                }
            actions +=
                "Channel 2 → $nameDisplay" to {
                    controller.setSecondaryChannel(jc.channelName)
                }
        }
        val labels = actions.map { it.first }.toTypedArray()
        android.app.AlertDialog
            .Builder(mapViewContext())
            .setTitle(member.callsign)
            .setItems(labels) { dlg, which ->
                actions[which].second()
                dlg.dismiss()
                try {
                    closeDropDown()
                } catch (t: Throwable) {
                    mainHandler.post { inflateMainAndShow() }
                }
            }.setNegativeButton("Cancel", null)
            .showXv(pluginContext)
    }

    private fun mapViewContext(): Context =
        com.atakmap.android.maps.MapView
            .getMapView()
            ?.context ?: pluginContext

    private fun wireSettings(v: View) {
        v.findViewById<Button>(R.id.xv_settings_back).setOnClickListener {
            // Re-open main panel
            mainHandler.post { inflateMainAndShow() }
        }

        wireSettingsTabs(v)
        wireTxRxSection(v)
        wireMeshSection(v)
        wireRadioSection(v)
        wirePreferencesSection(v)
        wireBtOffBanner(v)
        renderInputHealthChips(v)

        // Devices › Troubleshooting is collapsed by default.
        val troubleshoot = v.findViewById<View>(R.id.xv_devices_troubleshoot)
        v.findViewById<TextView>(R.id.xv_devices_troubleshoot_toggle).apply {
            setOnClickListener {
                val open = troubleshoot.visibility != View.VISIBLE
                troubleshoot.visibility = if (open) View.VISIBLE else View.GONE
                text = if (open) "Troubleshooting  ▾" else "Troubleshooting  ▸"
            }
        }

        val takLabel = v.findViewById<TextView>(R.id.xv_tak_server_label)
        renderTakServerLabel(takLabel)
        // Tappable affordance — opens the picker that lets the operator
        // override the auto-pick when multiple TAK servers are enrolled.
        // Always tappable (even with 0 or 1 servers) so the operator has
        // a discoverable place to learn about the multi-server case.
        takLabel.isClickable = true
        takLabel.isFocusable = true
        takLabel.setOnClickListener { showTakServerPicker(takLabel) }

        v.findViewById<Button>(R.id.xv_btn_mumble_connect).setOnClickListener { controller.connectMumble() }
        v.findViewById<Button>(R.id.xv_btn_mumble_disconnect).setOnClickListener {
            // Disconnect silences both channels with no audible cue:
            // confirm, so a stray tap can't take the operator off the air.
            // Two choices (MANET-radio model): dropping the server doesn't
            // take the local mesh down unless the operator says so.
            android.app.AlertDialog
                .Builder(mapView.context)
                .setTitle("Disconnect?")
                .setMessage(
                    "Server only — channels leave the server; with Mesh voice on, channel 1 keeps working " +
                        "over the mesh as backup.\n\n" +
                        "All voice off — server and mesh both stop. You won't hear or transmit on either " +
                        "channel until you connect again.",
                ).setPositiveButton("Server only") { _, _ -> controller.disconnectServerOnly() }
                .setNeutralButton("All voice off") { _, _ -> controller.disconnectAllVoice() }
                .setNegativeButton("Cancel", null)
                .showXv(pluginContext)
        }

        // Mission auto-channels (Server tab): the active ATAK mission
        // drives channel 1 on the voice server.
        v.findViewById<Switch>(R.id.xv_switch_mission_channels).apply {
            isChecked = controller.missionChannelsEnabled()
            setOnCheckedChangeListener { _, on -> controller.setMissionChannelsEnabled(on) }
        }

        // Help & Documentation — opens the public MkDocs/GitHub Pages site
        // in the device browser. The URL lives in a single string resource
        // (R.string.xv_help_url) so it stays in sync with the Google Play
        // listing's privacy/support URLs, which are hosted under the same
        // site. Launches with NEW_TASK since the browser lands outside XV's
        // task; falls back to a toast if no browser can resolve ACTION_VIEW.
        v.findViewById<Button>(R.id.xv_btn_help_docs).setOnClickListener {
            val url = pluginContext.getString(R.string.xv_help_url)
            try {
                val view =
                    Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                pluginContext.startActivity(view)
            } catch (_: Throwable) {
                android.widget.Toast.makeText(
                    mapView.context,
                    "No browser available to open $url",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun renderTakServerLabel(label: TextView) {
        val host = controller.connectedTakHost()
        val pref = controller.preferredTakHost()
        val tag =
            when {
                host == null -> "no TAK server enrolled"
                !pref.isNullOrBlank() -> "$host  (pinned)"
                else -> "$host  (auto)"
            }
        label.text = "$tag  ▾"
    }

    // Single-choice picker: "(auto)" sentinel + one row per enrolled server.
    // ● prefix when ATAK reports the server connected; ○ when configured-
    // but-down. Selecting a row persists the pick and reconnects Mumble
    // when the new pick resolves to a different host than what's live.
    private fun showTakServerPicker(labelToRefresh: TextView) {
        val hosts = controller.availableTakHosts()
        if (hosts.isEmpty()) {
            android.widget.Toast
                .makeText(
                    pluginContext,
                    "No TAK servers enrolled in ATAK — enroll one in Settings → Network",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            return
        }
        // Sentinel for "auto" sits at index 0; real hosts shift to 1..n.
        val labels = mutableListOf("(auto — pick first connected)")
        val resolvedHosts = mutableListOf<String?>(null)
        val currentPref = controller.preferredTakHost()
        var checkedIdx = if (currentPref.isNullOrBlank()) 0 else -1
        hosts.forEachIndexed { i, h ->
            val dot = if (h.connected) "●" else "○"
            val descLine = if (h.description != h.host) "${h.description}  (${h.host})" else h.host
            labels += "$dot  $descLine"
            resolvedHosts += h.host
            if (h.isPreferred) checkedIdx = i + 1
        }
        android.app.AlertDialog
            .Builder(mapViewContext())
            .setTitle("Mumble TAK server")
            .setSingleChoiceItems(labels.toTypedArray(), checkedIdx) { dialog, which ->
                val picked = resolvedHosts[which]
                controller.setPreferredTakHost(picked)
                renderTakServerLabel(labelToRefresh)
                dialog.dismiss()
                android.widget.Toast
                    .makeText(
                        pluginContext,
                        if (picked == null) {
                            "Auto — XV picks the first connected TAK server"
                        } else {
                            "XV → $picked"
                        },
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
            }.setNegativeButton("Cancel", null)
            .showXv(pluginContext)
    }

    // Three-tab settings layout (TX/RX, Channels, Preferences). Tabs are
    // plain Buttons swapping the visibility of three sibling LinearLayouts —
    // simpler than a TabLayout/ViewPager for a panel this small. The
    // selected tab is highlighted via alpha.
    /**
     * Banner at the top of the Devices tab that shows only when the
     * Bluetooth adapter is disabled. Tapping opens the system BT
     * settings so the operator can turn it back on without leaving
     * XV.
     *
     * Wiring lifecycle: registers a broadcast receiver for
     * `BluetoothAdapter.ACTION_STATE_CHANGED` and
     * `BluetoothDevice.ACTION_BOND_STATE_CHANGED` when the settings
     * view is attached to the window and unregisters on detach.
     * That's scoped to the dropdown's lifetime — no receiver leaks
     * past the moment the operator closes the panel. Handling both
     * actions here lets the AINA + external-button pickers stay
     * live-populated across two operator flows: toggling Bluetooth
     * off/on from the banner, and pairing/unpairing a device in the
     * system Bluetooth settings while XV Settings is open.
     *
     * Rationale: previously, opening the AINA picker with BT off left
     * the operator staring at an empty spinner with no explanation
     * (`availableAinaDevices()` returns nothing when the adapter is
     * off). This banner is the "why is the dropdown empty" answer,
     * one tap away from the fix.
     */
    private fun bondedMac(intent: Intent): String? =
        try {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)?.address
        } catch (_: SecurityException) {
            null
        }

    // NEEDS RE-PAIR / NOT RECOGNISED chips on the speaker-mic and PTT
    // button cards. Tap explains the problem; re-pair offers Bluetooth
    // settings (forget there, then pair again).
    private fun renderInputHealthChips(v: View) {
        renderInputHealthChip(v.findViewById(R.id.xv_chip_aina_repair), PttInputHealth.Card.SPEAKER_MIC)
        renderInputHealthChip(v.findViewById(R.id.xv_chip_button_repair), PttInputHealth.Card.BUTTON)
    }

    private fun renderInputHealthChip(
        chip: TextView?,
        card: PttInputHealth.Card,
    ) {
        chip ?: return
        val issue = controller.pttInputIssue(card)
        chip.visibility = if (issue == null) View.GONE else View.VISIBLE
        if (issue == null) return
        chip.text = issue.kind.chip
        val device = if (card == PttInputHealth.Card.SPEAKER_MIC) "Speaker-mic" else "PTT button"
        chip.contentDescription = "$device: ${issue.kind.chip.lowercase()}. Tap for details."
        chip.setOnClickListener { showInputHealthDialog(device, issue) }
    }

    private fun showInputHealthDialog(
        device: String,
        issue: PttInputHealth.Issue,
    ) {
        val repair = issue.kind == PttInputHealth.Kind.NEEDS_REPAIR
        val builder =
            android.app.AlertDialog
                .Builder(mapView.context)
                .setTitle(if (repair) "$device needs re-pairing" else "$device not recognised")
                .setMessage(
                    issue.reason +
                        if (repair) {
                            "\n\nIn Android Bluetooth settings, forget the device, then pair it again."
                        } else {
                            "\n\nCheck it's the right device and that XV has Bluetooth permission."
                        },
                ).setNegativeButton("Close", null)
        if (repair) {
            builder.setPositiveButton("Bluetooth settings") { _, _ ->
                try {
                    pluginContext.startActivity(
                        Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        },
                    )
                } catch (t: Throwable) {
                    android.util.Log.w("XvSettings", "open Bluetooth settings threw", t)
                }
            }
        }
        builder.showXv(pluginContext)
    }

    private fun wireBtOffBanner(v: View) {
        val banner = v.findViewById<TextView>(R.id.xv_devices_bt_off_banner) ?: return
        banner.setOnClickListener {
            // Prefer the in-place system prompt over dropping the
            // operator into full Bluetooth settings — the prompt is a
            // one-tap "Allow XV to turn on Bluetooth?" dialog that
            // leaves the operator on XV's screen. Falls back to the
            // system Bluetooth settings screen only if the prompt
            // intent isn't resolvable (stripped ROM, unusual OEM
            // policy). Field-observed 2026-07-07: operator flagged
            // the ACTION_BLUETOOTH_SETTINGS detour as more UX
            // friction than necessary.
            val requested =
                try {
                    val enableIntent =
                        Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        }
                    pluginContext.startActivity(enableIntent)
                    true
                } catch (_: Throwable) {
                    false
                }
            if (!requested) {
                try {
                    val fallback =
                        Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        }
                    pluginContext.startActivity(fallback)
                } catch (_: Throwable) {
                }
            }
        }

        fun refresh() {
            val adapter =
                try {
                    val bm = pluginContext.getSystemService(Context.BLUETOOTH_SERVICE)
                        as? android.bluetooth.BluetoothManager
                    bm?.adapter ?: BluetoothAdapter.getDefaultAdapter()
                } catch (_: Throwable) {
                    null
                }
            banner.visibility = if (adapter?.isEnabled == true) View.GONE else View.VISIBLE
        }

        fun repopulatePickers(trigger: String) {
            // Repopulate the AINA + external-button pickers so
            // newly-visible (or newly-hidden) bonded devices show up
            // without the operator having to close and reopen the
            // Settings panel. wireAinaPicker / wireExternalButtonPicker
            // are idempotent — each just resets adapter + selection +
            // listener on the same spinner view. Field-observed
            // 2026-07-07 (BT toggle case) and 2026-07-11 (fresh
            // pairing case).
            try {
                wireAinaPicker(v)
            } catch (t: Throwable) {
                android.util.Log.w("XvSettings", "wireAinaPicker refresh after $trigger threw", t)
            }
            try {
                wireExternalButtonPicker(v)
            } catch (t: Throwable) {
                android.util.Log.w("XvSettings", "wireExternalButtonPicker refresh after $trigger threw", t)
            }
        }

        val stateReceiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context?,
                    intent: Intent?,
                ) {
                    when (intent?.action) {
                        BluetoothAdapter.ACTION_STATE_CHANGED -> {
                            refresh()
                            val state =
                                intent.getIntExtra(
                                    BluetoothAdapter.EXTRA_STATE,
                                    BluetoothAdapter.ERROR,
                                )
                            if (state == BluetoothAdapter.STATE_ON ||
                                state == BluetoothAdapter.STATE_OFF
                            ) {
                                repopulatePickers("BT state change")
                            }
                        }
                        BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                            // Fires when the operator pairs / unpairs a
                            // device in system Bluetooth settings while
                            // the XV Settings panel is open (e.g. leaves
                            // XV via multitask, re-pairs a Pryme, comes
                            // back). Only react on terminal bond states
                            // — BONDING transitions are noise.
                            val bondState =
                                intent.getIntExtra(
                                    BluetoothDevice.EXTRA_BOND_STATE,
                                    BluetoothDevice.ERROR,
                                )
                            if (bondState == BluetoothDevice.BOND_BONDED ||
                                bondState == BluetoothDevice.BOND_NONE
                            ) {
                                repopulatePickers("bond state change")
                            }
                            if (bondState == BluetoothDevice.BOND_BONDED) {
                                bondedMac(intent)?.let { controller.onBluetoothBonded(it) }
                                renderInputHealthChips(v)
                            }
                        }
                    }
                }
            }

        v.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) {
                    // Track the panel root so onDeviceConnectivityChanged
                    // can repopulate the pickers on a mic connect/settle.
                    settingsPanelView = v
                    try {
                        pluginContext.registerReceiver(
                            stateReceiver,
                            IntentFilter().apply {
                                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                            },
                        )
                    } catch (_: Throwable) {
                    }
                    refresh()
                }

                override fun onViewDetachedFromWindow(view: View) {
                    if (settingsPanelView === v) settingsPanelView = null
                    lastAutoPromptedBondedButtonMac = null
                    mainHandler.removeCallbacks(settingsPickerConnectivityRefresh)
                    try {
                        pluginContext.unregisterReceiver(stateReceiver)
                    } catch (_: IllegalArgumentException) {
                        // Not registered — attach-fail path or double-detach; ignore.
                    } catch (_: Throwable) {
                    }
                }
            },
        )
        // Set initial visibility BEFORE attach fires so the first
        // frame of the panel is already correct — avoids a brief
        // "banner missing then appears" flash if the adapter is off.
        refresh()
    }

    // Repaints the Radio tab (channel list, status) when it is shown.
    private var radioSectionRefresh: (() -> Unit)? = null

    private fun wireSettingsTabs(v: View) {
        // Order matches the tab strip: Devices | TX/RX | Server | Mesh | Radio.
        val tabs =
            listOf(R.id.xv_tab_devices, R.id.xv_tab_txrx, R.id.xv_tab_server, R.id.xv_tab_mesh, R.id.xv_tab_radio)
                .map { v.findViewById<Button>(it) }
        val sections =
            listOf(
                R.id.xv_section_devices,
                R.id.xv_section_txrx,
                R.id.xv_section_server,
                R.id.xv_section_mesh,
                R.id.xv_section_radio,
            )
                .map { v.findViewById<View>(it) }
        val res = pluginContext.resources

        fun select(idx: Int) {
            if (idx == sections.lastIndex) radioSectionRefresh?.invoke()
            sections.forEachIndexed { i, s -> s.visibility = if (i == idx) View.VISIBLE else View.GONE }
            tabs.forEachIndexed { i, b ->
                val on = i == idx
                // Selected tab: Honey fill with dark text; others outline.
                b.setBackgroundResource(if (on) R.drawable.xv_button_active_bg else R.drawable.xv_button_bg)
                b.setTextColor(res.getColor(if (on) R.color.xv_bg else R.color.xv_text, null))
                b.isSelected = on
            }
        }
        tabs.forEachIndexed { i, b -> b.setOnClickListener { select(i) } }
        select(pendingSettingsTab.coerceIn(0, tabs.size - 1))
        pendingSettingsTab = 0
    }

    // TX/RX tab: latched mode toggle + PTT/latched timeout sliders.
    // The latched mode and timeouts are persisted via the Controller —
    // they take effect immediately for any future TX entry.
    private fun wireTxRxSection(v: View) {
        // Left-handed layout. The main view is cached between visits, so
        // drop the cache: the next Back re-inflates with the new order.
        v.findViewById<Switch>(R.id.xv_switch_ptt_left).apply {
            isChecked = controller.pttOnLeft()
            setOnCheckedChangeListener { _, on ->
                controller.setPttOnLeft(on)
                mainView = null
                // The map buttons dock on the same side.
                mapHud?.refreshNow()
            }
        }
        v.findViewById<Switch>(R.id.xv_switch_map_ptt).apply {
            isChecked = controller.mapPttEnabled()
            setOnCheckedChangeListener { _, on ->
                controller.setMapPttEnabled(on)
                mapHud?.refreshNow()
            }
        }
        val sizeIds =
            mapOf(
                MapHudPolicy.Size.SMALL to R.id.xv_map_ptt_size_s,
                MapHudPolicy.Size.MEDIUM to R.id.xv_map_ptt_size_m,
                MapHudPolicy.Size.LARGE to R.id.xv_map_ptt_size_l,
            )
        v.findViewById<android.widget.RadioGroup>(R.id.xv_map_ptt_size).apply {
            check(sizeIds.getValue(MapHudPolicy.Size.parse(controller.mapPttSize())))
            setOnCheckedChangeListener { _, id ->
                sizeIds.entries.firstOrNull { it.value == id }?.let { controller.setMapPttSize(it.key.name) }
                mapHud?.refreshNow()
            }
        }
        val sw = v.findViewById<Switch>(R.id.xv_switch_latched)
        sw.isChecked = controller.latchedMode()
        sw.setOnCheckedChangeListener { _, on -> controller.setLatchedMode(on) }

        val pttLabel = v.findViewById<TextView>(R.id.xv_label_ptt_timeout)
        val pttSlider = v.findViewById<SeekBar>(R.id.xv_slider_ptt_timeout)
        // Slider XML pins min=20, max=90. Persisted values from older
        // installs (pre-clamp) may fall outside; coerce so the slider
        // doesn't render beyond its track.
        pttSlider.progress = controller.pttTimeoutSec().coerceIn(pttSlider.min, pttSlider.max)
        pttLabel.text = sliderTimeoutLabel(pttSlider.progress)
        pttSlider.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    s: SeekBar?,
                    p: Int,
                    fromUser: Boolean,
                ) {
                    pttLabel.text = sliderTimeoutLabel(p)
                }

                override fun onStartTrackingTouch(s: SeekBar?) {}

                override fun onStopTrackingTouch(s: SeekBar?) {
                    controller.setPttTimeoutSec(s?.progress ?: 0)
                }
            },
        )

        val latLabel = v.findViewById<TextView>(R.id.xv_label_latched_timeout)
        val latSlider = v.findViewById<SeekBar>(R.id.xv_slider_latched_timeout)
        latSlider.progress = controller.latchedTimeoutSec().coerceIn(0, latSlider.max)
        latLabel.text = sliderTimeoutLabel(latSlider.progress)
        latSlider.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    s: SeekBar?,
                    p: Int,
                    fromUser: Boolean,
                ) {
                    latLabel.text = sliderTimeoutLabel(p)
                }

                override fun onStartTrackingTouch(s: SeekBar?) {}

                override fun onStopTrackingTouch(s: SeekBar?) {
                    controller.setLatchedTimeoutSec(s?.progress ?: 0)
                }
            },
        )

        wireLowLatencyMode(v)
    }

    // Low latency mode ("hot mic" internally). Shown only when a Bluetooth
    // speaker-mic / headset is the voice route (it does nothing otherwise).
    // Marked Not recommended; the ⓘ explains the trade-off.
    private fun wireLowLatencyMode(v: View) {
        val sw = v.findViewById<Switch>(R.id.xv_switch_hot_mic) ?: return
        wireCollapsible(v, R.id.xv_settings_advanced_toggle, R.id.xv_settings_advanced, "Advanced")
        fun bind() {
            sw.setOnCheckedChangeListener(null)
            sw.isChecked = controller.hotMicMode()
            sw.setOnCheckedChangeListener { _, on ->
                if (!on) {
                    controller.setHotMicMode(false)
                } else {
                    // One tap to confirm, repeating the key downsides.
                    confirmLowLatencyOn(onConfirmed = { controller.setHotMicMode(true) }, onCancelled = { bind() })
                }
            }
        }
        bind()
        val hold = com.atakmap.android.xv.audio.LowLatencyMode.holdSentence()
        v.findViewById<TextView>(R.id.xv_low_latency_summary)?.text =
            "Keeps the headset's voice link open $hold, so a press has no start-up delay. " +
            "Media stays paused and the battery drains faster all that time. " +
            "Not an open mic: nothing is sent unless you press PTT."
        v.findViewById<View>(R.id.xv_low_latency_info)?.setOnClickListener { showLowLatencyInfo() }
        renderLowLatencyVisibility(v)
    }

    private fun confirmLowLatencyOn(
        onConfirmed: () -> Unit,
        onCancelled: () -> Unit,
    ) {
        var confirmed = false
        val hold = com.atakmap.android.xv.audio.LowLatencyMode.holdSentence()
        android.app.AlertDialog
            .Builder(mapView.context)
            .setTitle("Turn on low latency mode?")
            .setMessage(
                "Your headset's voice link stays open $hold:\n" +
                    "• music and other media stay paused\n" +
                    "• many headsets hiss or whine\n" +
                    "• more battery use\n" +
                    "• some headsets show \"on a call\"\n\n" +
                    "Not an open mic: nothing is sent unless you press PTT.",
            ).setPositiveButton("Turn on") { _, _ ->
                confirmed = true
                onConfirmed()
            }.setNegativeButton("Cancel", null)
            .showXv(pluginContext)
            .setOnDismissListener { if (!confirmed) onCancelled() }
    }

    private fun renderLowLatencyVisibility(v: View) {
        v.findViewById<View>(R.id.xv_group_low_latency)?.visibility =
            if (controller.bluetoothVoiceRoute()) View.VISIBLE else View.GONE
    }

    private fun showLowLatencyInfo() {
        val hold = com.atakmap.android.xv.audio.LowLatencyMode.holdSentence()
        android.app.AlertDialog
            .Builder(mapView.context)
            .setTitle("Low latency mode — not recommended")
            .setMessage(
                "What it does\n" +
                    "Keeps your Bluetooth headset's voice link open $hold, so every press starts " +
                    "instantly instead of after the usual 0.5–1.5 s Bluetooth start-up. Only applies with a " +
                    "Bluetooth speaker-mic or headset. A phone call always takes the link first.\n\n" +
                    "Why to leave it off — the whole time the link is open:\n" +
                    "• Music and other media on the headset stay paused.\n" +
                    "• Many headsets hiss or whine.\n" +
                    "• Everything else on the headset is call quality.\n" +
                    "• More battery use on the phone and the headset.\n" +
                    "• Some headsets show \"on a call\".\n" +
                    "• Other calling apps may not get the headset until it closes.\n\n" +
                    "When it may be worth it\n" +
                    "When the first words after a quiet spell must never be clipped, and that matters " +
                    "more than the points above.\n\n" +
                    "It is not an open mic: nothing is sent unless you press PTT.",
            ).setPositiveButton("OK", null)
            .showXv(pluginContext)
    }

    // Mesh & Offline tab: server-less voice toggles + live status +
    // offline channel list. Everything here works with no TAK server.
    // Mesh voice + mission auto-channels moved off the TX/RX tab so the
    // server-less feature set has one coherent home.
    // Radio tab: configure the RF radio bridge. Every edit persists
    // immediately through the Controller; the status line is recomputed
    // by the same pure policy the main panel uses.
    // Radio tab: switch, live status and a short summary of the setup; the
    // setup itself is the full-screen flow in showRadioSetup.
    private fun wireRadioSection(v: View) {
        val sw = v.findViewById<Switch>(R.id.xv_switch_radio_bridge)
        val setupBtn = v.findViewById<Button>(R.id.xv_btn_radio_setup)
        var rendering = false

        fun render() {
            rendering = true
            val c = controller.radioBridgeConfig()
            sw.isChecked = c.enabled
            val st = RadioBridgeStatus.compute(c, controller.radioBridgeLink(), usbAudioRoutingDisabled())
            v.findViewById<TextView>(R.id.xv_settings_radio_status).text =
                if (st.visible) st.chip + "  ·  " + st.detail else "Radio bridge is off"
            v.findViewById<TextView>(R.id.xv_settings_radio_warning).apply {
                text = st.warning.orEmpty()
                visibility = if (st.warning != null) View.VISIBLE else View.GONE
            }
            val blocker = c.blocker()
            val netLine =
                c.netName.takeIf { it.isNotBlank() }?.let { net ->
                    val freq = c.channelLabel.takeIf { it.isNotBlank() }
                    "Net: $net" + if (freq != null) " · $freq" else ""
                }
            val unset = c.radioChannel.isBlank() && c.stationId.isBlank() && c.netName.isBlank()
            v.findViewById<TextView>(R.id.xv_radio_summary).text =
                if (unset) {
                    "Not set up yet. Setup takes four short steps: cable, radio, channel, transmit."
                } else {
                    listOfNotNull(
                        "Radio: " + c.service.label + (c.stationId.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                        netLine,
                        "Server channel: " + c.radioChannel.ifBlank { "not chosen" } + " (on channel ${c.radioSlot})",
                        "Transmit: " + c.service.effectiveTx(c.txMode).label,
                        blocker?.let { "Needs: $it" },
                    ).joinToString("\n")
                }
            setupBtn.text = if (unset) "Set up radio" else "Edit setup"
            rendering = false
        }

        sw.setOnCheckedChangeListener { _, on ->
            if (!rendering) {
                controller.setRadioBridgeConfig(controller.radioBridgeConfig().copy(enabled = on))
                render()
            }
        }
        setupBtn.setOnClickListener { showRadioSetup(0) }
        v.findViewById<Button>(R.id.xv_btn_radio_advanced).setOnClickListener { showRadioSetup(4) }
        radioSectionRefresh = { render() }
        render()
    }

    // Full-screen radio setup: steps 1-4 are the required flow, step 5
    // (index 4) is Advanced audio, opened straight from the summary.
    private fun showRadioSetup(startStep: Int) {
        val root = LayoutInflater.from(pluginContext).inflate(R.layout.xv_radio_setup, null)
        val dialog =
            android.app.Dialog(mapViewContext(), android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(root)
        val advancedOnly = startStep == 4
        val steps =
            listOf(R.id.xv_rs_step1, R.id.xv_rs_step2, R.id.xv_rs_step3, R.id.xv_rs_step4, R.id.xv_rs_step5)
        val last = if (advancedOnly) 4 else 3
        var step = startStep
        val repaint = wireRadioFields(root)
        val error = root.findViewById<TextView>(R.id.xv_rs_error)
        val back = root.findViewById<Button>(R.id.xv_rs_back)
        val next = root.findViewById<Button>(R.id.xv_rs_next)
        root.findViewById<Button>(R.id.xv_rs_close).apply {
            text = "‹"
            setOnClickListener { dialog.dismiss() }
        }

        fun cableLines() {
            // Asked of USB directly: the bridge link reads OFF until the bridge is switched on.
            val cableOk = radioCablePluggedIn()
            root.findViewById<TextView>(R.id.xv_rs_cable_line).text =
                if (cableOk) "✓  Cable found: USB audio" else "•  Cable not found yet. Plug in the USB audio cable."
            val routing = usbAudioRoutingDisabled()
            root.findViewById<TextView>(R.id.xv_rs_routing_line).text =
                when (routing) {
                    true -> "✓  Disable USB audio routing is on"
                    false -> "!  Turn on Disable USB audio routing, then replug the cable"
                    null -> "•  Could not check Disable USB audio routing"
                }
            root.findViewById<View>(R.id.xv_rs_open_dev).visibility = if (routing == false) View.VISIBLE else View.GONE
        }

        fun show() {
            steps.forEachIndexed { i, id -> root.findViewById<View>(id).visibility = if (i == step) View.VISIBLE else View.GONE }
            root.findViewById<TextView>(R.id.xv_rs_step_label).text = if (advancedOnly) "" else "Step ${step + 1} of 4"
            root.findViewById<TextView>(R.id.xv_rs_title).text = if (advancedOnly) "Advanced audio" else "Radio setup"
            error.visibility = View.GONE
            back.visibility = if (advancedOnly || step == 0) View.INVISIBLE else View.VISIBLE
            next.text = if (step == last) (if (advancedOnly) "Done" else "Finish") else "Next"
            if (step == 0) cableLines()
            repaint()
        }

        // What must be filled in before leaving a step, or null.
        fun missing(): String? {
            val c = controller.radioBridgeConfig()
            return when (step) {
                // Without this Android plays phone audio into the cable, which keys the radio.
                0 -> if (usbAudioRoutingDisabled() == false) "Turn on Disable USB audio routing first" else null
                1 -> if (c.meta().missingStationId) "Enter your ${c.service.stationIdLabel.lowercase()}" else null
                2 -> if (c.radioChannel.isBlank()) "Pick the server channel" else null
                else -> null
            }
        }

        back.setOnClickListener {
            if (step > 0) {
                step--
                show()
            }
        }
        next.setOnClickListener {
            val problem = missing()
            if (problem != null) {
                error.text = problem
                error.visibility = View.VISIBLE
            } else if (step < last) {
                step++
                show()
            } else {
                if (!advancedOnly) {
                    val c = controller.radioBridgeConfig()
                    if (c.blocker() == null && !c.enabled) controller.setRadioBridgeConfig(c.copy(enabled = true))
                }
                dialog.dismiss()
            }
        }
        // Keep the cable checks live while the dialog is up.
        val ticker = Handler(Looper.getMainLooper())
        val tick =
            object : Runnable {
                override fun run() {
                    if (step == 0) cableLines()
                    ticker.postDelayed(this, 1500)
                }
            }
        ticker.postDelayed(tick, 1500)
        dialog.setOnDismissListener {
            ticker.removeCallbacks(tick)
            radioSectionRefresh?.invoke()
        }
        show()
        dialog.show()
        root.findViewById<View>(R.id.xv_rs_open_dev).setOnClickListener {
            try {
                mapViewContext().startActivity(
                    android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (t: Throwable) {
                meshToast("Open Settings > Developer options on the phone.")
            }
        }
    }

    private fun radioCablePluggedIn(): Boolean {
        val usb = mapViewContext().getSystemService(Context.USB_SERVICE) as? android.hardware.usb.UsbManager ?: return false
        return usb.deviceList.values.any {
            it.vendorId == UsbAudioCable.DEFAULT_VENDOR_ID && it.productId == UsbAudioCable.DEFAULT_PRODUCT_ID
        }
    }

    // Wires the radio setup fields found in [v]; returns the function that repaints them.
    private fun wireRadioFields(v: View): () -> Unit {
        val service = v.findViewById<Spinner>(R.id.xv_spinner_radio_service)
        val klass = v.findViewById<Spinner>(R.id.xv_spinner_radio_class)
        val tone = v.findViewById<Spinner>(R.id.xv_spinner_radio_tone)
        val tx = v.findViewById<Spinner>(R.id.xv_spinner_radio_tx)
        val station = v.findViewById<EditText>(R.id.xv_edit_radio_station)
        val label = v.findViewById<EditText>(R.id.xv_edit_radio_label)
        val net = v.findViewById<EditText>(R.id.xv_edit_radio_net)
        val channelSp = v.findViewById<Spinner>(R.id.xv_spinner_radio_channel)
        val services = RadioService.entries
        var rendering = false

        fun cfg() = controller.radioBridgeConfig()

        fun update(change: (RadioBridgeConfig) -> RadioBridgeConfig) {
            if (rendering) return
            controller.setRadioBridgeConfig(change(cfg()))
        }

        fun toneChoices(c: RadioBridgeConfig): List<ToneSpec> =
            buildList {
                add(ToneSpec.None)
                ToneSpec.CTCSS_HZ.forEach { add(ToneSpec.Ctcss(it)) }
                if (c.tone is ToneSpec.Dcs) add(c.tone)
            }

        fun <T> bind(
            sp: Spinner,
            items: List<T>,
            labelOf: (T) -> String,
            selected: T,
            onPick: (T) -> Unit,
        ) {
            sp.onItemSelectedListener = null
            sp.adapter = ArrayAdapter(pluginContext, R.layout.xv_spinner_item, items.map(labelOf))
            sp.setSelection(items.indexOf(selected).coerceAtLeast(0), false)
            sp.onItemSelectedListener =
                object : android.widget.AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(
                        parent: android.widget.AdapterView<*>?,
                        view: View?,
                        position: Int,
                        id: Long,
                    ) {
                        val pick = items.getOrNull(position) ?: return
                        if (pick != selected) onPick(pick)
                    }

                    override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
                }
        }

        fun render() {
            rendering = true
            val c = cfg()
            bind(service, services, { it.code + "  " + it.label }, c.service) { pick ->
                update { it.copy(service = pick, radioClass = pick.defaultClass, txMode = pick.defaultTx) }
                render()
            }
            bind(klass, c.service.classes, { it.label }, c.radioClass) { pick ->
                update { it.copy(radioClass = pick) }
                render()
            }
            bind(tone, toneChoices(c), { it.label }, c.tone) { pick -> update { it.copy(tone = pick) } }
            val txChoices = TxMode.entries.filter { it <= c.service.maxTx }
            bind(tx, txChoices, { it.label }, c.service.effectiveTx(c.txMode)) { pick ->
                update { it.copy(txMode = pick) }
                render()
            }
            bind(
                v.findViewById<Spinner>(R.id.xv_spinner_radio_timeout),
                RadioBridgeConfig.TX_TIMEOUT_CHOICES_SEC,
                { "$it s" + if (it == RadioBridgeConfig.DEFAULT_TX_TIMEOUT_SEC) " (default)" else "" },
                c.txTimeoutSec,
            ) { pick -> update { it.copy(txTimeoutSec = pick) } }
            bind(
                v.findViewById<Spinner>(R.id.xv_spinner_radio_slot),
                listOf(1, 2),
                { "Channel $it (PTT $it)" },
                c.radioSlot,
            ) { pick -> update { it.copy(radioSlot = pick) } }
            v.findViewById<Switch>(R.id.xv_switch_radio_agc).apply {
                setOnCheckedChangeListener(null)
                isChecked = c.autoGain
                setOnCheckedChangeListener { _, on -> if (!rendering) update { it.copy(autoGain = on) } }
            }
            v.findViewById<Switch>(R.id.xv_switch_radio_nr).apply {
                setOnCheckedChangeListener(null)
                isChecked = c.noiseReduction
                setOnCheckedChangeListener { _, on -> if (!rendering) update { it.copy(noiseReduction = on) } }
            }
            bind(
                v.findViewById<Spinner>(R.id.xv_spinner_radio_rx_level),
                RadioBridgeConfig.LEVEL_CHOICES_PCT,
                { "$it%" + if (it == RadioBridgeConfig.DEFAULT_RX_LEVEL_PCT) " (default)" else "" },
                c.rxLevelPct,
            ) { pick -> update { it.copy(rxLevelPct = pick) } }
            bind(
                v.findViewById<Spinner>(R.id.xv_spinner_radio_tx_level),
                RadioBridgeConfig.LEVEL_CHOICES_PCT,
                { "$it%" + if (it == TxConditioner.DEFAULT_LEVEL_PCT) " (default)" else "" },
                c.txLevelPct,
            ) { pick -> update { it.copy(txLevelPct = pick) } }
            v.findViewById<TextView>(R.id.xv_label_radio_license).text =
                "License: " + c.service.license.label + " · " + c.service.stationIdLabel + " " +
                if (c.service.needsStationId) "required" else "optional"
            station.hint = c.service.stationIdLabel
            if (!station.hasFocus()) station.setText(c.stationId)
            if (!label.hasFocus()) label.setText(c.channelLabel)
            if (!net.hasFocus()) net.setText(c.netName)
            renderRadioChannelPicker(v, channelSp, c.radioChannel) { name -> update { it.copy(radioChannel = name) } }
            v.findViewById<TextView>(R.id.xv_label_radio_tx).text =
                if (c.service.effectiveTx(c.txMode) == TxMode.OFF) {
                    "This service is receive-only here: audio from the radio reaches the channel, nothing goes back out."
                } else {
                    "Anyone the server lets speak in this channel can key the radio. Who may speak is set by the server's permissions." +
                        if (c.service == RadioService.P97) {
                            ""
                        } else {
                            " Rules for this radio service may restrict linking a radio to other networks: check them before enabling."
                        }
                }
            v.findViewById<TextView>(R.id.xv_label_radio_station).text =
                if (c.meta().missingStationId) "Enter your ${c.service.stationIdLabel.lowercase()}" else ""
            rendering = false
        }

        fun watch(
            et: EditText,
            apply: (RadioBridgeConfig, String) -> RadioBridgeConfig,
        ) {
            et.addTextChangedListener(
                object : android.text.TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) = Unit

                    override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) = Unit

                    override fun afterTextChanged(s: android.text.Editable?) {
                        if (rendering) return
                        update { apply(it, s?.toString()?.trim().orEmpty()) }
                    }
                },
            )
            et.setOnFocusChangeListener { _, focused -> if (!focused) render() }
        }
        watch(station) { c, t -> c.copy(stationId = t) }
        watch(label) { c, t -> c.copy(channelLabel = t) }
        watch(net) { c, t -> c.copy(netName = t) }
        render()
        return { render() }
    }

    // The radio setup's channel picker: the server's channels the operator may
    // join, including the ones already on channel 1 or 2 (the pin moves them
    // as needed). The saved channel stays visible and selected even when the server is not
    // connected or no longer lists it, so a disconnect never silently
    // clears the setting.
    private fun renderRadioChannelPicker(
        v: View,
        sp: Spinner,
        saved: String,
        onPick: (String) -> Unit,
    ) {
        val unauthorized = com.atakmap.android.xv.transport.mumble.MumbleSession.ChannelInfo.Participation.UNAUTHORIZED
        val server =
            controller
                .availableChannels()
                .filter { it.participation != unauthorized && it.parentId >= 0 }
                .map { it.name }
                .sortedBy { it.lowercase() }
        val offline = server.isEmpty()
        val items = ArrayList<String>()
        items += ""
        items += server
        if (saved.isNotBlank() && server.none { it.equals(saved, ignoreCase = true) }) items += saved
        val labels =
            items.map {
                when {
                    it.isEmpty() -> "Choose a channel…"
                    it !in server -> "$it (not on server)"
                    else -> it
                }
            }
        sp.onItemSelectedListener = null
        sp.adapter = ArrayAdapter(pluginContext, R.layout.xv_spinner_item, labels)
        sp.setSelection(items.indexOfFirst { it.equals(saved, ignoreCase = true) }.coerceAtLeast(0), false)
        sp.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: android.widget.AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long,
                ) {
                    val pick = items.getOrNull(position) ?: return
                    if (!pick.equals(saved, ignoreCase = true)) onPick(pick)
                }

                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            }
        v.findViewById<TextView>(R.id.xv_label_radio_channel_note).text =
            if (offline) {
                "Connect to the server to pick from its channels. The server operator creates the radio channel."
            } else {
                "The server operator creates the radio channel; it only lists here if you may join it."
            }
    }

    // Android's "Disable USB audio routing" developer option. Needed so a
    // cable plugged into the radio does not hijack the phone's audio.
    // Null when the hidden setting cannot be read.
    private fun usbAudioRoutingDisabled(): Boolean? =
        try {
            android.provider.Settings.Secure
                .getInt(pluginContext.contentResolver, "usb_audio_automatic_routing_disabled", 0) == 1
        } catch (t: Throwable) {
            null
        }

    private fun wireMeshSection(v: View) {
        val meshSw = v.findViewById<Switch>(R.id.xv_switch_mesh_voice)
        meshSw.isChecked = controller.meshVoiceEnabled()
        meshSw.setOnCheckedChangeListener { _, on ->
            controller.setMeshVoiceEnabled(on)
            refreshMeshSection(v)
        }

        // Provisioning path 2: one-tap create. XV picks name + group +
        // key; the operator configures nothing. Flips the mesh toggle on
        // (the Controller does the same server-side), so reflect it here.
        // "+ Add channel" reveals the presets (Private / Join a plan /
        // Custom); the patch and security sections expand in place.
        wireCollapsible(v, R.id.xv_btn_mesh_add, R.id.xv_mesh_add_presets, null)
        wireCollapsible(v, R.id.xv_mesh_patch_toggle, R.id.xv_mesh_patch, "Interop patch (this device)")
        wireCollapsible(v, R.id.xv_mesh_security_toggle, R.id.xv_mesh_security, "Keys, forget, wipe")

        v.findViewById<View>(R.id.xv_btn_mesh_provision).setOnClickListener {
            val name = controller.provisionMeshChannel()
            if (name != null) {
                meshToast("Created channel “$name” — encrypted, ready. Tap Share to send it to your team.")
                meshSw.isChecked = controller.meshVoiceEnabled()
                refreshMeshSection(v)
            } else {
                meshToast("Couldn't create a channel.")
            }
        }

        // Path 3: name it yourself and (optionally) pin for interop.
        v.findViewById<View>(R.id.xv_btn_mesh_configure).setOnClickListener {
            showChannelConfigDialog(v)
        }

        v.findViewById<Button>(R.id.xv_btn_mesh_share).setOnClickListener {
            if (!controller.canShareChannelPlan()) {
                meshToast("No channels to share yet — create one first.")
            } else {
                promptSelectChannelsThenShare()
            }
        }

        v.findViewById<View>(R.id.xv_btn_mesh_import).setOnClickListener {
            promptImportChannelPlan(v)
        }

        v.findViewById<Button>(R.id.xv_btn_patch_save).setOnClickListener {
            val group = v.findViewById<android.widget.EditText>(R.id.xv_edit_patch_group).text.toString().trim()
            val port = v.findViewById<android.widget.EditText>(R.id.xv_edit_patch_port).text.toString().trim()
            val err = controller.applyPatchToCurrentChannel(group, port)
            if (err == null) {
                meshToast(
                    if (group.isEmpty()) {
                        "Interop patch cleared on the current channel."
                    } else {
                        "Interop patch applied to the current channel."
                    },
                )
                refreshMeshSection(v)
            } else {
                meshToast(err)
            }
        }

        v.findViewById<Button>(R.id.xv_btn_mesh_forget_all).setOnClickListener {
            confirmForgetAllMeshChannels(v)
        }

        v.findViewById<Button>(R.id.xv_btn_mesh_rotate_key).setOnClickListener {
            confirmRotateChannelKey(v)
        }

        v.findViewById<Button>(R.id.xv_btn_mesh_wipe).setOnClickListener {
            promptWipeMeshKeys(v)
        }

        refreshMeshSection(v)
    }

    // Toggle [bodyId] from [toggleId]. With [label], the toggle's text
    // gets a ▸ / ▾ affordance; without, it's a plain show/hide button.
    private fun wireCollapsible(
        v: View,
        toggleId: Int,
        bodyId: Int,
        label: String?,
    ) {
        val body = v.findViewById<View>(bodyId)
        val toggle = v.findViewById<TextView>(toggleId)
        toggle.setOnClickListener {
            val open = body.visibility != View.VISIBLE
            body.visibility = if (open) View.VISIBLE else View.GONE
            if (label != null) toggle.text = if (open) "$label  ▾" else "$label  ▸"
        }
    }

    // Operator "rotate key now" (#92 / #95). Single confirm — it is
    // non-destructive to the honest team (they re-key automatically),
    // its only effect on them being a momentary handover the grace
    // window covers. Guests holding only the old key fall off, which is
    // the point. Rotates the active channel; if none is active there is
    // nothing to rotate.
    private fun confirmRotateChannelKey(section: View) {
        val channel = controller.meshActiveChannelCanonical()
        if (channel == null) {
            meshToast("No active mesh channel to rotate.")
            return
        }
        // meshActiveChannelCanonical() returns the lowercase canonical
        // ("lobby" for the lobby) — surface "Lobby" to the operator while
        // the raw canonical still drives rotateChannelKeyNow below.
        val channelDisplay = MumbleTransport.lobbyLabel(channel)
        android.app.AlertDialog
            .Builder(mapView.context)
            .setTitle("Rotate key for “$channelDisplay”?")
            .setMessage(
                "Generates a fresh channel key. Everyone still trusted is re-keyed " +
                    "automatically with no interruption; anyone you shared the old key with " +
                    "(a QR or passphrase guest) is cut off. Use this after sharing a key in " +
                    "the field, or if a device or passphrase may be exposed.",
            ).setPositiveButton("Rotate now") { _, _ ->
                val issued = controller.rotateChannelKeyNow(channel)
                meshToast(
                    if (issued) {
                        "Rotated key for “$channelDisplay”."
                    } else {
                        "Couldn't rotate “$channelDisplay” (cleartext or not yet keyed)."
                    },
                )
            }.setNegativeButton("Cancel", null)
            .showXv(pluginContext)
    }

    // Mass-clear confirm. One tap, one dialog — the fast way to empty a
    // list cluttered with ad-hoc test channels. A destructive-but-common
    // action, so a single confirm (not the double-slide the key wipe uses).
    private fun confirmForgetAllMeshChannels(section: View) {
        val n = controller.shareableChannels().size
        android.app.AlertDialog
            .Builder(mapView.context)
            .setTitle(if (n > 0) "Forget all $n channel(s)?" else "Clear the channel list?")
            .setMessage(
                "Removes every stored mesh channel and key from this device. " +
                    "Channels that live on a connected server come back when it re-lists them; " +
                    "offline/ad-hoc channels are gone for good.",
            ).setPositiveButton(if (n > 0) "Forget all $n" else "Clear") { _, _ ->
                controller.forgetAllMeshChannels()
                meshToast(if (n > 0) "Forgot all channels." else "Cleared the channel list.")
                refreshMeshSection(section)
            }.setNegativeButton("Cancel", null)
            .showXv(pluginContext, destructive = true)
    }

    // Panic wipe, gated behind a *double* slide-to-confirm so it can't
    // fire on a stray tap or a single accidental drag. The operator must
    // drag the bar fully across twice; anything short snaps back. Only the
    // second completed slide calls through to the destructive wipe.
    private fun promptWipeMeshKeys(section: View) {
        val ctx = mapView.context
        val label =
            TextView(ctx).apply {
                text = "Slide to confirm (1 of 2)"
                setTextColor(pluginContext.resources.getColor(R.color.xv_text, null))
                textSize = 14f
            }
        val bar =
            android.widget.SeekBar(ctx).apply {
                max = 100
                setPadding(paddingLeft, 32, paddingRight, 32)
            }
        val container =
            android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(48, 24, 48, 8)
                addView(label)
                addView(bar)
            }
        val dialog =
            android.app.AlertDialog
                .Builder(ctx)
                .setTitle("Wipe mesh keys?")
                .setMessage("Erases every mesh channel key and setting from this device. This can't be undone.")
                .setView(container)
                .setNegativeButton("Cancel", null)
                .create()

        var stage = 0
        bar.setOnSeekBarChangeListener(
            object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    sb: android.widget.SeekBar,
                    progress: Int,
                    fromUser: Boolean,
                ) {}

                override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}

                override fun onStopTrackingTouch(sb: android.widget.SeekBar) {
                    if (sb.progress < sb.max) {
                        sb.progress = 0 // didn't reach the end — snap back
                        return
                    }
                    stage++
                    sb.progress = 0
                    if (stage >= 2) {
                        controller.wipeMeshKeys()
                        meshToast("Mesh keys wiped from this device.")
                        refreshMeshSection(section)
                        dialog.dismiss()
                    } else {
                        label.text = "Slide again to confirm (2 of 2)"
                    }
                }
            },
        )
        dialog.setOnShowListener { XvDialogStyle.apply(dialog, pluginContext, destructive = true) }
        dialog.show()
    }

    // Selective share, step 1: pick which channels go into the plan.
    // Sharing used to bundle every channel this device held a key for —
    // clumsy and a leak risk. Now the operator checks exactly the
    // channels to hand out; only those are carried. Defaults to all
    // checked (the common "share what I just made" case) but every box is
    // editable, and the plan is built from the final selection.
    private fun promptSelectChannelsThenShare() {
        val names = controller.shareableChannels()
        if (names.isEmpty()) {
            meshToast("No channels to share yet — create one first.")
            return
        }
        // Single channel: nothing to choose — go straight to teammates.
        if (names.size == 1) {
            promptPickTeammatesThenShare(names)
            return
        }

        val serverGroups = names.groupBy { controller.serverForChannel(it) ?: "Offline / ad-hoc" }
        // Sort groups: servers first (alphabetical), then Offline/ad-hoc at the end
        val sortedGroups = serverGroups.entries.sortedWith(compareBy({ it.key == "Offline / ad-hoc" }, { it.key }))

        val displayLabels = mutableListOf<String>()
        val orderedNames = mutableListOf<String>()
        for ((groupName, groupChannels) in sortedGroups) {
            val prefix = if (groupName == "Offline / ad-hoc") "" else "$groupName / "
            // Lobby first within each group, then case-insensitive alphabetical.
            val orderedGroup =
                groupChannels.sortedWith(
                    compareByDescending<String> {
                        MulticastGroupDerivation.canonicalChannelName(it) == MulticastGroupDerivation.LOBBY_CANONICAL
                    }.thenBy(String.CASE_INSENSITIVE_ORDER) { it },
                )
            for (ch in orderedGroup) {
                displayLabels.add("$prefix$ch")
                orderedNames.add(ch)
            }
        }

        val checked = BooleanArray(orderedNames.size) { true }
        android.app.AlertDialog
            .Builder(mapView.context)
            .setTitle("Share which channels?")
            .setMultiChoiceItems(displayLabels.toTypedArray(), checked) { _, which, isChecked ->
                checked[which] = isChecked
            }.setPositiveButton("Next") { _, _ ->
                val selected = orderedNames.filterIndexed { i, _ -> checked[i] }
                if (selected.isEmpty()) {
                    meshToast("Pick at least one channel to share.")
                } else {
                    promptPickTeammatesThenShare(selected)
                }
            }.setNegativeButton("Cancel", null)
            .showXv(pluginContext)
    }

    // Pick who to share with, then push a CoT nudge — no passphrase, no
    // string. Teammates come from the presence roster; "Everyone" broadcasts
    // to the whole mission. The recipient gets a Join prompt; the endpoint
    // derives locally and the key auto-exchanges. Falls back to the offline
    // QR/carrier only if the CoT dispatch can't go out.
    private fun promptPickTeammatesThenShare(selected: List<String>) {
        val targets = controller.shareTargets() // uid → callsign
        // Row 0 is "Everyone"; the rest are individual teammates.
        val labels = (listOf("Everyone") + targets.map { it.second }).toTypedArray()
        val checked = BooleanArray(labels.size) { false } // default: None checked
        android.app.AlertDialog
            .Builder(mapView.context)
            .setTitle("Share to whom?")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
                // "Everyone" and specific picks are mutually exclusive-ish:
                // choosing Everyone clears the individuals and vice-versa.
                // Kept simple — Everyone wins if checked at send time.
            }.setPositiveButton("Send") { _, _ ->
                val everyone = checked.getOrElse(0) { false }
                val targetUids =
                    if (everyone) {
                        emptyList()
                    } else {
                        targets.filterIndexed { i, _ -> checked.getOrElse(i + 1) { false } }.map { it.first }
                    }
                if (!everyone && targetUids.isEmpty()) {
                    meshToast("Pick Everyone or at least one teammate.")
                    return@setPositiveButton
                }
                if (controller.shareChannels(selected, targetUids)) {
                    meshToast("Shared ${selected.size} channel(s).")
                } else {
                    // Couldn't dispatch (no server / offline) — offer the
                    // in-person QR / carrier instead.
                    meshToast("Couldn't share over the network — use offline QR.")
                    promptOfflineShare(selected)
                }
            }.setNeutralButton("Offline / QR") { _, _ -> promptOfflineShare(selected) }
            .setNegativeButton("Cancel", null)
            .showXv(pluginContext)
    }

    // Offline / other-platform fallback: the QR / carrier string. Only asks
    // for a passphrase when a selected channel carries a key (keyless plans
    // go clear). This is the exception, not the default share.
    private fun promptOfflineShare(selected: List<String>) {
        if (controller.channelPlanNeedsPassphrase(selected)) {
            promptPassphraseThenShare(selected)
        } else {
            val carrier = controller.buildChannelPlanCarrier(null, selected)
            if (carrier == null) meshToast("Nothing to share.") else showChannelPlanShareDialog(carrier)
        }
    }

    // Sets a passphrase, builds the locked plan from [selected], and hands
    // it to the Android share sheet (which surfaces Quick Share, messaging,
    // email, file — every share target the device offers). The plan
    // carries channel keys, so it is always passphrase-locked; the
    // operator passes the passphrase to the team out-of-band.
    private fun promptPassphraseThenShare(selected: List<String>) {
        // The passphrase is the only thing protecting channel KEYS in transit;
        // a 3-character passphrase is a false sense of security. Require a
        // modest minimum so a locked plan isn't trivially brute-forced.
        val minLen = 8
        val input =
            android.widget.EditText(mapView.context).apply {
                hint = "Passphrase (min $minLen chars; team enters to import)"
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        android.app.AlertDialog
            .Builder(mapView.context)
            .setTitle("Share channel plan")
            .setMessage("Set a passphrase to protect the channel keys. Share it with your team separately — they enter it when importing.")
            .setView(input)
            .setPositiveButton("Share") { _, _ ->
                val pass = input.text?.toString().orEmpty()
                if (pass.length < minLen) {
                    meshToast("Passphrase must be at least $minLen characters.")
                    return@setPositiveButton
                }
                val carrier = controller.buildChannelPlanCarrier(pass.toCharArray(), selected)
                if (carrier == null) {
                    meshToast("Nothing to share.")
                } else {
                    showChannelPlanShareDialog(carrier)
                }
            }.setNegativeButton("Cancel", null)
            .showXv(pluginContext)
    }

    // Shows the plan as a QR to scan in person, with a "Share as text"
    // fall-through to the Android share sheet (Quick Share / messaging /
    // email / file). QR rendering degrades to text-only if zxing isn't
    // on the runtime classpath.
    private fun showChannelPlanShareDialog(carrier: String) {
        val ctx = mapView.context
        val density = ctx.resources.displayMetrics.density
        fun dp(n: Int) = (n * density).toInt()
        val builder = android.app.AlertDialog.Builder(ctx).setTitle("Share channel plan")
        val bmp = qrBitmapOrNull(carrier, dp(260))
        if (bmp != null) {
            val image =
                android.widget.ImageView(ctx).apply {
                    setImageBitmap(bmp)
                    adjustViewBounds = true
                }
            val caption =
                TextView(ctx).apply {
                    text = "Have your teammate scan this, then enter the passphrase to import. Or share it as text."
                    setTextColor(pluginContext.resources.getColor(R.color.xv_text_dim, null))
                    textSize = 12f
                    setPadding(dp(16), dp(8), dp(16), 0)
                }
            val container =
                android.widget.LinearLayout(ctx).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    gravity = android.view.Gravity.CENTER_HORIZONTAL
                    setPadding(dp(16), dp(16), dp(16), 0)
                    addView(image)
                    addView(caption)
                }
            builder.setView(container)
        } else {
            builder.setMessage("Share this channel plan with your team. They'll enter the passphrase to import it.")
        }
        builder
            .setPositiveButton("Share as text…") { _, _ -> shareText(carrier) }
            .setNegativeButton("Close", null)
            .showXv(pluginContext)
    }

    // BitMatrix → Bitmap. Returns null (caller falls back to text) if
    // zxing is unavailable at runtime or encoding fails — QR never hard-
    // fails the share flow.
    private fun qrBitmapOrNull(
        text: String,
        sizePx: Int,
    ): android.graphics.Bitmap? =
        try {
            if (com.atakmap.android.xv.provisioning.QrCarrier.wouldLikelyExceedQrCapacity(text)) {
                null // too dense to scan reliably off a screen — use text
            } else {
                val matrix = com.atakmap.android.xv.provisioning.QrCarrier.encode(text, sizePx)
                val w = matrix.width
                val h = matrix.height
                val pixels = IntArray(w * h)
                for (y in 0 until h) {
                    val row = y * w
                    for (x in 0 until w) {
                        pixels[row + x] = if (matrix.get(x, y)) android.graphics.Color.BLACK else android.graphics.Color.WHITE
                    }
                }
                android.graphics.Bitmap
                    .createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
                    .apply { setPixels(pixels, 0, w, 0, 0, w, h) }
            }
        } catch (t: Throwable) {
            android.util.Log.w("XvMesh", "QR render unavailable, falling back to text: ${t.message}")
            null
        }

    private fun shareText(text: String) {
        try {
            val send =
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "TAK-XVoice channel plan")
                    putExtra(Intent.EXTRA_TEXT, text)
                }
            val chooser =
                Intent.createChooser(send, "Share channel plan").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            pluginContext.startActivity(chooser)
        } catch (t: Throwable) {
            meshToast("Couldn't open the share sheet: ${t.message}")
        }
    }

    // Paste (or receive) a plan + optional passphrase, decode, install.
    private fun promptImportChannelPlan(section: View) {
        val ctx = mapView.context
        val density = ctx.resources.displayMetrics.density
        val planField =
            android.widget.EditText(ctx).apply {
                hint = "Paste channel plan (XVCP…)"
                setSingleLine(false)
                maxLines = 4
            }
        val passField =
            android.widget.EditText(ctx).apply {
                hint = "Passphrase (if the plan is locked)"
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        val container =
            android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                val pad = (16 * density).toInt()
                setPadding(pad, pad / 2, pad, 0)
                addView(planField)
                addView(passField)
            }
        android.app.AlertDialog
            .Builder(ctx)
            .setTitle("Import channel plan")
            .setView(container)
            .setPositiveButton("Import") { _, _ ->
                val text = planField.text?.toString().orEmpty().trim()
                if (text.isEmpty()) {
                    meshToast("Nothing to import.")
                    return@setPositiveButton
                }
                val pass = passField.text?.toString().orEmpty().takeIf { it.isNotBlank() }?.toCharArray()
                try {
                    val summary = controller.importChannelPlanCarrier(text, pass)
                    meshToast("Imported $summary")
                    refreshMeshSection(section)
                } catch (t: Throwable) {
                    meshToast("Import failed: ${t.message}")
                }
            }.setNegativeButton("Cancel", null)
            .showXv(pluginContext)
    }

    private fun meshToast(msg: String) {
        try {
            android.widget.Toast
                .makeText(mapView.context, msg, android.widget.Toast.LENGTH_LONG)
                .show()
        } catch (_: Throwable) {
        }
    }

    // Copy a short string (e.g. a multicast group:port) to the system
    // clipboard so an operator can paste it out-of-band to a non-XV peer
    // for interop. Best-effort — a clipboard failure never disrupts voice.
    private fun copyToClipboard(
        label: String,
        text: String,
    ) {
        try {
            val cm =
                pluginContext.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                    as? android.content.ClipboardManager
            cm?.setPrimaryClip(android.content.ClipData.newPlainText(label, text))
        } catch (_: Throwable) {
        }
    }

    // Provisioning path 3 form: name (required) + an optional interop
    // block (pin group/port, wire format, crypto). Blank group/port keeps
    // the automatic derivation, so "name it myself" needs no address
    // entry; the interop fields exist only to match an external system.
    private fun showChannelConfigDialog(section: View, existingName: String? = null) {
        // Editing a channel with no stored override still has a real
        // config — the auto-derived default — so the form reflects it.
        val existingConfig =
            existingName?.let {
                controller.meshChannelConfig(it)
                    ?: com.atakmap.android.xv.transport.multicast.ChannelMulticastConfig.defaultFor(it)
            }
        val ctx = mapView.context
        val density = ctx.resources.displayMetrics.density
        fun dp(n: Int) = (n * density).toInt()

        fun caption(text: String) =
            TextView(ctx).apply {
                this.text = text
                setTextColor(pluginContext.resources.getColor(R.color.xv_text_dim, null))
                textSize = 11f
                setPadding(0, dp(12), 0, dp(2))
            }

        val nameField =
            android.widget.EditText(ctx).apply {
                hint = "Channel name (required)"
                setText(existingConfig?.channelName ?: "")
                if (existingName != null) isEnabled = false
                setSingleLine(true)
            }
        val groupField =
            android.widget.EditText(ctx).apply {
                hint = "Mesh group address (blank = automatic)"
                // The PRIMARY pin only. The interop patch is a separate
                // endpoint (its own dialog); prefilling it here pinned the
                // channel itself to the patch address on save.
                setText(existingConfig?.pinnedGroup ?: "")
                setSingleLine(true)
            }
        val portField =
            android.widget.EditText(ctx).apply {
                hint = "Port (blank = automatic)"
                setText(existingConfig?.pinnedPort?.toString() ?: "")
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                setSingleLine(true)
            }

        // Read-only echo of the group:port the entered name resolves to.
        // With blank group/port the address is auto-derived and operators
        // never otherwise see it; surfacing it (with a copy button) is the
        // whole point — a non-XV peer (OpenManet / legacy VX) can't run our
        // derivation, so they need the literal address to hand-match.
        val derivedView =
            TextView(ctx).apply {
                setTextColor(pluginContext.resources.getColor(R.color.xv_accent, null))
                textSize = 13f
                typeface = android.graphics.Typeface.MONOSPACE
            }
        fun currentResolvedEndpoint(): String? {
            val g = groupField.text?.toString()?.trim().orEmpty()
            val p = portField.text?.toString()?.trim().orEmpty()
            // A manual pin overrides the derivation — echo it directly.
            if (g.isNotEmpty() && p.isNotEmpty()) return "$g:$p"
            return controller.previewEndpoint(nameField.text?.toString().orEmpty())
        }
        fun refreshDerived() {
            val ep = currentResolvedEndpoint()
            derivedView.text = ep ?: "—"
        }
        val derivedWatcher =
            object : android.text.TextWatcher {
                override fun afterTextChanged(s: android.text.Editable?) = refreshDerived()

                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}

                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            }
        nameField.addTextChangedListener(derivedWatcher)
        groupField.addTextChangedListener(derivedWatcher)
        portField.addTextChangedListener(derivedWatcher)
        val copyBtn =
            android.widget.Button(ctx).apply {
                text = "📋"
                setOnClickListener {
                    val ep = currentResolvedEndpoint()
                    if (ep != null) {
                        copyToClipboard("XV mesh group", ep)
                        meshToast("Copied $ep")
                    }
                }
            }
        val derivedRow =
            android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(
                    derivedView,
                    android.widget.LinearLayout.LayoutParams(
                        0,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f,
                    ),
                )
                addView(copyBtn)
            }
        refreshDerived()

        val container =
            android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(dp(16), dp(8), dp(16), 0)
                addView(nameField)
                addView(
                    caption(
                        "Fixed group/port (optional). Leave blank for automatic. OpenMANET interop " +
                            "is the channel's interop patch: use Interop patch… below.",
                    ),
                )
                addView(groupField)
                addView(portField)
                addView(caption("Resolved mesh group (encrypted XV traffic)"))
                addView(derivedRow)
                addView(caption("Encryption: always on (XV mesh)"))
            }

        android.app.AlertDialog
            .Builder(ctx)
            .setTitle("Configure a channel")
            .setView(android.widget.ScrollView(ctx).apply { addView(container) })
            .setPositiveButton("Save") { _, _ ->
                val err =
                    controller.saveMeshChannel(
                        name = nameField.text?.toString().orEmpty(),
                        group = groupField.text?.toString(),
                        port = portField.text?.toString(),
                        editing = existingName != null,
                    )
                if (err == null) {
                    meshToast("Channel saved.")
                    section.findViewById<Switch>(R.id.xv_switch_mesh_voice).isChecked = controller.meshVoiceEnabled()
                    refreshMeshSection(section)
                } else {
                    meshToast(err)
                }
            }.apply {
                // Offline channels edit / clear their interop patch here too
                // (server channel cards open the patch dialog directly).
                if (existingName != null) {
                    setNeutralButton("Interop patch…") { _, _ -> promptConfigureChannel(section, existingName) }
                }
            }.setNegativeButton("Cancel", null)
            .showXv(pluginContext)
    }

    // Repaints the live mesh status line + the offline channel list.
    // Called on open and whenever the mesh toggle flips.
    private fun refreshMeshSection(v: View) {
        val statusView = v.findViewById<TextView>(R.id.xv_settings_mesh_status)
        val mesh = controller.meshStatus()
        if (mesh == null) {
            statusView.text = if (controller.meshVoiceEnabled()) "Standing by - no channel joined yet" else "Mesh voice is off"
            statusView.setCompoundDrawablesRelative(null, null, null, null)
            statusView.setTextColor(pluginContext.resources.getColor(R.color.xv_text_dim, null))
        } else {
            val meshColor = meshStatusColor(mesh)
            statusView.text = mesh.label
            XvGlyphs.setLeadingIcon(statusView, R.drawable.ic_xv_mesh, dpSize = 14, tintColorRes = meshColor)
            statusView.setTextColor(
                pluginContext.resources.getColor(meshColor, null),
            )
        }

        val patchConfig = controller.meshActiveChannelPatchConfig()
        v.findViewById<android.widget.EditText>(R.id.xv_edit_patch_group).setText(patchConfig?.first ?: "")
        v.findViewById<android.widget.EditText>(R.id.xv_edit_patch_port).setText(patchConfig?.second ?: "")

        val container = v.findViewById<android.widget.LinearLayout>(R.id.xv_mesh_channel_container)
        container.removeAllViews()
        val candidates = controller.meshChannelCandidates()

        v.findViewById<Button>(R.id.xv_btn_mesh_forget_all).visibility =
            if (candidates.isEmpty()) View.GONE else View.VISIBLE

        if (candidates.isEmpty()) {
            container.addView(
                TextView(pluginContext).apply {
                    text =
                        if (controller.meshVoiceEnabled()) {
                            "No channels yet — add one below, or wait for a teammate's channel to show up."
                        } else {
                            "Turn on mesh voice to use channels without a server."
                        }
                    setTextAppearance(R.style.XV_Text_Caption)
                    val pad = (8 * pluginContext.resources.displayMetrics.density).toInt()
                    setPadding(0, pad, 0, pad)
                },
            )
            return
        }
        val serverCanon =
            controller.availableChannels().map { MulticastGroupDerivation.canonicalChannelName(it.name) }.toSet()
        val active = controller.meshActiveChannelCanonical()
        val rows =
            MeshChannelRows.build(
                candidates = candidates,
                serverCanonical = serverCanon,
                activeCanonical = active,
                configFor = { controller.meshChannelConfig(it) },
            )
        for (row in rows) container.addView(buildMeshChannelCard(v, container, row))
    }

    // One mesh channel card: name + badges, a line of context, and the
    // Off / Backup / Both segments. Tap → details; long-press an offline
    // channel → forget.
    private fun buildMeshChannelCard(
        section: View,
        parent: android.view.ViewGroup,
        row: MeshChannelRows.Row,
    ): View {
        val res = pluginContext.resources
        val card = LayoutInflater.from(pluginContext).inflate(R.layout.xv_mesh_channel_card, parent, false)
        card.findViewById<TextView>(R.id.xv_mesh_card_name).apply {
            text = MumbleTransport.lobbyLabel(row.name)
            // Mesh is system state: Bluebonnet, not the voice Honey.
            setTextColor(res.getColor(if (row.active) R.color.xv_net else R.color.xv_text, null))
        }
        card.findViewById<View>(R.id.xv_mesh_card_badge_interop).apply {
            visibility = if (row.interopLabel != null) View.VISIBLE else View.GONE
            (this as TextView).text = row.interopLabel
        }
        card.findViewById<View>(R.id.xv_mesh_card_badge_clear).visibility = if (row.hasClearLeg) View.VISIBLE else View.GONE
        card.findViewById<View>(R.id.xv_mesh_card_badge_encrypted).visibility =
            if (SlotRowPolicy.showEncryptedChip(row.hasClearLeg)) View.VISIBLE else View.GONE
        card.findViewById<TextView>(R.id.xv_mesh_card_detail).text = row.detail
        val segments =
            mapOf(
                com.atakmap.android.xv.transport.multicast.MulticastMode.OFF to R.id.xv_mesh_card_off,
                com.atakmap.android.xv.transport.multicast.MulticastMode.FAILOVER to R.id.xv_mesh_card_backup,
                com.atakmap.android.xv.transport.multicast.MulticastMode.ALWAYS to R.id.xv_mesh_card_both,
            )
        for ((mode, id) in segments) {
            val seg = card.findViewById<TextView>(id)
            val on = mode == row.mode
            seg.setBackgroundResource(if (on) R.drawable.xv_segment_on else R.drawable.xv_pill_off)
            seg.setTextColor(res.getColor(if (on) R.color.xv_bg else R.color.xv_text, null))
            seg.isSelected = on
            seg.contentDescription = "${MumbleTransport.lobbyLabel(row.name)} mesh: ${seg.text}${if (on) ", selected" else ""}"
            seg.setOnClickListener {
                expandedMeshCard = null
                if (on) refreshMeshSection(section) else setMeshChannelMode(section, row.name, mode)
            }
            // TalkBack: these TextViews act as buttons.
            seg.accessibilityDelegate =
                object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(
                        host: View,
                        info: android.view.accessibility.AccessibilityNodeInfo,
                    ) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = Button::class.java.name
                    }
                }
        }
        // Compact by default: one line with the current mode. Tap expands
        // the mode choice (one card at a time); a pick collapses it again.
        card.findViewById<TextView>(R.id.xv_mesh_card_mode).text = meshModeLabel(row.mode).uppercase()
        val expanded = com.atakmap.android.xv.transport.AutoJoinPolicy.sameChannel(expandedMeshCard, row.name)
        card.findViewById<View>(R.id.xv_mesh_card_expanded).visibility = if (expanded) View.VISIBLE else View.GONE
        card.setOnClickListener {
            expandedMeshCard = if (expanded) null else row.name
            refreshMeshSection(section)
        }
        card.findViewById<View>(R.id.xv_mesh_card_details).setOnClickListener {
            if (row.serverChannel) {
                promptConfigureChannel(section, row.name) { refreshMeshSection(section) }
            } else {
                showChannelConfigDialog(section, row.name)
            }
        }
        if (!row.serverChannel) {
            card.setOnLongClickListener {
                confirmForgetMeshChannel(section, row.name)
                true
            }
        }
        card.contentDescription =
            "${MumbleTransport.lobbyLabel(row.name)}: mesh ${meshModeLabel(row.mode)}. " +
            if (expanded) "Tap to collapse." else "Tap to change."
        return card
    }

    // The Mesh card open for editing (null = all collapsed).
    private var expandedMeshCard: String? = null

    private fun meshModeLabel(mode: com.atakmap.android.xv.transport.multicast.MulticastMode): String =
        when (mode) {
            com.atakmap.android.xv.transport.multicast.MulticastMode.OFF -> "Off"
            com.atakmap.android.xv.transport.multicast.MulticastMode.FAILOVER -> "Backup"
            com.atakmap.android.xv.transport.multicast.MulticastMode.ALWAYS -> "Both"
        }

    // Save a per-channel Off / Backup / Both choice (stored override of
    // the channel's config; the always-encrypted policy is untouched).
    private fun setMeshChannelMode(
        section: View,
        name: String,
        mode: com.atakmap.android.xv.transport.multicast.MulticastMode,
    ) {
        val existing =
            controller.meshChannelConfig(name)
                ?: com.atakmap.android.xv.transport.multicast.ChannelMulticastConfig.defaultFor(name)
        val err = controller.saveChannelConfig(existing.copy(mode = mode))
        if (err != null) meshToast(err)
        refreshMeshSection(section)
    }

    private fun confirmForgetMeshChannel(
        section: View,
        name: String,
    ) {
        android.app.AlertDialog
            .Builder(mapView.context)
            .setTitle("Forget “$name”?")
            .setMessage("Removes this channel's saved settings and key from this device. It won't affect anyone else.")
            .setPositiveButton("Forget") { _, _ ->
                controller.forgetMeshChannel(name)
                meshToast("Forgot “$name”.")
                refreshMeshSection(section)
            }.setNegativeButton("Cancel", null)
            .showXv(pluginContext, destructive = true)
    }

    private fun sliderTimeoutLabel(s: Int): String = if (s == 0) "off" else "$s s"

    // Preferences tab: TPT, output route, AINA picker.
    private fun wirePreferencesSection(v: View) {
        // Output route spinner.
        val routeSpinner = v.findViewById<Spinner>(R.id.xv_spinner_route)
        val routes = OutputRoute.entries.toList()
        routeSpinner.adapter =
            ArrayAdapter(pluginContext, R.layout.xv_spinner_item, routes.map { it.name })
        routeSpinner.setSelection(routes.indexOf(controller.outputRoute()).coerceAtLeast(0))
        routeSpinner.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    p: android.widget.AdapterView<*>?,
                    v: View?,
                    pos: Int,
                    id: Long,
                ) {
                    controller.setOutputRoute(routes[pos])
                }

                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }

        // TPT spinner.
        val tptSpinner = v.findViewById<Spinner>(R.id.xv_spinner_tpt)
        val tones = TptTone.entries.toList()
        tptSpinner.adapter =
            ArrayAdapter(pluginContext, R.layout.xv_spinner_item, tones.map { it.displayName })
        tptSpinner.setSelection(tones.indexOf(controller.tptTone()).coerceAtLeast(0))
        tptSpinner.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    p: android.widget.AdapterView<*>?,
                    v: View?,
                    pos: Int,
                    id: Long,
                ) {
                    controller.setTptTone(tones[pos])
                }

                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }

        v.findViewById<Button>(R.id.xv_btn_test_tpt).setOnClickListener {
            controller.playTptPreview()
        }

        wireAinaPicker(v)
        wireEmergencyAlertPicker(v)
        wireExternalButtonPicker(v)
        wireBlePttScanButton(v)
        wireAutoConnectBtSwitch(v)
        wireSamsungActiveKeyRow(v)
        wireBtAudioOverridePicker(v)
    }

    // Speaker-mic emergency button: which ATAK alert it sends (default
    // 911), or Off. Turning it off takes two confirmations (the second
    // needs DISABLE typed) so it can't happen by a stray tap.
    private fun wireEmergencyAlertPicker(v: View) {
        val spinner = v.findViewById<android.widget.Spinner>(R.id.xv_spinner_emergency_alert) ?: return
        val values =
            com.atakmap.android.xv.emergency.EmergencyAlertSetting.CHOICES.map { it.first } +
                com.atakmap.android.xv.emergency.EmergencyAlertSetting.OFF
        val labels = com.atakmap.android.xv.emergency.EmergencyAlertSetting.CHOICES.map { it.second } + "Off — button does nothing"
        spinner.adapter = ArrayAdapter(pluginContext, R.layout.xv_spinner_item, labels)
        fun current() = values.indexOf(controller.emergencyAlert()).coerceAtLeast(0)
        fun showMapping() {
            v.findViewById<TextView>(R.id.xv_label_aina_button_map)?.text =
                pluginContext
                    .getString(R.string.xv_button_map_speaker_mic)
                    .replace("ATAK alert", com.atakmap.android.xv.emergency.EmergencyAlertSetting.label(controller.emergencyAlert()))
        }
        spinner.setSelection(current())
        showMapping()
        spinner.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    p: android.widget.AdapterView<*>?,
                    view: View?,
                    pos: Int,
                    id: Long,
                ) {
                    val choice = values[pos]
                    if (choice == controller.emergencyAlert()) return
                    if (choice == com.atakmap.android.xv.emergency.EmergencyAlertSetting.OFF) {
                        confirmDisableEmergency(
                            onConfirmed = {
                                controller.setEmergencyAlert(choice)
                                showMapping()
                            },
                            onCancelled = { spinner.setSelection(current()) },
                        )
                    } else {
                        controller.setEmergencyAlert(choice)
                        showMapping()
                    }
                }

                override fun onNothingSelected(p: android.widget.AdapterView<*>?) = Unit
            }
    }

    private fun confirmDisableEmergency(
        onConfirmed: () -> Unit,
        onCancelled: () -> Unit,
    ) {
        var confirmed = false
        val first =
            android.app.AlertDialog
                .Builder(mapView.context)
                .setTitle("Turn off the emergency button?")
                .setMessage(
                    "Pressing the speaker-mic emergency button will send NO alert. " +
                        "Only do this if the button keeps being pressed by accident.",
                ).setPositiveButton("Continue") { _, _ ->
                    confirmed = true
                    confirmDisableEmergencyTyped(onConfirmed, onCancelled)
                }.setNegativeButton("Keep it on", null)
                .showXv(pluginContext, destructive = true)
        first.setOnDismissListener { if (!confirmed) onCancelled() }
    }

    // Second step: type DISABLE.
    private fun confirmDisableEmergencyTyped(
        onConfirmed: () -> Unit,
        onCancelled: () -> Unit,
    ) {
        val field =
            android.widget.EditText(mapView.context).apply {
                hint = "Type DISABLE"
                setSingleLine(true)
            }
        var done = false
        val dialog =
            android.app.AlertDialog
                .Builder(mapView.context)
                .setTitle("Confirm: emergency button off")
                .setMessage("Type DISABLE to turn the emergency button off.")
                .setView(field)
                .setPositiveButton("Turn off") { _, _ ->
                    done = field.text.toString().trim() == "DISABLE"
                    if (done) onConfirmed()
                    val msg = if (done) "Emergency button is off" else "Not turned off — type DISABLE exactly"
                    android.widget.Toast
                        .makeText(pluginContext, msg, android.widget.Toast.LENGTH_LONG)
                        .show()
                }.setNegativeButton("Keep it on", null)
                .showXv(pluginContext, destructive = true)
        dialog.setOnDismissListener { if (!done) onCancelled() }
    }

    // BT-audio-override picker: lets the operator choose a specific
    // BT audio device (car BT, headphones) that overrides the AINA's
    // HFP audio path while keeping AINA buttons. "(none)" is the
    // default — audio follows the AINA / route preference.
    //
    // List is rebuilt every time the dropdown opens so newly-paired
    // devices show up without a plugin reload, and disappeared
    // devices drop out automatically.
    private fun wireBtAudioOverridePicker(v: View) {
        val spinner = v.findViewById<Spinner>(R.id.xv_spinner_bt_audio_override) ?: return
        rebuildBtOverrideAdapter(spinner)
        spinner.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    p: android.widget.AdapterView<*>?,
                    vw: View?,
                    pos: Int,
                    id: Long,
                ) {
                    val items = btOverrideItems
                    if (pos < 0 || pos >= items.size) return
                    val mac = items[pos].mac
                    if (mac == controller.outputBtOverrideMac()) return // no-op
                    controller.setOutputBtOverrideMac(mac)
                }

                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }
        // Refresh on tap so the list is current. Cheap (synchronous
        // call into AudioManager).
        spinner.setOnTouchListener { vw, ev ->
            if (ev.action == android.view.MotionEvent.ACTION_DOWN) {
                rebuildBtOverrideAdapter(spinner)
            }
            vw.performClick()
            false
        }
    }

    private data class BtOverrideItem(
        val mac: String?,
        val label: String,
    )

    private var btOverrideItems: List<BtOverrideItem> = emptyList()

    private fun rebuildBtOverrideAdapter(spinner: Spinner) {
        val devices = controller.availableBtOutputs()
        val items = mutableListOf<BtOverrideItem>()
        items += BtOverrideItem(mac = null, label = "Auto — follow PTT input device")
        for (d in devices) {
            val typeTag =
                when (d.type) {
                    android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "HFP"
                    android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "A2DP"
                    else -> "BT"
                }
            items += BtOverrideItem(mac = d.address, label = "${d.displayName} · $typeTag")
        }
        btOverrideItems = items
        spinner.adapter =
            ArrayAdapter(pluginContext, R.layout.xv_spinner_item, items.map { it.label })
        val current = controller.outputBtOverrideMac()
        val pos = items.indexOfFirst { it.mac == current }.coerceAtLeast(0)
        spinner.setSelection(pos)
    }

    // Builds an ArrayAdapter shared by the primary + external-button
    // pickers. Row 0 is the "no external button" sentinel; subsequent
    // rows correspond 1:1 with `devices` (so callers convert
    // spinner-pos to a device via pos-1). Unavailable rows carry a
    // trailing " · unavailable" suffix in the label AND are painted
    // dim; `isEnabled(pos)` returns false for them so a tap in the
    // dropdown popup does nothing.
    //
    // Design note (why an ArrayAdapter subclass over a "(unavailable)"
    // suffix alone): text-suffix-only picks lose in accessibility (a
    // screen reader has no way to know the row is disabled) AND in
    // touch response (an operator can still tap the row and trigger
    // a connect to a device that we already know is unreachable).
    // The custom adapter is ~20 lines of code but gives us both the
    // color + tap-guard properties the leading call-picker UIs use.
    private fun buildAinaPickerAdapter(
        devices: List<AinaDeviceInfo>,
        noneLabel: String = AINA_NONE_LABEL,
    ): ArrayAdapter<CharSequence> {
        // Resolve the BT adapter once and hand it to each row's OS-bonded
        // check instead of letting the detector re-fetch it and re-scan
        // bondedDevices per row.
        val btAdapter =
            try {
                android.bluetooth.BluetoothAdapter.getDefaultAdapter()
            } catch (_: SecurityException) {
                null
            }
        // Row 0 sentinel is always tappable/enabled.
        val entries =
            mutableListOf<PickerRow>().apply {
                add(PickerRow(label = noneLabel, available = true))
                for (d in devices) {
                    add(pickerRowFor(d, btAdapter))
                }
            }
        return object : ArrayAdapter<CharSequence>(
            pluginContext,
            R.layout.xv_spinner_item,
            entries.map { it.label },
        ) {
            override fun isEnabled(position: Int): Boolean =
                entries.getOrNull(position)?.available ?: true

            override fun getDropDownView(
                position: Int,
                convertView: View?,
                parent: android.view.ViewGroup,
            ): View {
                val view = super.getDropDownView(position, convertView, parent)
                val row = entries.getOrNull(position)
                if (view is TextView) {
                    if (row?.available == false) {
                        // Half-alpha to visually indicate "still shown,
                        // but not tappable." Follows the AOSP
                        // material picker convention for disabled
                        // items.
                        view.alpha = 0.4f
                    } else {
                        view.alpha = 1.0f
                    }
                }
                return view
            }
        }
    }

    // Builds the picker row for a single device. OS-bonded BLE_HID pucks
    // get a red "tap to fix" warning suffix; everything else gets the plain
    // label with an optional "unavailable" annotation. Extracted from
    // buildAinaPickerAdapter to keep that method's block nesting shallow.
    private fun pickerRowFor(
        d: AinaDeviceInfo,
        btAdapter: android.bluetooth.BluetoothAdapter?,
    ): PickerRow {
        if (!com.atakmap.android.xv.aina.OsBondedBleHidDetector.isOsBondedBleHid(d.mac, btAdapter)) {
            val suffix = if (d.available) "" else "  ·  unavailable"
            return PickerRow(label = d.displayLabel() + suffix, available = d.available)
        }
        val base = d.displayLabel()
        val warn = "\n[Tap to fix: Pair directly in app, not Android]"
        val s = android.text.SpannableString(base + warn)
        s.setSpan(
            android.text.style.ForegroundColorSpan(
                androidx.core.content.ContextCompat.getColor(pluginContext, R.color.xv_err),
            ),
            base.length,
            s.length,
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        s.setSpan(
            android.text.style.RelativeSizeSpan(0.85f),
            base.length,
            s.length,
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        return PickerRow(label = s, available = true, incompatible = true)
    }

    private data class PickerRow(
        val label: CharSequence,
        val available: Boolean,
        val incompatible: Boolean = false,
    )

    // Replaces the old Connect / Disconnect buttons. Lists every bonded
    // device whose name matches an AINA pattern, annotated with V1 (SPP)
    // or V2 (BLE). Selecting one connects to it via the Controller's
    // setSelectedAina(); selecting "(none)" disconnects. The selection
    // persists across launches via SharedPreferences (XvMapComponent).
    //
    // Availability rendering: rows for devices that AudioManager doesn't
    // currently list as reachable (bonded but powered off / out of
    // range) are painted dim and marked non-selectable in the dropdown
    // popup — same approach modern call-picker UIs (Meet, WhatsApp
    // Calls, the AOSP call chooser) take. The label carries a trailing
    // " · unavailable" suffix so operators reading a screenshot still
    // see the state without needing the color cue. This is snapshot-in-
    // time only: the availability info is baked into the adapter when
    // the picker opens; a mid-view BT connect won't re-color the row
    // until the operator re-opens Settings (see AinaPickerAvailabilityListener
    // wiring in [showSettings] which triggers a rebuild on ACL edges).
    private fun wireAinaPicker(v: View) {
        val spinner = v.findViewById<Spinner>(R.id.xv_spinner_aina)
        val statusLabel = v.findViewById<TextView>(R.id.xv_label_aina_status)
        val devices = controller.availableAinaDevices()
        spinner.adapter = buildAinaPickerAdapter(devices)
        val selectedMac = controller.selectedAinaMac()
        val selectedIdx =
            if (selectedMac == null) {
                0
            } else {
                (devices.indexOfFirst { it.mac.equals(selectedMac, ignoreCase = true) } + 1)
                    .coerceAtLeast(0)
            }
        spinner.setSelection(selectedIdx)
        statusLabel.text = formatAinaStatus(devices, selectedMac, controller.ainaConnectionUp())

        // Suppress the spurious onItemSelected that Android fires after
        // setAdapter / setSelection. That first fire is Android draining
        // its own queued event, NOT a user pick — but the callback runs
        // with the pos we programmatically landed on, which may or may
        // not match the operator's persisted selection depending on
        // whether the persisted MAC survived into the current devices
        // list. In the case where the persisted MAC ISN'T in devices
        // (list was refreshed while BT was momentarily missing that
        // entry, or a prior selection is now unbonded), setSelection
        // falls back to pos=0 and the spurious fire writes null back
        // to the persisted MAC. That clobbered the operator's primary
        // AINA selection 2026-07-07 and left the speakermic disconnected
        // on the next startup. Ignore the first fire per picker.
        var suppressFirstFire = true
        spinner.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    p: android.widget.AdapterView<*>?,
                    vw: View?,
                    pos: Int,
                    id: Long,
                ) {
                    if (suppressFirstFire) {
                        suppressFirstFire = false
                        return
                    }
                    val pickedMac =
                        if (pos == 0) {
                            null
                        } else {
                            devices.getOrNull(pos - 1)?.mac
                        }
                    val current = controller.selectedAinaMac()
                    if (pickedMac != current) {
                        val dev = if (pos == 0) null else devices.getOrNull(pos - 1)
                        checkAndEnforceBleHidUnbonded(
                            dev?.mac,
                            dev?.name,
                            dev?.buttonProtocol,
                            onAllowed = {
                                controller.setSelectedAina(pickedMac)
                                statusLabel.text = formatAinaStatus(devices, pickedMac, controller.ainaConnectionUp())
                            },
                            onCancel = {
                                suppressFirstFire = true
                                val currentIdx =
                                    if (current == null) {
                                        0
                                    } else {
                                        (devices.indexOfFirst { it.mac.equals(current, ignoreCase = true) } + 1).coerceAtLeast(0)
                                    }
                                p?.setSelection(currentIdx)
                            },
                        )
                    }
                }

                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }
    }

    // External-button picker. Same shape as wireAinaPicker but routes
    // through setSelectedExternalButton. The Controller's
    // availableExternalButtonDevices already filters out the primary
    // so the operator can't double-pick.
    private fun wireExternalButtonPicker(v: View) {
        val spinner = v.findViewById<Spinner>(R.id.xv_spinner_aina_secondary) ?: return
        val statusLabel = v.findViewById<TextView>(R.id.xv_label_aina_secondary_status)
        val devices = controller.availableExternalButtonDevices()
        spinner.adapter = buildAinaPickerAdapter(devices, noneLabel = SECONDARY_NONE_LABEL)

        var selectedMac = controller.selectedExternalButtonMac()

        // Mid-session auto-assign: if the operator paired a button in Android
        // Settings while ATAK was running, autoConnectExternalButton (which only
        // runs on plugin load) won't catch it. If the slot is empty and there's
        // exactly one BLE_HID puck available, auto-assign it now so they don't
        // have to manually pick it from the dropdown. Never when the
        // operator turned the slot Off or auto-connect is off.
        if (selectedMac == null && controller.externalButtonAutoAssignAllowed()) {
            val bleHidDevices = devices.filter { it.buttonProtocol == com.atakmap.android.xv.aina.AinaDeviceInfo.ButtonProtocol.BLE_HID }
            if (bleHidDevices.size == 1) {
                val autoPicked = bleHidDevices.first()
                val isBonded =
                    try {
                        val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
                        adapter?.bondedDevices?.any { it.address.equals(autoPicked.mac, ignoreCase = true) } == true
                    } catch (_: SecurityException) {
                        // Fail closed: if we can't read bond state (no
                        // BLUETOOTH_CONNECT), assume bonded and skip the
                        // auto-assign. Auto-selecting an OS-bonded puck is
                        // exactly the pairing-loop scenario this guard exists
                        // to avoid, so "unknown" must not fail open.
                        true
                    }
                if (!isBonded) {
                    controller.setSelectedExternalButton(autoPicked.mac)
                    selectedMac = autoPicked.mac
                }
            }
        }

        // If the assigned button is paired in Android Settings (OS-bonded
        // BLE_HID), surface the removal UI — an inline "Fix" button plus a
        // one-shot auto-launched dialog. Reaching this via the dropdown row
        // tap alone is impossible when the puck is already the current
        // selection (a Spinner fires no event on re-selecting the current
        // row), which is exactly the "re-added it in Android Settings"
        // case, so we drive it here off the (re)build instead.
        maybeSurfaceBondedButtonFix(v, selectedMac, devices)

        val selectedIdx =
            if (selectedMac == null) {
                0
            } else {
                (devices.indexOfFirst { it.mac.equals(selectedMac, ignoreCase = true) } + 1)
                    .coerceAtLeast(0)
            }
        spinner.setSelection(selectedIdx)
        statusLabel?.text =
            formatAinaStatus(devices, selectedMac, controller.externalButtonConnectionUp(), BUTTON_OFF_STATUS)
        // See wireAinaPicker for the same first-fire suppression rationale.
        // A spurious pos=0 fire from setAdapter/setSelection would write
        // null back to persisted-external-button and disconnect the reader.
        var suppressFirstFire = true
        spinner.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    p: android.widget.AdapterView<*>?,
                    vw: View?,
                    pos: Int,
                    id: Long,
                ) {
                    if (suppressFirstFire) {
                        suppressFirstFire = false
                        return
                    }
                    val pickedMac =
                        if (pos == 0) {
                            null
                        } else {
                            devices.getOrNull(pos - 1)?.mac
                        }
                    val current = controller.selectedExternalButtonMac()
                    if (pickedMac != current) {
                        val dev = if (pos == 0) null else devices.getOrNull(pos - 1)
                        checkAndEnforceBleHidUnbonded(
                            dev?.mac,
                            dev?.name,
                            dev?.buttonProtocol,
                            onAllowed = {
                                controller.setSelectedExternalButton(pickedMac)
                                statusLabel?.text =
                                    formatAinaStatus(
                                        devices,
                                        pickedMac,
                                        controller.externalButtonConnectionUp(),
                                        BUTTON_OFF_STATUS,
                                    )
                            },
                            onCancel = {
                                suppressFirstFire = true
                                val currentIdx =
                                    if (current == null) {
                                        0
                                    } else {
                                        (devices.indexOfFirst { it.mac.equals(current, ignoreCase = true) } + 1).coerceAtLeast(0)
                                    }
                                p?.setSelection(currentIdx)
                            },
                        )
                    }
                }

                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }
    }

    // BLE PTT discovery button. Scans for HM-10 / vendor-service PTT
    // buttons (Pryme BT-PTT-Z, PTT-Z01, similar HM-10-based hardware
    // that won't pair via the phone's system Bluetooth settings),
    // shows results in a live-updating dialog, then asks the operator
    // whether to assign the picked device to the primary or external-
    // button PTT slot. Delegates the actual connect to the Controller.
    private fun wireBlePttScanButton(v: View) {
        val btn = v.findViewById<Button>(R.id.xv_btn_scan_ble_ptt) ?: return
        btn.setOnClickListener { showBlePttScanDialog(v) }
        val removeBtn = v.findViewById<Button>(R.id.xv_btn_remove_ble_ptt) ?: return
        removeBtn.setOnClickListener { showBlePttRemoveDialog(v) }
    }

    private fun showBlePttRemoveDialog(rootView: View) {
        val devices = controller.knownBlePttDevices()
        if (devices.isEmpty()) {
            android.widget.Toast
                .makeText(
                    pluginContext,
                    "No added buttons to forget.",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            return
        }
        val labels = devices.map { "${it.name}  ·  ${it.mac}" }.toTypedArray()
        android.app.AlertDialog
            .Builder(mapView.context)
            .setTitle("Forget which button?")
            .setItems(labels) { _, which ->
                val picked = devices.getOrNull(which) ?: return@setItems
                android.app.AlertDialog
                    .Builder(mapView.context)
                    .setTitle("Forget ${picked.name}?")
                    .setMessage(
                        "This will forget ${picked.mac} and unassign it from any PTT slot. " +
                            "You can add it again later with Add a button.",
                    ).setPositiveButton("Forget") { _, _ ->
                        val err = controller.removeBlePttDevice(picked.mac)
                        android.widget.Toast
                            .makeText(
                                pluginContext,
                                err ?: "Removed ${picked.name}",
                                if (err == null) android.widget.Toast.LENGTH_SHORT else android.widget.Toast.LENGTH_LONG,
                            ).show()
                        // Rebuild the primary + external-button pickers
                        // so the removed device disappears immediately
                        // without waiting for a settings re-open.
                        wireAinaPicker(rootView)
                        wireExternalButtonPicker(rootView)
                    }.setNegativeButton("Cancel", null)
                    .showXv(pluginContext, destructive = true)
            }.setNegativeButton("Cancel", null)
            .showXv(pluginContext)
    }

    private fun showBlePttScanDialog(rootView: View) {
        val found =
            mutableListOf<com.atakmap.android.xv.aina.BlePttScanResult>()
        val labels = mutableListOf<String>()
        // simple_list_item_1 renders as a plain TextView per row — safe
        // in an AlertDialog's list slot, unlike xv_spinner_item which is
        // sized for a Spinner popup and may render as a zero-height row
        // in a dialog. Field-observed 2026-07-07: scan found PTT-Z01 in
        // the log but the dialog's rows never appeared.
        val adapter = XvDialogStyle.textAdapter(mapView.context, pluginContext, labels)

        var scanner: com.atakmap.android.xv.aina.BlePttScanner? = null

        // NOTE: AlertDialog.setMessage AND setAdapter are mutually
        // exclusive — providing setAdapter replaces the message slot
        // with the list. Encoding the "press-the-button" hint into the
        // title so the operator still sees it while the list renders.
        val dialog =
            android.app.AlertDialog
                .Builder(mapView.context)
                .setTitle("Scanning… press-and-hold the button now")
                .setAdapter(adapter) { _, which ->
                    val picked = found.getOrNull(which)
                    scanner?.stop("device picked")
                    if (picked != null) addPickedBlePttDevice(rootView, picked)
                }.setNegativeButton("Cancel") { d, _ ->
                    scanner?.stop("operator cancelled")
                    d.dismiss()
                }.create()
        dialog.setOnDismissListener {
            scanner?.stop("dialog dismissed")
        }
        dialog.setOnShowListener { XvDialogStyle.apply(dialog, pluginContext, destructive = false) }
        dialog.show()

        scanner =
            com.atakmap.android.xv.aina.BlePttScanner(
                context = pluginContext,
                onDeviceFound = { result ->
                    // De-dupe by MAC (scanner also de-dupes but the
                    // adapter would otherwise show duplicates on rapid
                    // rescans).
                    if (found.any { it.mac.equals(result.mac, ignoreCase = true) }) return@BlePttScanner
                    found.add(result)
                    labels.add(result.displayLabel())
                    adapter.notifyDataSetChanged()
                    // Update the title once at least one match lands so
                    // the operator sees "n found" instead of the
                    // scanning hint that could imply nothing arrived.
                    if (dialog.isShowing) {
                        dialog.setTitle("Found ${found.size} — pick one, or wait")
                    }
                },
                onScanEnded = { reason ->
                    if (dialog.isShowing) {
                        dialog.setTitle(
                            if (found.isEmpty()) "No BLE PTT buttons found" else "Scan complete — pick one (${found.size})",
                        )
                    }
                },
            )
        scanner.start(timeoutMs = 10_000L)
    }

    private fun addPickedBlePttDevice(
        rootView: View,
        picked: com.atakmap.android.xv.aina.BlePttScanResult,
    ) {
        val displayName = picked.name?.takeIf { it.isNotBlank() } ?: picked.mac
        val err = controller.addBlePttDevice(picked.mac, picked.name)
        val msg =
            err ?: "Added $displayName — assigned as External button."
        android.widget.Toast
            .makeText(
                pluginContext,
                msg,
                if (err == null) android.widget.Toast.LENGTH_LONG else android.widget.Toast.LENGTH_LONG,
            ).show()
        if (err == null) {
            checkAndEnforceBleHidUnbonded(
                picked.mac,
                picked.name,
                com.atakmap.android.xv.aina.AinaDeviceInfo.ButtonProtocol.BLE_HID,
                onAllowed = {
                    controller.setSelectedExternalButton(picked.mac)
                    wireAinaPicker(rootView)
                    wireExternalButtonPicker(rootView)
                },
                onCancel = {
                    wireAinaPicker(rootView)
                    wireExternalButtonPicker(rootView)
                },
            )
        }
    }

    // Shows/hides the inline "Fix this button" affordance and, on the
    // transition into the OS-bonded state, auto-launches the unpair
    // dialog once. [selectedMac] is the currently-assigned Button-input
    // device; [devices] supplies its display name.
    private fun maybeSurfaceBondedButtonFix(
        v: View,
        selectedMac: String?,
        devices: List<AinaDeviceInfo>,
    ) {
        val fixBtn = v.findViewById<Button>(R.id.xv_btn_fix_bonded_button) ?: return
        val bondedMac =
            selectedMac?.takeIf {
                com.atakmap.android.xv.aina.OsBondedBleHidDetector.isOsBondedBleHid(it)
            }
        if (bondedMac == null) {
            fixBtn.visibility = View.GONE
            lastAutoPromptedBondedButtonMac = null
            return
        }
        val name = devices.firstOrNull { it.mac.equals(bondedMac, ignoreCase = true) }?.name
        val openFixDialog = {
            checkAndEnforceBleHidUnbonded(
                bondedMac,
                name,
                com.atakmap.android.xv.aina.AinaDeviceInfo.ButtonProtocol.BLE_HID,
                onAllowed = {
                    // Reached after a successful unpair. Just refresh the
                    // picker — the puck's reader reconnects on its own once
                    // the OS finishes clearing the bond, so no in-app
                    // reconnect is needed (or reliable) here.
                    wireExternalButtonPicker(v)
                },
                onCancel = { },
            )
        }
        fixBtn.visibility = View.VISIBLE
        fixBtn.setOnClickListener { openFixDialog() }
        // Auto-launch once per transition into the bonded state (or per
        // Settings open, since detach resets the tracker) so re-adding the
        // puck in Android Settings pops the removal dialog without the
        // operator having to find the inline button.
        if (!bondedMac.equals(lastAutoPromptedBondedButtonMac, ignoreCase = true)) {
            lastAutoPromptedBondedButtonMac = bondedMac
            openFixDialog()
        }
    }

    private fun checkAndEnforceBleHidUnbonded(
        mac: String?,
        name: String?,
        protocol: com.atakmap.android.xv.aina.AinaDeviceInfo.ButtonProtocol?,
        onAllowed: () -> Unit,
        onCancel: () -> Unit,
    ) {
        if (mac == null || protocol != com.atakmap.android.xv.aina.AinaDeviceInfo.ButtonProtocol.BLE_HID) {
            onAllowed()
            return
        }
        val isBonded =
            try {
                val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
                adapter?.bondedDevices?.any { it.address.equals(mac, ignoreCase = true) } == true
            } catch (_: SecurityException) {
                // Fail closed: this guard exists to keep OS-bonded BLE_HID
                // pucks out (they cause pairing loops). If we can't read
                // bond state (no BLUETOOTH_CONNECT), treat the device as
                // bonded and surface the unpair modal rather than letting
                // it slip through. The modal's "Open Settings" / "Cancel"
                // paths give the operator an escape hatch.
                true
            }
        if (!isBonded) {
            onAllowed()
            return
        }

        val disp = name?.takeIf { it.isNotBlank() } ?: mac
        val msg =
            "This Bluetooth button ($disp) is paired in Android Settings. " +
                "This causes severe pairing loops when the button is turned off and back on.\n\n" +
                "Removing it will unpair the button from Android AND remove it from " +
                "TAK-XVoice, leaving no half-paired state. Afterward, re-add it with " +
                "\"Scan for BLE PTT device\" for a clean pairing."

        val builder = android.app.AlertDialog.Builder(mapView.context)
        builder.setTitle("Bluetooth Button Configuration Error")
        builder.setMessage(msg)
        builder.setCancelable(false)
        builder.setPositiveButton("Unpair & Remove") { _, _ ->
            var success = false
            try {
                val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
                val dev = adapter?.getRemoteDevice(mac)
                if (dev != null) {
                    val method = dev.javaClass.getMethod("removeBond")
                    success = method.invoke(dev) as? Boolean == true
                }
            } catch (e: Exception) {
                // Reflection-based removeBond() is best-effort; log the
                // cause and fall through to the manual-forget guidance
                // below rather than silently dropping it.
                android.util.Log.w(
                    "XvSettings",
                    "removeBond() reflection failed for ${com.atakmap.android.xv.aina.redactMac(mac)} — prompting manual forget",
                    e,
                )
            }
            if (success) {
                // Also drop XV's own registration + slot assignment so no
                // half-paired state remains for the reader to churn on. The
                // operator re-adds it fresh via Scan, which pairs unbonded
                // and reconnects cleanly.
                controller.removeBlePttDevice(mac)
                android.widget.Toast.makeText(
                    pluginContext,
                    "Unpaired and removed $disp. Re-add it with \"Scan for BLE PTT device\" " +
                        "once it's gone from Android Bluetooth Settings.",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
                onAllowed()
            } else {
                android.widget.Toast.makeText(
                    pluginContext,
                    "Could not unpair automatically. Tap 'Open Settings', select 'Forget', " +
                        "then remove the button here.",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
                onCancel()
            }
        }
        builder.setNeutralButton("Open Settings") { _, _ ->
            try {
                val intent = android.content.Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                pluginContext.startActivity(intent)
            } catch (_: Exception) {}
            onCancel()
        }
        builder.setNegativeButton("Cancel") { _, _ ->
            onCancel()
        }
        builder.setOnCancelListener { onCancel() }
        builder.showXv(pluginContext, destructive = true)
    }

    private fun wireAutoConnectBtSwitch(v: View) {
        val sw = v.findViewById<android.widget.Switch>(R.id.xv_switch_auto_connect_bt) ?: return
        sw.isChecked = controller.autoConnectBtEnabled()
        sw.setOnCheckedChangeListener { _, isChecked ->
            controller.setAutoConnectBtEnabled(isChecked)
        }
    }

    // Samsung ruggedized-device Active Key row. Hidden entirely on any
    // device without the key (operator direction 2026-07-10: no
    // greyed-out row on non-Samsung hardware). Samsung's own "Use
    // Active button with app" setting is the single on/off switch —
    // an app cannot assign the key — so this row only reports whether
    // the key is assigned to XV and opens Samsung's Active button
    // screen on tap. The status is re-read on every inflateSettings
    // call, so it is current after the operator returns from Samsung's
    // settings page.
    private fun wireSamsungActiveKeyRow(v: View) {
        val row = v.findViewById<View>(R.id.xv_row_samsung_active_key) ?: return
        val help = v.findViewById<View>(R.id.xv_label_samsung_active_key_help)
        val status = v.findViewById<TextView>(R.id.xv_label_samsung_active_key_status)
        if (!controller.samsungActiveKeySupported()) {
            row.visibility = View.GONE
            help?.visibility = View.GONE
            return
        }
        row.visibility = View.VISIBLE
        help?.visibility = View.VISIBLE
        status?.text = if (controller.samsungActiveKeyAssignedToXv()) "Assigned ›" else "Set up ›"
        row.setOnClickListener { controller.openSamsungActiveKeySettings() }
    }

    private fun formatAinaStatus(
        devices: List<AinaDeviceInfo>,
        mac: String?,
        connected: Boolean,
        noneText: String = "no speakermic selected",
    ): String {
        if (mac == null) return noneText
        val dev = devices.firstOrNull { it.mac.equals(mac, ignoreCase = true) }
        val name = dev?.name ?: mac
        val proto = dev?.buttonProtocol?.display
        val state = if (connected) "connected" else "disconnected"
        return if (proto.isNullOrBlank()) "$name — $state" else "$name ($proto) — $state"
    }

    // Channel selection lives on the main view's PTT cards (tap the
    // channel name → picker overlay), not under Settings. Operator
    // feedback (2026-05-11): "channels is still showing up in the menus
    // and that is really more of the server config." The Server settings
    // tab now only carries the TAK server selector + Mumble
    // Connect/Disconnect. (The former no-op wireChannelSelectors() stub
    // was removed once the transition settled.)

    private fun inflateMainAndShow() {
        // Returning to main (Back from any overlay) clears any open-picker
        // tracking so the refresh loop stops watching it. See #10.
        openPickerSlot = null
        channelListRoot = null
        // Reuse the cached main view instead of re-inflating on every Back.
        // The main view's state is 100% controller-derived (no local
        // mutable UI state worth preserving), so a repaint via refreshMain
        // is equivalent to a fresh inflate — minus the layout inflate +
        // listener re-wiring that dropped a frame on mid-tier rugged
        // hardware. Fresh inflate only when there's no cached view (first
        // show, or after disposeImpl nulled it).
        val cached = mainView
        val v =
            if (cached != null) {
                refreshMain()
                cached
            } else {
                inflateMain()
            }
        showMainDropDown(v)
        val y = mainScrollY
        (v as? android.widget.ScrollView)?.post { v.scrollTo(0, y) }
        startRefreshLoop()
    }

    // Last scroll offsets, so ◀ returns to the same place (session only).
    private var mainScrollY = 0
    private var channelListScrollY = 0

    // The compact main panel opens only as big as it needs: a third of
    // the width in landscape, and in portrait its measured content height
    // (re-fitted as rows come and go) instead of half the screen. The
    // channel list and Settings keep the larger panes.
    private fun showMainDropDown(v: View) {
        mainPaneShowing = true
        paneVisible = true
        syncMapHud()
        showDropDown(v, mainPanelLandscapeWidth(), FULL_HEIGHT, FULL_WIDTH, mainPanelPortraitHeight(v), this)
        // Coming back from Settings / the channel list ATAK keeps that
        // pane's (larger) size: re-fit once the panel is showing.
        mainPaneFraction = 0.0
        // After ATAK has attached and laid out the pane (a View.post waits
        // for attach); its open animation can swallow an earlier resize.
        v.postDelayed({ fitMainToContent(v) }, MAIN_PANEL_FIT_DELAY_MS)
    }

    // The map view's long / short sides in px: the space ATAK actually
    // lays panes into (excludes ATAK's action bar and the system bars).
    // Display metrics only until the map has been laid out.
    private fun mapSidesPx(): Pair<Int, Int> {
        val mv = mapView
        val (w, h) =
            if (mv.width > 0 && mv.height > 0) {
                mv.width to mv.height
            } else {
                pluginContext.resources.displayMetrics.let { it.widthPixels to it.heightPixels }
            }
        // An open pane shrinks the map view, so remember the longest side
        // seen (the closed map): sizing against the shrunken map would
        // read the panel as half the screen.
        mapLongSideMaxPx = maxOf(mapLongSideMaxPx, maxOf(w, h))
        return mapLongSideMaxPx to minOf(w, h)
    }

    private var mapLongSideMaxPx = 0

    private fun mainPanelPortraitHeight(v: View): Double {
        val (longSide, shortSide) = mapSidesPx()
        v.measure(
            View.MeasureSpec.makeMeasureSpec(shortSide, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        // Once on screen the content is stretched to the pane (the
        // ScrollView fills its viewport), so a measure reads the pane, not
        // the rows: use where the last visible row ends instead.
        val content = laidOutContentHeight(v) ?: v.measuredHeight
        val fraction = content / longSide.toDouble() + MAIN_PANEL_HEIGHT_SLACK
        return fraction.coerceIn(QUARTER_SCREEN, HALF_HEIGHT)
    }

    // Bottom of the last visible row (plus padding) of a laid-out main
    // panel, or null before layout.
    private fun laidOutContentHeight(v: View): Int? {
        val column = (v as? android.widget.ScrollView)?.getChildAt(0) as? android.view.ViewGroup ?: return null
        if (!column.isLaidOut) return null
        val last =
            (0 until column.childCount)
                .map { column.getChildAt(it) }
                .filter { it.visibility != View.GONE }
                .maxOfOrNull { it.bottom + ((it.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0) }
                ?: return null
        return last + column.paddingBottom + v.paddingTop + v.paddingBottom
    }

    // A third of the width, but never narrower than the rows need
    // (badge + name + member count + an 88dp PTT).
    private fun mainPanelLandscapeWidth(): Double {
        val longSide = mapSidesPx().first.toDouble()
        val floor = MAIN_PANEL_MIN_WIDTH_DP * pluginContext.resources.displayMetrics.density / longSide
        return maxOf(THIRD_WIDTH, floor).coerceAtMost(HALF_WIDTH)
    }

    companion object {
        // Slow tick — push-driven callbacks (channel join, TX/RX
        // edges, suppress changes) handle the operationally-critical
        // updates synchronously. Polling at 500ms was wasteful on
        // Surface Duo idle (constant wakeups for nothing changing);
        // 2 s is fine for slow-moving fields like reconnect countdown.
        private const val REFRESH_MS = 2_000L

        // Extra portrait height for the main panel beyond its measured
        // content: room for the in-call bar without clipping a row.
        private const val MAIN_PANEL_HEIGHT_SLACK = 0.02
        private const val MAIN_PANEL_RESIZE_STEP = 0.01
        private const val MAIN_PANEL_FIT_DELAY_MS = 400L

        // Settings tab indexes (Devices | TX/RX | Server | Mesh).
        private const val SETTINGS_TAB_SERVER = 2

        // How long a refused PTT shows its DENIED state.
        private const val DENY_FLASH_MS = 700L

        // Undo window for Swap / clearing channel 2, and how long the
        // "PTT1 → <channel>" hint shows after a swap.
        private const val UNDO_MS = 5_000L
        private const val PTT1_HINT_MS = 4_000L

        // Narrowest landscape pane that still fits a full channel row.
        private const val MAIN_PANEL_MIN_WIDTH_DP = 340.0

        // Debounce for connectivity-driven Settings-picker rebuilds. Long
        // enough to swallow the connect/disconnect churn of a BT power-
        // cycle reconnect (~0.8s observed) so the picker rebuilds once,
        // on the settled state, not per-transition.
        private const val CONNECTIVITY_REFRESH_DEBOUNCE_MS = 900L

        // openPickerSlot marker while the unified channel list is open
        // (it serves both slots, so there is no single slot to record).
        private const val CHANNEL_LIST_OPEN = -1

        // Row 0 of the Bluetooth button picker: turns the slot off.
        private const val SECONDARY_NONE_LABEL = "Off — no Bluetooth button"
        private const val BUTTON_OFF_STATUS = "off"
        private const val AINA_NONE_LABEL = "Screen-only PTT (no external button)"

        // Filled green dot — visually pops against the dim background to
        // show "audio coming in on this channel". UTF-8 only (no drawable
        // changes needed).
        private const val RX_DOT = "●"
    }
}

/** TextWatcher that only cares about the settled text (search fields). */
private class AfterTextChanged(
    private val onText: (String) -> Unit,
) : android.text.TextWatcher {
    override fun beforeTextChanged(
        s: CharSequence?,
        start: Int,
        count: Int,
        after: Int,
    ) = Unit

    override fun onTextChanged(
        s: CharSequence?,
        start: Int,
        before: Int,
        count: Int,
    ) = Unit

    override fun afterTextChanged(s: android.text.Editable?) = onText(s?.toString().orEmpty())
}
