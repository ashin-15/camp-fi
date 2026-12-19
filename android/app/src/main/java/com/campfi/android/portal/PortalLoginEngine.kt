package com.campfi.android.portal

import android.net.Network
import com.campfi.android.data.LoginResult
import com.campfi.android.data.LoginStatus
import com.campfi.android.data.ProfileCredentials
import com.campfi.android.data.WifiProfile
import com.campfi.android.data.CredentialVault
import com.campfi.android.network.AndroidProbeTransport
import com.campfi.android.network.ApprovedHostPolicy
import com.campfi.android.network.HtmlRedirectParser
import com.campfi.android.network.NetworkConnectionOpener
import com.campfi.android.network.NetworkHttpClient
import com.campfi.android.network.NetworkProbe
import com.campfi.android.network.RedirectLimitException
import com.campfi.android.network.HostNotAllowedException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

class LoginSession {
    internal var client: NetworkHttpClient? = null
    internal var adapterName: String? = null
}

class PortalLoginEngine(
    private val vault: CredentialVault,
    private val probeFactory: (Network) -> NetworkProbe = { network ->
        NetworkProbe(AndroidProbeTransport(NetworkConnectionOpener(network)))
    },
) {
    suspend fun login(profile: WifiProfile, network: Network, portalUrl: String, session: LoginSession): LoginResult = withContext(Dispatchers.IO) {
        try {
            session.client?.let { client ->
                return@withContext verify(profile, network, client, session.adapterName)
            }
            val credentials = vault.get(profile.id)
                ?: return@withContext LoginResult(LoginStatus.INVALID_CONFIGURATION, message = "Credentials are not configured.")
            if (credentials.username.isBlank() || credentials.password.isBlank() || profile.approvedHosts.isEmpty()) {
                return@withContext LoginResult(LoginStatus.INVALID_CONFIGURATION, message = "Username, password, and approved hosts are required.")
            }
            val policy = ApprovedHostPolicy(profile.approvedHosts)
            policy.requireAllowed(portalUrl)
            val client = NetworkHttpClient(network, policy, cookies = com.campfi.android.network.CookieJar(credentials.cookies))
            var response = client.get(portalUrl, followRedirects = true)
            var redirectCount = 0
            while (true) {
                val next = HtmlRedirectParser.next(response.body, response.url) ?: break
                if (redirectCount >= 3) throw RedirectLimitException()
                policy.requireAllowed(next)
                response = client.get(next, followRedirects = true)
                redirectCount += 1
            }

            if (response.statusCode !in 200..399) {
                return@withContext LoginResult(
                    LoginClassifier.fromHttpStatus(response.statusCode),
                    message = "Portal page returned HTTP ${response.statusCode}.",
                )
            }
            val adapter = PortalAdapterFactory.select(profile.adapterType, response.body, response.url)
                ?: return@withContext LoginResult(LoginStatus.UNSUPPORTED_PORTAL, message = "No configured adapter matched the portal.")
            val prepared = runCatching { adapter.prepareLogin(response.body, response.url) }.getOrElse {
                return@withContext LoginResult(LoginStatus.PARSE_ERROR, adapterName = adapter.name, message = "The portal form could not be parsed.")
            }
            session.client = client
            session.adapterName = adapter.name
            val loginResponse = adapter.submitLogin(client, prepared, credentials)
            if (loginResponse.statusCode == 401 || loginResponse.statusCode == 403) {
                return@withContext LoginResult(LoginStatus.AUTH_FAILED, adapterName = adapter.name, message = "Portal rejected the login request.")
            }
            if (loginResponse.statusCode !in 200..399) {
                return@withContext LoginResult(LoginStatus.VERIFICATION_FAILED, adapterName = adapter.name, message = "The login response was inconclusive; checking connectivity.")
            }
            verify(profile, network, client, adapter.name)
        } catch (error: CancellationException) {
            throw error
        } catch (_: HostNotAllowedException) {
            LoginResult(LoginStatus.HOST_NOT_ALLOWED, message = "The portal URL or redirect is outside the approved host list.")
        } catch (_: RedirectLimitException) {
            LoginResult(LoginStatus.REDIRECT_LIMIT_EXCEEDED, message = "The portal exceeded the redirect limit.")
        } catch (_: java.net.UnknownHostException) {
            LoginResult(if (session.client == null) LoginStatus.NETWORK_ERROR else LoginStatus.VERIFICATION_FAILED, message = "The portal host could not be reached.")
        } catch (_: java.io.IOException) {
            LoginResult(if (session.client == null) LoginStatus.NETWORK_ERROR else LoginStatus.VERIFICATION_FAILED, message = "The Wi-Fi network was unavailable during login.")
        } catch (_: SecurityException) {
            LoginResult(LoginStatus.HOST_NOT_ALLOWED, message = "The portal request was blocked by the host policy.")
        } catch (_: Exception) {
            LoginResult(LoginStatus.PROTOCOL_ERROR, message = "The portal login protocol failed.")
        }
    }

    private suspend fun verify(profile: WifiProfile, network: Network, client: NetworkHttpClient, adapterName: String?): LoginResult {
        val verification = probeFactory(network).check()
        if (verification.status != com.campfi.android.network.ConnectivityStatus.INTERNET) {
            return LoginResult(LoginStatus.VERIFICATION_FAILED, adapterName = adapterName, message = "Login may have been submitted, but network-bound internet verification is inconclusive.")
        }
        vault.updateCookies(profile.id, client.cookies.snapshot())
        return LoginResult(LoginStatus.SUCCESS, adapterName = adapterName, message = "Internet access verified through the configured Wi-Fi network.", verified = true)
    }
}

class LoginAttemptCoordinator(
    private val engine: PortalLoginEngine,
    private val history: com.campfi.android.data.LoginHistoryRepository,
    private val status: com.campfi.android.data.StatusRepository,
    private val retryPolicy: RetryPolicy = RetryPolicy(),
    private val shutdown: () -> Unit,
) {
    private val lifecycle = OneShotLifecycle(shutdown)

    suspend fun run(profile: WifiProfile, network: Network, portalUrl: String): LoginResult {
        return lifecycle.run {
            val session = LoginSession()
            val outcome = retryPolicy.execute(
                operation = { engine.login(profile, network, portalUrl, session) },
                shouldRetry = { result -> result.status == LoginStatus.NETWORK_ERROR || result.status == LoginStatus.VERIFICATION_FAILED },
            )
            val result = outcome.value.copy(attempts = outcome.attempts)
            history.record(
                com.campfi.android.data.LoginHistoryEntry(
                    timestamp = System.currentTimeMillis(),
                    profileId = profile.id,
                    ssid = profile.ssid,
                    status = result.status,
                    adapterName = result.adapterName,
                    message = result.message,
                ),
            )
            status.update(profile, result)
            result
        }
    }
}
