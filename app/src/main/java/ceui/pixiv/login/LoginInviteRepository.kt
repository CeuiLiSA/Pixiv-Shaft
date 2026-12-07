package ceui.pixiv.login

import androidx.annotation.StringRes
import ceui.lisa.BuildConfig
import ceui.lisa.R
import ceui.pixiv.auth.AuthSessionManager
import ceui.pixiv.config.RemoteAppConfig
import ceui.pixiv.safe.auth.SessionProvider
import ceui.pixiv.shaftapi.LoginInviteMeResponse
import ceui.pixiv.shaftapi.LoginInviteRedeemReq
import ceui.pixiv.shaftapi.LoginInviteRedeemResponse
import ceui.pixiv.shaftapi.LoginInviteValidateReq
import ceui.pixiv.shaftapi.Nana7miPlan
import ceui.pixiv.shaftapi.PixshaftApi
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import retrofit2.Response
import java.io.IOException
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

data class ValidatedInviteCode(
    val code: String,
    val plan: String,
    val days: Int,
)

data class RedeemedInviteCode(
    val code: String,
    val plan: String,
    val days: Int,
    val entryType: String,
    val grantedUntil: Long,
    val remotePlan: Nana7miPlan?,
)

data class MyInviteStats(
    val total: Int,
    val login: Int,
    val signup: Int,
)

data class MyInviteBound(
    val code: String,
    val inviterUid: Long?,
    val entryType: String,
    val plan: String,
    val days: Int,
    val grantedUntil: Long,
    val redeemedAt: Long,
)

data class MyInviteRecord(
    val uid: Long,
    val name: String?,
    val entryType: String,
    val plan: String,
    val days: Int,
    val redeemedAt: Long,
)

data class MyInviteState(
    val uid: Long,
    val code: String,
    val disabled: Boolean,
    val plan: String,
    val days: Int,
    val stats: MyInviteStats,
    val bound: MyInviteBound?,
    val records: List<MyInviteRecord>,
    val totalRecords: Int,
    val hasMore: Boolean,
)

data class LoginInviteError(
    val code: String?,
    @param:StringRes val messageRes: Int,
    /**
     * true 表示业务终态拒绝（如已绑定、自邀、码不存在/停用/过期/用尽、更高档位），
     * 重试无意义；false 表示网络/401/429/5xx 等临时故障，允许稍后重试。
     */
    val terminal: Boolean,
)

sealed interface LoginInviteResult<out T> {
    data class Success<T>(val value: T) : LoginInviteResult<T>
    data class Failure(val error: LoginInviteError) : LoginInviteResult<Nothing>
}

