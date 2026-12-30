package net.calabi.app.macremote

import net.calabi.app.R

/** The session screen's texts that name the computer: each has a Windows wording. */
internal object WinStrings {
    private val WINDOWS = mapOf(
        R.string.mac_remote_account to R.string.win_remote_account,
        R.string.mac_remote_login_hint to R.string.win_remote_login_hint,
        R.string.mac_remote_connecting to R.string.win_remote_connecting,
        R.string.mac_remote_target_unavailable to R.string.win_remote_target_unavailable,
        R.string.mac_remote_unlock to R.string.win_remote_unlock,
        R.string.mac_remote_unlock_failed to R.string.win_remote_unlock_failed,
        R.string.mac_remote_locked_hint to R.string.win_remote_locked_hint,
        R.string.mac_remote_err_wrong_password to R.string.win_remote_err_wrong_password,
        R.string.mac_remote_err_refused to R.string.win_remote_err_refused,
        R.string.mac_remote_err_other_user to R.string.win_remote_err_other_user,
        R.string.mac_remote_err_busy to R.string.win_remote_err_busy,
        R.string.mac_remote_err_disconnected to R.string.win_remote_err_disconnected,
        R.string.mac_remote_audio_not_muted to R.string.win_remote_audio_not_muted,
        R.string.mac_remote_audio_unsupported to R.string.win_remote_audio_unsupported,
        R.string.mac_remote_audio_failed to R.string.win_remote_audio_failed,
        R.string.mac_remote_audio_old_mac to R.string.win_remote_audio_old_mac,
        R.string.mac_remote_audio_no_decoder to R.string.win_remote_audio_no_decoder,
        R.string.mac_remote_codec_v1_hint to R.string.win_remote_codec_v1_hint,
        R.string.mac_remote_codec_unsupported_both to R.string.win_remote_codec_unsupported_both,
        R.string.mac_remote_codec_unsupported_host to R.string.win_remote_codec_unsupported_host,
        R.string.mac_remote_codec_unsupported_v1 to R.string.win_remote_codec_unsupported_v1,
    )

    fun of(windows: Boolean, id: Int): Int = if (windows) WINDOWS[id] ?: id else id
}
