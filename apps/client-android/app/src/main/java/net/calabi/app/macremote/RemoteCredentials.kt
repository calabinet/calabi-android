package net.calabi.app.macremote

import android.content.Context
import net.calabi.app.rdp.RdpCredentialStore
import net.calabi.app.rdp.RdpCredentials

/**
 * The remembered account of the session screen. For a Windows computer it is the one the office (RDP)
 * login keeps (port 3389), so a password is remembered once whichever way the person connects.
 */
internal class RemoteCredentials(context: Context, private val windows: Boolean) {
    private val mac = MacCredentialStore(context)
    private val rdp = RdpCredentialStore(context)

    fun load(scope: String, device: String): MacCredentials? {
        if (!windows) return mac.load(scope, device)
        val saved = rdp.load(scope, device) ?: return null
        val account = if (saved.domain.isBlank()) saved.user else saved.domain + "\\" + saved.user
        return MacCredentials(account, saved.password)
    }

    fun save(scope: String, device: String, credentials: MacCredentials) {
        if (!windows) return mac.save(scope, device, credentials)
        val account = credentials.account
        val domain = account.substringBefore('\\', "")
        val user = if (domain.isEmpty()) account else account.substringAfter('\\')
        rdp.save(scope, device, RdpCredentials(user, domain, credentials.password))
    }

    fun forget(scope: String, device: String) {
        if (windows) rdp.forget(scope, device) else mac.forget(scope, device)
    }
}