@Singleton
class LoginInviteRepository internal constructor(
    private val api: () -> PixshaftApi,
    private val sessionProviderFor: (Long) -> SessionProvider,
    private val updatePlan: (Long, Nana7miPlan) -> Unit,
    private val flavorProvider: () -> String,
) {
    @Inject
    constructor(
        pixshaftApiProvider: Provider<PixshaftApi>,
        remoteAppConfig: RemoteAppConfig,
    ) : this(
        api = { pixshaftApiProvider.get() },
        sessionProviderFor = { uid -> AuthSessionManager.forAccount(uid) },
        updatePlan = { uid, plan -> remoteAppConfig.updateNana7miPlan(uid, plan) },
        flavorProvider = { BuildConfig.FLAVOR },
    )

    private val gson = Gson()

    suspend fun validate(rawCode: String): LoginInviteResult<ValidatedInviteCode> {
        val code = normalizeLoginInviteCode(rawCode)
            ?: return LoginInviteResult.Failure(
                LoginInviteError("bad_code", R.string.login_invite_error_bad_code, terminal = true),
            )
        return when (
            val res = call { api().validateLoginInviteCode(flavorProvider(), LoginInviteValidateReq(code)) }
        ) {
            is LoginInviteResult.Failure -> res
            is LoginInviteResult.Success -> {
                val body = res.value
                if (body.valid != true) {
                    LoginInviteResult.Failure(
                        LoginInviteError(
                            body.error,
                            messageFor(body.error),
                            terminal = isTerminalCode(body.error),
                        ),
                    )
                } else {
                    LoginInviteResult.Success(
                        ValidatedInviteCode(
                            code = body.code?.takeIf { it.isNotBlank() } ?: code,
                            plan = body.plan?.takeIf { it.isNotBlank() } ?: PendingLoginInviteStore.DEFAULT_PLAN,
                            days = (body.days ?: PendingLoginInviteStore.DEFAULT_DAYS).coerceAtLeast(1),
                        ),
                    )
                }
            }
        }
    }

    suspend fun redeem(
        uid: Long,
        code: String,
        entryType: String,
    ): LoginInviteResult<RedeemedInviteCode> {
        val normalized = normalizeLoginInviteCode(code)
            ?: return LoginInviteResult.Failure(
                LoginInviteError("bad_code", R.string.login_invite_error_bad_code, terminal = true),
            )
        if (uid <= 0L) {
            return LoginInviteResult.Failure(
                LoginInviteError("unauthorized", R.string.login_invite_error_auth, terminal = false),
            )
        }
        val cleanEntry = if (entryType == PendingLoginInviteStore.ENTRY_SIGNUP) {
            PendingLoginInviteStore.ENTRY_SIGNUP
        } else {
            PendingLoginInviteStore.ENTRY_LOGIN
        }
        val response = try {
            api().redeemLoginInviteCode(
                flavor = flavorProvider(),
                account = sessionProviderFor(uid),
                body = LoginInviteRedeemReq(code = normalized, entryType = cleanEntry, uid = uid),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: IOException) {
            return LoginInviteResult.Failure(
                LoginInviteError("network", R.string.login_invite_error_network, terminal = false),
            )
        } catch (_: Exception) {
            return LoginInviteResult.Failure(
                LoginInviteError(null, R.string.login_invite_error_generic, terminal = false),
            )
        }

        val body = response.body()
        if (response.isSuccessful && body != null && body.redeemed == true) {
            body.plan?.let { updatePlan(uid, it) }
            return LoginInviteResult.Success(
                RedeemedInviteCode(
                    code = body.code?.takeIf { it.isNotBlank() } ?: normalized,
                    plan = body.grantedPlan?.takeIf { it.isNotBlank() } ?: PendingLoginInviteStore.DEFAULT_PLAN,
                    days = (body.days ?: PendingLoginInviteStore.DEFAULT_DAYS).coerceAtLeast(1),
                    entryType = body.entryType ?: cleanEntry,
                    grantedUntil = body.grantedUntil ?: 0L,
                    remotePlan = body.plan,
                ),
            )
        }

        val parsed = parseErrorBody<LoginInviteRedeemResponse>(response)
        parsed?.plan?.let { updatePlan(uid, it) }
        return LoginInviteResult.Failure(errorOf(response.code(), parsed?.error))
    }

    suspend fun fetchMine(
        uid: Long,
        limit: Int = 50,
        offset: Int = 0,
    ): LoginInviteResult<MyInviteState> {
        if (uid <= 0L) {
            return LoginInviteResult.Failure(
                LoginInviteError("unauthorized", R.string.login_invite_error_auth, terminal = false),
            )
        }
        return when (
            val res = call {
                api().myLoginInviteCode(
                    flavor = flavorProvider(),
                    account = sessionProviderFor(uid),
                    limit = limit,
                    offset = offset,
                )
            }
        ) {
            is LoginInviteResult.Failure -> res
            is LoginInviteResult.Success -> {
                val dto = res.value
                val code = dto.code?.takeIf { it.isNotBlank() }
                    ?: return LoginInviteResult.Failure(
                        LoginInviteError(null, R.string.login_invite_error_generic, terminal = false),
                    )
                LoginInviteResult.Success(dto.toDomain(uid, code))
            }
        }
    }

    private fun LoginInviteMeResponse.toDomain(fallbackUid: Long, resolvedCode: String): MyInviteState {
        val resolvedBound = bound?.code?.takeIf { it.isNotBlank() }?.let { boundCode ->
            MyInviteBound(
                code = boundCode,
                inviterUid = bound.inviterUid?.takeIf { it > 0L },
                entryType = bound.entryType ?: PendingLoginInviteStore.ENTRY_LOGIN,
                plan = bound.plan?.takeIf { it.isNotBlank() } ?: PendingLoginInviteStore.DEFAULT_PLAN,
                days = (bound.days ?: PendingLoginInviteStore.DEFAULT_DAYS).coerceAtLeast(1),
                grantedUntil = bound.grantedUntil ?: 0L,
                redeemedAt = bound.redeemedAt ?: 0L,
            )
        }
        val resolvedRecords = records.orEmpty().mapNotNull { item ->
            val recordUid = item.uid?.takeIf { it > 0L } ?: return@mapNotNull null
            MyInviteRecord(
                uid = recordUid,
                name = item.name?.takeIf { it.isNotBlank() },
                entryType = item.entryType ?: PendingLoginInviteStore.ENTRY_LOGIN,
                plan = item.plan?.takeIf { it.isNotBlank() } ?: PendingLoginInviteStore.DEFAULT_PLAN,
                days = (item.days ?: PendingLoginInviteStore.DEFAULT_DAYS).coerceAtLeast(1),
                redeemedAt = item.redeemedAt ?: 0L,
            )
        }
        return MyInviteState(
            uid = uid ?: fallbackUid,
            code = resolvedCode,
            disabled = disabled == true,
            plan = plan?.takeIf { it.isNotBlank() } ?: PendingLoginInviteStore.DEFAULT_PLAN,
            days = (days ?: PendingLoginInviteStore.DEFAULT_DAYS).coerceAtLeast(1),
            stats = MyInviteStats(
                total = (stats?.total ?: resolvedRecords.size).coerceAtLeast(0),
                login = (stats?.login ?: 0).coerceAtLeast(0),
                signup = (stats?.signup ?: 0).coerceAtLeast(0),
            ),
            bound = resolvedBound,
            records = resolvedRecords,
            totalRecords = (totalRecords ?: resolvedRecords.size).coerceAtLeast(0),
            hasMore = hasMore == true,
        )
    }

    private suspend fun <T> call(block: suspend () -> Response<T>): LoginInviteResult<T> {
        val response = try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: IOException) {
            return LoginInviteResult.Failure(
                LoginInviteError("network", R.string.login_invite_error_network, terminal = false),
            )
        } catch (_: Exception) {
            return LoginInviteResult.Failure(
                LoginInviteError(null, R.string.login_invite_error_generic, terminal = false),
            )
        }
        val body = response.body()
        if (response.isSuccessful && body != null) {
            return LoginInviteResult.Success(body)
        }
        val parsed = parseErrorBody<ErrorEnvelope>(response)
        return LoginInviteResult.Failure(errorOf(response.code(), parsed?.error))
    }

    private inline fun <reified E> parseErrorBody(response: Response<*>): E? =
        runCatching {
            val raw = response.errorBody()?.string().orEmpty()
            if (raw.isBlank()) null else gson.fromJson(raw, E::class.java)
        }.getOrNull()

    private fun errorOf(httpCode: Int, serverCode: String?): LoginInviteError {
        if (httpCode == 401 || serverCode == "uid_forbidden") {
            return LoginInviteError(
                serverCode ?: "unauthorized",
                R.string.login_invite_error_auth,
                terminal = false,
            )
        }
        if (httpCode == 429) {
            return LoginInviteError("rate_limited", R.string.login_invite_error_rate_limited, terminal = false)
        }
        if (httpCode >= 500 || httpCode == 408 || httpCode == 425 || httpCode == 499) {
            return LoginInviteError(serverCode, R.string.login_invite_error_generic, terminal = false)
        }
        return LoginInviteError(
            code = serverCode,
            messageRes = messageFor(serverCode),
            terminal = isTerminalCode(serverCode) || httpCode in 400..499,
        )
    }

    private fun isTerminalCode(code: String?): Boolean = when (code) {
        "bad_code",
        "unknown_code",
        "code_disabled",
        "code_expired",
        "code_exhausted",
        "already_redeemed",
        "self_invite",
        "mutual_invite",
        "higher_tier_active",
        "invite_code_disabled",
        -> true
        else -> false
    }

    @StringRes
    private fun messageFor(code: String?): Int = when (code) {
        "bad_code" -> R.string.login_invite_error_bad_code
        "unknown_code" -> R.string.login_invite_error_unknown
        "code_disabled" -> R.string.login_invite_error_disabled
        "code_expired" -> R.string.login_invite_error_expired
        "code_exhausted" -> R.string.login_invite_error_exhausted
        "already_redeemed" -> R.string.login_invite_error_already_redeemed
        "self_invite" -> R.string.login_invite_error_self
        "mutual_invite" -> R.string.login_invite_error_mutual
        "higher_tier_active" -> R.string.login_invite_error_higher_tier
        "invite_code_disabled" -> R.string.login_invite_error_closed
        "rate_limited" -> R.string.login_invite_error_rate_limited
        "unauthorized", "uid_forbidden" -> R.string.login_invite_error_auth
        else -> R.string.login_invite_error_generic
    }

    private data class ErrorEnvelope(val error: String? = null)
}
