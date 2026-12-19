package com.campfi.android.service

import android.content.Context
import com.campfi.android.data.AndroidCredentialVault
import com.campfi.android.data.LoginHistoryRepository
import com.campfi.android.data.LoginResult
import com.campfi.android.data.LoginStatus
import com.campfi.android.data.ProfileRepository
import com.campfi.android.data.StatusRepository
import com.campfi.android.data.WifiProfile
import com.campfi.android.network.AndroidProbeTransport
import com.campfi.android.network.ConnectivityStatus
import com.campfi.android.network.NetworkConnectionOpener
import com.campfi.android.network.NetworkProbe
import com.campfi.android.portal.LoginAttemptCoordinator
import com.campfi.android.portal.PortalLoginEngine
import com.campfi.android.wifi.WifiIdentityResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

class LoginOperation(private val context: Context) {
    suspend fun run(ssid: String, portalUrl: String?): LoginResult {
        val profiles = ProfileRepository(context)
        val profile = profiles.findEnabledBySsid(ssid)
            ?: return LoginResult(LoginStatus.INVALID_CONFIGURATION, message = "No enabled profile matches the connection event.")
        return run(profile, portalUrl)
    }

    suspend fun run(profile: WifiProfile, portalUrl: String?): LoginResult {
        return try {
            val resolver = WifiIdentityResolver(context)
            val network = resolver.awaitTargetNetwork(profile.ssid)
                ?: return recordStatus(profile, LoginResult(LoginStatus.NETWORK_ERROR, message = "The configured Wi-Fi network could not be identified. Check Wi-Fi and location permissions."))
            val actualPortalUrl = portalUrl ?: run {
                val probe = withContext(Dispatchers.IO) {
                    NetworkProbe(AndroidProbeTransport(NetworkConnectionOpener(network))).check()
                }
                when (probe.status) {
                    ConnectivityStatus.INTERNET -> return recordStatus(
                        profile,
                        LoginResult(LoginStatus.SUCCESS, message = "Already online.", verified = true),
                    )
                    ConnectivityStatus.OFFLINE -> return recordStatus(
                        profile,
                        LoginResult(LoginStatus.NETWORK_ERROR, message = "The Wi-Fi network is offline."),
                    )
                    ConnectivityStatus.UNKNOWN -> return recordStatus(
                        profile,
                        LoginResult(LoginStatus.VERIFICATION_FAILED, message = "The connectivity check was inconclusive."),
                    )
                    ConnectivityStatus.CAPTIVE -> probe.redirectUrl?.takeIf { it.isNotBlank() }
                        ?: return recordStatus(profile, LoginResult(LoginStatus.VERIFICATION_FAILED, message = "A captive portal was detected without an actionable redirect."))
                }
            }
            val engine = PortalLoginEngine(AndroidCredentialVault(context))
            val coordinator = LoginAttemptCoordinator(
                engine = engine,
                history = LoginHistoryRepository(context),
                status = StatusRepository(context),
                shutdown = {},
            )
            coordinator.run(profile, network, actualPortalUrl)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                recordStatus(profile, LoginResult(LoginStatus.CANCELLED, message = "Login cancelled."))
            }
            throw cancelled
        }
    }

    private suspend fun recordStatus(profile: WifiProfile, result: LoginResult): LoginResult {
        StatusRepository(context).update(profile, result)
        return result
    }
}
