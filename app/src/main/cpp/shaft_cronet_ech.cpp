#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <string_view>
#include <unordered_map>
#include <vector>

#if defined(__aarch64__)
#include <android/log.h>
#include <dlfcn.h>
#include <link.h>
#endif

namespace {

constexpr const char* kLogTag = "ShaftCronetEch";

#if defined(__aarch64__)
constexpr std::uintptr_t kOffsetCryptoBufferData = 0x122eb0;
constexpr std::uintptr_t kOffsetCryptoBufferLen = 0x122ebc;
constexpr std::uintptr_t kOffsetPeekLastError = 0x47bba4;
constexpr std::uintptr_t kOffsetErrorStringN = 0x47bf9c;
constexpr std::uintptr_t kOffsetSkNum = 0x4888d8;
constexpr std::uintptr_t kOffsetSkValue = 0x4888e8;
constexpr std::uintptr_t kOffsetSetEchConfigList = 0x48a004;
constexpr std::uintptr_t kOffsetGetEchNameOverride = 0x48a0c8;
constexpr std::uintptr_t kOffsetGetRetryConfigs = 0x48a114;
constexpr std::uintptr_t kOffsetEchAccepted = 0x48a1a4;
constexpr std::uintptr_t kOffsetRunHandshake = 0x49218c;
constexpr std::uintptr_t kOffsetGetPeerCerts = 0x4992b0;
constexpr std::uintptr_t kOffsetDoHandshake = 0x49e6b4;
constexpr std::uintptr_t kOffsetGetError = 0x49f0fc;
constexpr std::uintptr_t kOffsetSetSni = 0x49fb48;
constexpr std::size_t kSslOffsetConfig = 0x8;
constexpr std::size_t kSslConfigOffsetCustomVerify = 0x30;

constexpr std::uintptr_t kOffsetTrampolineTcpSni = 0x0d0fd0;
constexpr std::uintptr_t kOffsetTrampolineQuicSni = 0x0d0fe4;
constexpr std::uintptr_t kOffsetTrampolineHandshake = 0x0d5d20;
constexpr std::uintptr_t kOffsetTrampolineRunHandshake = 0x0d4504;
constexpr std::uint32_t kExpectedTcpSniWord0 = 0xf0002b10u;
constexpr std::uint32_t kExpectedQuicSniWord0 = 0xf0002b10u;
constexpr std::uint32_t kExpectedHandshakeWord0 = 0xd0002af0u;
constexpr std::uint32_t kExpectedRunHandshakeWord0 = 0xf0002af0u;

constexpr std::uintptr_t kOffsetSlotTcpSni = 0x6332a8;
constexpr std::uintptr_t kOffsetSlotQuicSni = 0x6332b0;
constexpr std::uintptr_t kOffsetSlotHandshake = 0x6332b8;
constexpr std::uintptr_t kOffsetSlotRunHandshake = 0x6332c0;

constexpr int kSslErrorSsl = 1;
constexpr int kSslErrorWantRead = 2;
constexpr int kSslErrorWantWrite = 3;
constexpr int kSslErrorPendingSession = 11;
constexpr int kSslErrorWantPrivateKeyOp = 13;
constexpr int kSslErrorWantCertVerify = 16;

constexpr std::size_t kMaxTrackedSslEntries = 256;
constexpr std::size_t kMaxRetryConfigBytes = 16384;

using FnCryptoBufferData = const std::uint8_t* (*)(const void*);
using FnCryptoBufferLen = std::size_t (*)(const void*);
using FnPeekLastError = std::uint32_t (*)();
using FnErrorStringN = void (*)(std::uint32_t, char*, std::size_t);
using FnSkNum = std::size_t (*)(const void*);
using FnSkValue = const void* (*)(const void*, std::size_t);
using FnGetPeerCerts = const void* (*)(const void*);
using FnCustomVerify = int (*)(void*, std::uint8_t*);
using FnSetSni = int (*)(void*, const char*);
using FnRunHandshake = int (*)(void*, std::uint8_t*);
using FnDoHandshake = int (*)(void*);
using FnGetError = int (*)(void*, int);
using FnEchAccepted = int (*)(const void*);
using FnGetEchNameOverride = void (*)(const void*, const char**, std::size_t*);
using FnGetRetryConfigs = void (*)(const void*, const std::uint8_t**, std::size_t*);
using FnSetEchConfigList = int (*)(void*, const std::uint8_t*, std::size_t);

struct BoringApi {
    FnCryptoBufferData crypto_buffer_data = nullptr;
    FnCryptoBufferLen crypto_buffer_len = nullptr;
    FnPeekLastError peek_last_error = nullptr;
    FnErrorStringN error_string_n = nullptr;
    FnSkNum sk_num = nullptr;
    FnSkValue sk_value = nullptr;
    FnGetPeerCerts get_peer_certs = nullptr;
    FnSetSni set_sni = nullptr;
    FnRunHandshake run_handshake = nullptr;
    FnDoHandshake do_handshake = nullptr;
    FnGetError get_error = nullptr;
    FnEchAccepted ech_accepted = nullptr;
    FnGetEchNameOverride get_ech_name_override = nullptr;
    FnGetRetryConfigs get_retry_configs = nullptr;
    FnSetEchConfigList set_ech_config_list = nullptr;
};

JavaVM* g_jvm = nullptr;
jclass g_native_class = nullptr;
jclass g_byte_array_class = nullptr;
jmethodID g_verify_cf_method = nullptr;

BoringApi g_api{};
std::atomic<bool> g_hooks_installed{false};
std::atomic<FnCustomVerify> g_quic_orig_custom_verify{nullptr};
std::mutex g_install_mutex;

std::mutex g_config_mutex;
bool g_ech_enabled = false;
bool g_tcp_ech_enabled = false;
bool g_quic_ech_enabled = false;
std::vector<std::uint8_t> g_ech_config_list;
std::vector<std::uint8_t> g_tcp_probe_override_config_list;
std::vector<std::uint8_t> g_quic_probe_override_config_list;

struct TrackedSsl {
    std::uint8_t is_quic = 0;
    std::uint8_t ech_accepted = 0;
    std::uint8_t early_return = 0;
    std::uint8_t allow_cf_fallback_cert = 0;
    std::uint8_t saw_early_outer = 0;
    FnCustomVerify orig_custom_verify = nullptr;
    std::uint64_t seq = 0;
};

std::mutex g_track_mutex;
std::unordered_map<void*, TrackedSsl> g_tracked_ssl;
std::uint64_t g_track_seq = 0;

std::mutex g_obs_mutex;
std::uint64_t g_obs_seq = 0;
std::uint64_t g_retry_seq = 0;
std::uint64_t g_tcp_accepted_count = 0;
std::uint64_t g_tcp_rejected_count = 0;
std::uint64_t g_quic_accepted_count = 0;
std::uint64_t g_quic_rejected_count = 0;
bool g_last_is_quic = false;
bool g_last_accepted = false;
bool g_last_rejected = false;
struct RetrySlot {
    std::uint64_t seq = 0;
    std::vector<std::uint8_t> bytes;
};
RetrySlot g_quic_retry_slot;
RetrySlot g_tcp_retry_slot;
std::string g_last_ssl_error;
std::atomic<std::uint64_t> g_run_hits{0};
std::atomic<std::uint64_t> g_run_ech_hits{0};
std::atomic<std::uint32_t> g_last_hs_flags{0};
std::atomic<std::uint32_t> g_cf_verify_stage{0};
std::atomic<std::uint64_t> g_last_hs_diag{0};

bool EqualsIgnoreCaseAscii(std::string_view a, std::string_view b) {
    if (a.size() != b.size()) {
        return false;
    }
    for (std::size_t i = 0; i < a.size(); ++i) {
        if (std::tolower(static_cast<unsigned char>(a[i])) !=
            std::tolower(static_cast<unsigned char>(b[i]))) {
            return false;
        }
    }
    return true;
}

// 只接受结构自洽的 ECHConfigList（RFC 9849）：2 字节总长前缀必须匹配整体长度，
// 每条 ECHConfig 边界完整，且至少包含一条 0xfe0d 配置。避免握手失败时读出的垃圾短包
// 覆盖掉有效的 retry_configs。
bool IsPlausibleEchConfigList(const std::uint8_t* data, std::size_t len) {
    if (data == nullptr || len < 6 || len > kMaxRetryConfigBytes) {
        return false;
    }
    const std::size_t total_len = (static_cast<std::size_t>(data[0]) << 8) | data[1];
    if (total_len == 0 || total_len != len - 2) {
        return false;
    }
    std::size_t pos = 2;
    bool has_supported_entry = false;
    while (pos + 4 <= len) {
        const std::uint16_t version =
            static_cast<std::uint16_t>((static_cast<std::uint16_t>(data[pos]) << 8) | data[pos + 1]);
        const std::size_t entry_len =
            (static_cast<std::size_t>(data[pos + 2]) << 8) | data[pos + 3];
        pos += 4;
        if (entry_len == 0 || pos + entry_len > len) {
            return false;
        }
        if (version == 0xfe0d) {
            if (entry_len < 4) {
                return false;
            }
            has_supported_entry = true;
        }
        pos += entry_len;
    }
    return pos == len && has_supported_entry;
}

bool IsDirectConnectEchHost(const char* host, std::size_t len, bool is_quic) {
    if (host == nullptr || len == 0 || len > 253) {
        return false;
    }
    std::string_view sv(host, len);
    while (!sv.empty() && sv.back() == '.') {
        sv.remove_suffix(1);
    }
    static constexpr std::string_view kDirectHosts[] = {
        "app-api.pixiv.net",
        "oauth.secure.pixiv.net",
        "www.pixiv.net",
        "accounts.pixiv.net",
        "comic.pixiv.net",
        "api.fanbox.cc",
        "i.pximg.net",
    };
    for (std::string_view candidate : kDirectHosts) {
        if (EqualsIgnoreCaseAscii(sv, candidate)) {
            return true;
        }
    }
    if (!is_quic && EqualsIgnoreCaseAscii(sv, "cloudflare-ech.com")) {
        return true;
    }
    return false;
}

bool VerifyCloudflareCertViaJni(void* ssl) {
    if (ssl == nullptr || g_jvm == nullptr || g_native_class == nullptr ||
        g_byte_array_class == nullptr || g_verify_cf_method == nullptr ||
        g_api.get_peer_certs == nullptr || g_api.sk_num == nullptr ||
        g_api.sk_value == nullptr || g_api.crypto_buffer_data == nullptr ||
        g_api.crypto_buffer_len == nullptr) {
        g_cf_verify_stage.store(6u, std::memory_order_relaxed);
        return false;
    }
    const void* certs = g_api.get_peer_certs(ssl);
    if (certs == nullptr) {
        g_cf_verify_stage.store(4u, std::memory_order_relaxed);
        return false;
    }
    const std::size_t count = g_api.sk_num(certs);
    if (count == 0 || count > 16) {
        g_cf_verify_stage.store(4u, std::memory_order_relaxed);
        return false;
    }

    JNIEnv* env = nullptr;
    bool attached = false;
    const jint env_status = g_jvm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (env_status == JNI_EDETACHED) {
        if (g_jvm->AttachCurrentThread(&env, nullptr) != JNI_OK || env == nullptr) {
            g_cf_verify_stage.store(7u, std::memory_order_relaxed);
            return false;
        }
        attached = true;
    } else if (env_status != JNI_OK || env == nullptr) {
        g_cf_verify_stage.store(7u, std::memory_order_relaxed);
        return false;
    }

    bool verified = false;
    std::uint32_t fail_stage = 3u;
    jobjectArray chain_arr = env->NewObjectArray(static_cast<jsize>(count), g_byte_array_class, nullptr);
    if (chain_arr != nullptr) {
        bool all_ok = true;
        for (std::size_t i = 0; i < count; ++i) {
            const void* buf = g_api.sk_value(certs, i);
            const std::uint8_t* data = (buf != nullptr) ? g_api.crypto_buffer_data(buf) : nullptr;
            const std::size_t len = (buf != nullptr) ? g_api.crypto_buffer_len(buf) : 0;
            if (data == nullptr || len == 0 || len > 65536) {
                all_ok = false;
                fail_stage = 8u;
                break;
            }
            jbyteArray item = env->NewByteArray(static_cast<jsize>(len));
            if (item == nullptr) {
                all_ok = false;
                fail_stage = 8u;
                break;
            }
            env->SetByteArrayRegion(item, 0, static_cast<jsize>(len), reinterpret_cast<const jbyte*>(data));
            env->SetObjectArrayElement(chain_arr, static_cast<jsize>(i), item);
            env->DeleteLocalRef(item);
        }
        if (all_ok) {
            const jboolean res =
                env->CallStaticBooleanMethod(g_native_class, g_verify_cf_method, chain_arr);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                fail_stage = 9u;
            } else {
                verified = (res == JNI_TRUE);
            }
        } else if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        env->DeleteLocalRef(chain_arr);
    } else {
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        fail_stage = 8u;
    }

    if (attached) {
        g_jvm->DetachCurrentThread();
    }
    if (!verified) {
        g_cf_verify_stage.store(fail_stage, std::memory_order_relaxed);
    }
    return verified;
}

// ECH 被服务端拒绝时，Cloudflare 会用外层 SNI（cloudflare-ech.com）的兜底证书继续握手。
// 正常 QUIC 路径同样需要放行这张兜底证书，BoringSSL 才能把 ECH_REJECTED 和 retry_configs
// 吐给上层；只接受系统根证书链可信且 SAN 匹配 cloudflare-ech.com 的证书。
int HookQuicEchVerify(void* ssl, std::uint8_t* out_alert) {
    FnCustomVerify orig = nullptr;
    bool allow_cf = false;
    {
        std::lock_guard<std::mutex> lock(g_track_mutex);
        auto it = g_tracked_ssl.find(ssl);
        if (it != g_tracked_ssl.end()) {
            orig = it->second.orig_custom_verify;
            allow_cf = (it->second.allow_cf_fallback_cert != 0);
        }
    }
    if (orig == nullptr) {
        orig = g_quic_orig_custom_verify.load(std::memory_order_acquire);
    }
    const int res = (orig != nullptr) ? orig(ssl, out_alert) : 1;
    if (res != 1 || !allow_cf) {
        return res;
    }
    // 仅在 BoringSSL 明确处于 ECH 被拒分支且外层回落域名为 cloudflare-ech.com 时
    // 放行兜底证书：BoringSSL 在此校验完成后会无条件以 SSL_R_ECH_REJECTED 终止握手，
    // 绝不会用兜底证书发送任何应用层数据。
    if (g_api.get_ech_name_override == nullptr) {
        return 1;
    }
    const char* override_name = nullptr;
    std::size_t override_len = 0;
    g_api.get_ech_name_override(ssl, &override_name, &override_len);
    if (override_name == nullptr ||
        !EqualsIgnoreCaseAscii(std::string_view(override_name, override_len), "cloudflare-ech.com")) {
        return 1;
    }
    if (VerifyCloudflareCertViaJni(ssl)) {
        g_cf_verify_stage.store(2u, std::memory_order_relaxed);
        __android_log_print(ANDROID_LOG_INFO, kLogTag,
                            "Verified CA-trusted Cloudflare ECH fallback cert (cloudflare-ech.com)");
        return 0;  // ssl_verify_ok
    }
    return 1;  // ssl_verify_invalid
}

void TrackSslHandle(
    void* ssl,
    std::uint8_t is_quic,
    std::uint8_t allow_cf_fallback_cert,
    FnCustomVerify orig_custom_verify) {
    if (ssl == nullptr) {
        return;
    }
    std::lock_guard<std::mutex> lock(g_track_mutex);
    if (g_tracked_ssl.size() >= kMaxTrackedSslEntries &&
        g_tracked_ssl.find(ssl) == g_tracked_ssl.end()) {
        auto oldest = std::min_element(
            g_tracked_ssl.begin(), g_tracked_ssl.end(),
            [](const auto& lhs, const auto& rhs) { return lhs.second.seq < rhs.second.seq; });
        if (oldest != g_tracked_ssl.end()) {
            g_tracked_ssl.erase(oldest);
        }
    }
    g_tracked_ssl[ssl] = TrackedSsl{
        is_quic,
        0,
        0,
        allow_cf_fallback_cert,
        0,
        orig_custom_verify,
        ++g_track_seq,
    };
}

int HandleSetSni(void* ssl, const char* host, std::uint8_t is_quic) {
    if (ssl != nullptr) {
        // 清理已释放后被分配器复用同一地址的旧 SSL* 残留追踪状态，
        // 避免无关连接（如关闭 ECH 或非直连域名）误入 ECH 统计与钩子路径。
        std::lock_guard<std::mutex> lock(g_track_mutex);
        g_tracked_ssl.erase(ssl);
    }
    const int sni_ok = g_api.set_sni(ssl, host);
    if (sni_ok != 1 || ssl == nullptr || host == nullptr) {
        return sni_ok;
    }
    const std::size_t len = std::strlen(host);
    if (!IsDirectConnectEchHost(host, len, is_quic != 0)) {
        return sni_ok;
    }

    std::vector<std::uint8_t> config_copy;
    bool using_override = false;
    {
        std::lock_guard<std::mutex> lock(g_config_mutex);
        const bool path_enabled = is_quic ? g_quic_ech_enabled : g_tcp_ech_enabled;
        const auto& override_config =
            is_quic ? g_quic_probe_override_config_list : g_tcp_probe_override_config_list;
        using_override = !override_config.empty();
        const auto& selected_config = using_override ? override_config : g_ech_config_list;
        if (!g_ech_enabled || !path_enabled || selected_config.empty()) {
            return sni_ok;
        }
        config_copy = selected_config;
    }

    const int ech_ok = g_api.set_ech_config_list(ssl, config_copy.data(), config_copy.size());
    if (ech_ok == 1) {
        FnCustomVerify orig_verify = nullptr;
        std::uint8_t allow_cf = 0;
        if (is_quic) {
            auto* ssl_config = *reinterpret_cast<std::uint8_t* const*>(
                reinterpret_cast<const std::uint8_t*>(ssl) + kSslOffsetConfig);
            if (ssl_config != nullptr) {
                auto* cb_slot = reinterpret_cast<FnCustomVerify*>(
                    ssl_config + kSslConfigOffsetCustomVerify);
                if (*cb_slot != nullptr && *cb_slot != &HookQuicEchVerify) {
                    orig_verify = *cb_slot;
                    g_quic_orig_custom_verify.store(orig_verify, std::memory_order_release);
                    *cb_slot = &HookQuicEchVerify;
                    allow_cf = 1;
                    g_cf_verify_stage.store(1u, std::memory_order_relaxed);
                } else if (*cb_slot == &HookQuicEchVerify) {
                    orig_verify = g_quic_orig_custom_verify.load(std::memory_order_acquire);
                    allow_cf = (orig_verify != nullptr) ? 1 : 0;
                } else {
                    g_cf_verify_stage.store(5u, std::memory_order_relaxed);
                }
            }
        }
        TrackSslHandle(ssl, is_quic, allow_cf, orig_verify);
        __android_log_print(ANDROID_LOG_DEBUG, kLogTag,
                            "SSL_set1_ech_config_list applied (len=%zu, quic=%u, override=%u)",
                            config_copy.size(), static_cast<unsigned>(is_quic),
                            using_override ? 1u : 0u);
    } else {
        __android_log_print(ANDROID_LOG_WARN, kLogTag,
                            "SSL_set1_ech_config_list rejected config (len=%zu, quic=%u)",
                            config_copy.size(), static_cast<unsigned>(is_quic));
    }
    return sni_ok;
}

extern "C" int HookTcpSetSni(void* ssl, const char* host) {
    return HandleSetSni(ssl, host, 0);
}

extern "C" int HookQuicSetSni(void* ssl, const char* host) {
    return HandleSetSni(ssl, host, 1);
}

extern "C" int HookRunHandshake(void* hs, std::uint8_t* out_early_return) {
    const int ret = g_api.run_handshake(hs, out_early_return);
    if (ret == 1 && hs != nullptr) {
        // SSL_HANDSHAKE's first field is SSL* ssl; SSL_do_handshake frees s->s3->hs
        // right after ssl_run_handshake returns 1 (when out_early_return == 0), so capture ech_accepted before deletion.
        void* ssl = *reinterpret_cast<void* const*>(hs);
        if (ssl != nullptr) {
            const std::uint8_t early =
                (out_early_return != nullptr && *out_early_return != 0) ? 1 : 0;
            bool is_tracked = false;
            std::uint8_t early_outer = 0;
            {
                std::lock_guard<std::mutex> lock(g_track_mutex);
                auto it = g_tracked_ssl.find(ssl);
                if (it != g_tracked_ssl.end()) {
                    is_tracked = true;
                    early_outer = it->second.saw_early_outer;
                }
            }
            if (is_tracked) {
                g_run_hits.fetch_add(1, std::memory_order_relaxed);
                const auto hs_flags = *reinterpret_cast<const std::uint32_t*>(
                    reinterpret_cast<const std::uint8_t*>(hs) + 0x810);
                g_last_hs_flags.store(hs_flags, std::memory_order_relaxed);
                const auto hs_max_ver = *reinterpret_cast<const std::uint16_t*>(
                    reinterpret_cast<const std::uint8_t*>(hs) + 0x1e);
                const auto* ech_outer = *reinterpret_cast<const void* const*>(
                    reinterpret_cast<const std::uint8_t*>(hs) + 0x7e8);
                const auto* ssl_cfg = *reinterpret_cast<const std::uint8_t* const*>(
                    reinterpret_cast<const std::uint8_t*>(ssl) + kSslOffsetConfig);
                const std::uint64_t cfg_len = (ssl_cfg != nullptr)
                    ? (*reinterpret_cast<const std::size_t*>(ssl_cfg + 0x118) & 0xffffu)
                    : 0u;
                const std::uint64_t grease = (ssl_cfg != nullptr)
                    ? ((*reinterpret_cast<const std::uint8_t*>(ssl_cfg + 0x125)) & 1u)
                    : 0u;
                const std::uint64_t diag = cfg_len
                    | (static_cast<std::uint64_t>(hs_max_ver) << 16)
                    | (static_cast<std::uint64_t>(ech_outer != nullptr ? 1u : 0u) << 32)
                    | (static_cast<std::uint64_t>(g_cf_verify_stage.load(std::memory_order_relaxed) & 0xffu) << 40)
                    | (grease << 48)
                    | (static_cast<std::uint64_t>(early_outer != 0 ? 1u : 0u) << 49);
                g_last_hs_diag.store(diag, std::memory_order_relaxed);
                const bool accepted = (g_api.ech_accepted(ssl) != 0);
                if (accepted) {
                    g_run_ech_hits.fetch_add(1, std::memory_order_relaxed);
                }
                std::lock_guard<std::mutex> lock(g_track_mutex);
                auto it = g_tracked_ssl.find(ssl);
                if (it != g_tracked_ssl.end()) {
                    it->second.early_return = early;
                    if (accepted) {
                        it->second.ech_accepted = 1;
                    }
                }
            }
        }
    }
    return ret;
}

extern "C" int HookDoHandshake(void* ssl) {
    bool is_tracked = false;
    {
        std::lock_guard<std::mutex> lock(g_track_mutex);
        auto it = g_tracked_ssl.find(ssl);
        if (it != g_tracked_ssl.end()) {
            it->second.early_return = 0;
            is_tracked = true;
        }
    }

    const int ret = g_api.do_handshake(ssl);
    if (!is_tracked) {
        return ret;
    }

    TrackedSsl tracked{};
    {
        std::lock_guard<std::mutex> lock(g_track_mutex);
        auto it = g_tracked_ssl.find(ssl);
        if (it == g_tracked_ssl.end()) {
            return ret;
        }
        tracked = it->second;
    }

    if (ret == 1) {
        const bool accepted = (tracked.ech_accepted != 0) || (g_api.ech_accepted(ssl) != 0);
        if (tracked.early_return != 0 && !accepted) {
            __android_log_print(ANDROID_LOG_INFO, kLogTag,
                                "SSL_do_handshake early_return=1 with ech_accepted=0 (quic=%u)",
                                static_cast<unsigned>(tracked.is_quic));
            return ret;
        }
        {
            std::lock_guard<std::mutex> obs_lock(g_obs_mutex);
            ++g_obs_seq;
            g_last_is_quic = (tracked.is_quic != 0);
            g_last_accepted = accepted;
            g_last_rejected = false;
            if (accepted) {
                if (tracked.is_quic) {
                    ++g_quic_accepted_count;
                } else {
                    ++g_tcp_accepted_count;
                }
            }
        }
        if (!accepted) {
            __android_log_print(ANDROID_LOG_WARN, kLogTag,
                                "SSL_do_handshake completed without ECH accepted (quic=%u)",
                                static_cast<unsigned>(tracked.is_quic));
        }
        {
            std::lock_guard<std::mutex> track_lock(g_track_mutex);
            g_tracked_ssl.erase(ssl);
        }
        return ret;
    }

    const int ssl_err = g_api.get_error(ssl, ret);
    const bool still_in_progress =
        ssl_err == kSslErrorWantRead ||
        ssl_err == kSslErrorWantWrite ||
        ssl_err == kSslErrorPendingSession ||
        ssl_err == kSslErrorWantPrivateKeyOp ||
        ssl_err == kSslErrorWantCertVerify;
    if (still_in_progress) {
        const auto* s3 = *reinterpret_cast<const std::uint8_t* const*>(
            reinterpret_cast<const std::uint8_t*>(ssl) + 0x30);
        const auto* hs_ptr = (s3 != nullptr)
            ? *reinterpret_cast<const std::uint8_t* const*>(s3 + 0x118)
            : nullptr;
        if (hs_ptr != nullptr &&
            *reinterpret_cast<const void* const*>(hs_ptr + 0x7e8) != nullptr) {
            std::lock_guard<std::mutex> lock(g_track_mutex);
            auto it = g_tracked_ssl.find(ssl);
            if (it != g_tracked_ssl.end()) {
                it->second.saw_early_outer = 1;
            }
        }
        return ret;
    }

    if (ssl_err == kSslErrorSsl) {
        const std::uint32_t packed_err =
            (g_api.peek_last_error != nullptr) ? g_api.peek_last_error() : 0u;
        char err_buf[256] = {0};
        char raw_err[200] = {0};
        if (packed_err != 0u && g_api.error_string_n != nullptr) {
            g_api.error_string_n(packed_err, raw_err, sizeof(raw_err));
        } else {
            std::snprintf(raw_err, sizeof(raw_err), "ssl_err=0x%08x", packed_err);
        }
        std::snprintf(err_buf, sizeof(err_buf), "%s, cfVerify=%u",
                      raw_err, static_cast<unsigned>(g_cf_verify_stage.load(std::memory_order_relaxed)));

        const std::uint8_t* retry_ptr = nullptr;
        std::size_t retry_len = 0;
        g_api.get_retry_configs(ssl, &retry_ptr, &retry_len);
        const bool has_retry_candidate =
            retry_ptr != nullptr && retry_len > 0 && retry_len <= kMaxRetryConfigBytes;
        const bool has_retry = has_retry_candidate && IsPlausibleEchConfigList(retry_ptr, retry_len);
        {
            std::lock_guard<std::mutex> obs_lock(g_obs_mutex);
            ++g_obs_seq;
            g_last_is_quic = (tracked.is_quic != 0);
            g_last_accepted = false;
            g_last_rejected = true;
            g_last_ssl_error = err_buf;
            if (tracked.is_quic) {
                ++g_quic_rejected_count;
            } else {
                ++g_tcp_rejected_count;
            }
            if (has_retry) {
                RetrySlot& slot = tracked.is_quic ? g_quic_retry_slot : g_tcp_retry_slot;
                slot.bytes.assign(retry_ptr, retry_ptr + retry_len);
                slot.seq = ++g_retry_seq;
            }
        }
        if (has_retry) {
            __android_log_print(ANDROID_LOG_INFO, kLogTag,
                                "Captured ECH retry_configs (%zu bytes, quic=%u, %s)",
                                retry_len, static_cast<unsigned>(tracked.is_quic), err_buf);
        } else if (has_retry_candidate) {
            __android_log_print(ANDROID_LOG_WARN, kLogTag,
                                "Ignored malformed ECH retry_configs (%zu bytes, quic=%u, %s)",
                                retry_len, static_cast<unsigned>(tracked.is_quic), err_buf);
        } else {
            __android_log_print(ANDROID_LOG_WARN, kLogTag,
                                "SSL_do_handshake SSL_ERROR_SSL without retry_configs (quic=%u, %s)",
                                static_cast<unsigned>(tracked.is_quic), err_buf);
        }
    }

    {
        std::lock_guard<std::mutex> track_lock(g_track_mutex);
        g_tracked_ssl.erase(ssl);
    }
    return ret;
}

std::uintptr_t FindCronetBaseAddress() {
    void* handle = dlopen("libcronet.143.0.7445.0.so", RTLD_NOLOAD | RTLD_NOW);
    if (handle != nullptr) {
        void* sym = dlsym(handle, "Cronet_Engine_Create");
        if (sym != nullptr) {
            Dl_info info{};
            if (dladdr(sym, &info) != 0 && info.dli_fbase != nullptr) {
                return reinterpret_cast<std::uintptr_t>(info.dli_fbase);
            }
        }
    }

    struct SearchState {
        std::uintptr_t base = 0;
    } state{};
    dl_iterate_phdr(
        [](struct dl_phdr_info* info, std::size_t, void* data) -> int {
            if (info == nullptr || info->dlpi_name == nullptr) {
                return 0;
            }
            std::string_view name(info->dlpi_name);
            constexpr std::string_view kTarget = "libcronet.143.0.7445.0.so";
            if (name.size() >= kTarget.size() &&
                name.compare(name.size() - kTarget.size(), kTarget.size(), kTarget) == 0) {
                reinterpret_cast<SearchState*>(data)->base = static_cast<std::uintptr_t>(info->dlpi_addr);
                return 1;
            }
            return 0;
        },
        &state);
    return state.base;
}

bool InitJniRefsLocked(JNIEnv* env, jclass clazz) {
    if (env == nullptr || clazz == nullptr) {
        return false;
    }
    if (g_jvm == nullptr) {
        if (env->GetJavaVM(&g_jvm) != JNI_OK || g_jvm == nullptr) {
            return false;
        }
    }
    if (g_native_class == nullptr) {
        jobject ref = env->NewGlobalRef(clazz);
        if (env->ExceptionCheck() || ref == nullptr) {
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
            return false;
        }
        g_native_class = reinterpret_cast<jclass>(ref);
    }
    if (g_verify_cf_method == nullptr) {
        jmethodID mid = env->GetStaticMethodID(
            clazz, "verifyCloudflareFallbackCertChain", "([[B)Z");
        if (env->ExceptionCheck() || mid == nullptr) {
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
            __android_log_print(
                ANDROID_LOG_ERROR, kLogTag,
                "Failed to resolve CronetEchNative.verifyCloudflareFallbackCertChain([[B)Z");
            return false;
        }
        g_verify_cf_method = mid;
    }
    if (g_byte_array_class == nullptr) {
        jclass local_ba = env->FindClass("[B");
        if (env->ExceptionCheck() || local_ba == nullptr) {
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
            return false;
        }
        jobject ref = env->NewGlobalRef(local_ba);
        env->DeleteLocalRef(local_ba);
        if (env->ExceptionCheck() || ref == nullptr) {
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
            return false;
        }
        g_byte_array_class = reinterpret_cast<jclass>(ref);
    }
    return true;
}

bool InstallCronetHooksInternal(JNIEnv* env, jclass clazz) {
    if (g_hooks_installed.load(std::memory_order_acquire)) {
        return true;
    }
    std::lock_guard<std::mutex> lock(g_install_mutex);
    if (g_hooks_installed.load(std::memory_order_relaxed)) {
        return true;
    }
    if (!InitJniRefsLocked(env, clazz)) {
        return false;
    }

    const std::uintptr_t base = FindCronetBaseAddress();
    if (base == 0) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "libcronet.143.0.7445.0.so not loaded yet");
        return false;
    }

    const auto w_tcp = *reinterpret_cast<const std::uint32_t*>(base + kOffsetTrampolineTcpSni);
    const auto w_quic = *reinterpret_cast<const std::uint32_t*>(base + kOffsetTrampolineQuicSni);
    const auto w_hs = *reinterpret_cast<const std::uint32_t*>(base + kOffsetTrampolineHandshake);
    const auto w_run = *reinterpret_cast<const std::uint32_t*>(base + kOffsetTrampolineRunHandshake);
    if (w_tcp != kExpectedTcpSniWord0 ||
        w_quic != kExpectedQuicSniWord0 ||
        w_hs != kExpectedHandshakeWord0 ||
        w_run != kExpectedRunHandshakeWord0) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                            "Cronet ECH trampoline check failed (tcp=0x%08x quic=0x%08x hs=0x%08x run=0x%08x)",
                            w_tcp, w_quic, w_hs, w_run);
        return false;
    }

    g_api.crypto_buffer_data = reinterpret_cast<FnCryptoBufferData>(base + kOffsetCryptoBufferData);
    g_api.crypto_buffer_len = reinterpret_cast<FnCryptoBufferLen>(base + kOffsetCryptoBufferLen);
    g_api.peek_last_error = reinterpret_cast<FnPeekLastError>(base + kOffsetPeekLastError);
    g_api.error_string_n = reinterpret_cast<FnErrorStringN>(base + kOffsetErrorStringN);
    g_api.sk_num = reinterpret_cast<FnSkNum>(base + kOffsetSkNum);
    g_api.sk_value = reinterpret_cast<FnSkValue>(base + kOffsetSkValue);
    g_api.get_peer_certs = reinterpret_cast<FnGetPeerCerts>(base + kOffsetGetPeerCerts);
    g_api.set_sni = reinterpret_cast<FnSetSni>(base + kOffsetSetSni);
    g_api.run_handshake = reinterpret_cast<FnRunHandshake>(base + kOffsetRunHandshake);
    g_api.do_handshake = reinterpret_cast<FnDoHandshake>(base + kOffsetDoHandshake);
    g_api.get_error = reinterpret_cast<FnGetError>(base + kOffsetGetError);
    g_api.ech_accepted = reinterpret_cast<FnEchAccepted>(base + kOffsetEchAccepted);
    g_api.get_ech_name_override =
        reinterpret_cast<FnGetEchNameOverride>(base + kOffsetGetEchNameOverride);
    g_api.get_retry_configs = reinterpret_cast<FnGetRetryConfigs>(base + kOffsetGetRetryConfigs);
    g_api.set_ech_config_list = reinterpret_cast<FnSetEchConfigList>(base + kOffsetSetEchConfigList);

    auto* slot_tcp_sni = reinterpret_cast<std::atomic<std::uintptr_t>*>(base + kOffsetSlotTcpSni);
    auto* slot_quic_sni = reinterpret_cast<std::atomic<std::uintptr_t>*>(base + kOffsetSlotQuicSni);
    auto* slot_handshake = reinterpret_cast<std::atomic<std::uintptr_t>*>(base + kOffsetSlotHandshake);
    auto* slot_run_handshake = reinterpret_cast<std::atomic<std::uintptr_t>*>(base + kOffsetSlotRunHandshake);

    slot_run_handshake->store(reinterpret_cast<std::uintptr_t>(&HookRunHandshake), std::memory_order_release);
    slot_tcp_sni->store(reinterpret_cast<std::uintptr_t>(&HookTcpSetSni), std::memory_order_release);
    slot_quic_sni->store(reinterpret_cast<std::uintptr_t>(&HookQuicSetSni), std::memory_order_release);
    slot_handshake->store(reinterpret_cast<std::uintptr_t>(&HookDoHandshake), std::memory_order_release);

    g_hooks_installed.store(true, std::memory_order_release);
    __android_log_print(ANDROID_LOG_INFO, kLogTag,
                        "Installed Cronet ECH hooks at base=0x%llx",
                        static_cast<unsigned long long>(base));
    return true;
}
std::vector<std::uint8_t> ReadJByteArray(JNIEnv* env, jbyteArray array) {
    std::vector<std::uint8_t> out;
    if (array == nullptr) {
        return out;
    }
    const jsize len = env->GetArrayLength(array);
    if (len > 0 && len <= static_cast<jsize>(kMaxRetryConfigBytes)) {
        out.resize(static_cast<std::size_t>(len));
        env->GetByteArrayRegion(array, 0, len, reinterpret_cast<jbyte*>(out.data()));
    }
    return out;
}
#endif

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_ceui_lisa_http_CronetEchNative_nativeInstallHooks(JNIEnv* env, jclass clazz) {
#if defined(__aarch64__)
    return InstallCronetHooksInternal(env, clazz) ? JNI_TRUE : JNI_FALSE;
#else
    (void)env;
    (void)clazz;
    return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT void JNICALL
Java_ceui_lisa_http_CronetEchNative_nativeConfigure(
    JNIEnv* env,
    jclass,
    jboolean ech_enabled,
    jboolean tcp_ech_enabled,
    jboolean quic_ech_enabled,
    jbyteArray ech_config_list) {
#if defined(__aarch64__)
    std::vector<std::uint8_t> next_config = ReadJByteArray(env, ech_config_list);
    std::lock_guard<std::mutex> lock(g_config_mutex);
    g_ech_enabled = (ech_enabled == JNI_TRUE);
    g_tcp_ech_enabled = (tcp_ech_enabled == JNI_TRUE);
    g_quic_ech_enabled = (quic_ech_enabled == JNI_TRUE);
    g_ech_config_list = std::move(next_config);
#else
    (void)env;
    (void)ech_enabled;
    (void)tcp_ech_enabled;
    (void)quic_ech_enabled;
    (void)ech_config_list;
#endif
}

extern "C" JNIEXPORT void JNICALL
Java_ceui_lisa_http_CronetEchNative_nativeSetTcpProbeConfigOverride(
    JNIEnv* env,
    jclass,
    jbyteArray ech_config_list) {
#if defined(__aarch64__)
    std::vector<std::uint8_t> next_override = ReadJByteArray(env, ech_config_list);
    std::lock_guard<std::mutex> lock(g_config_mutex);
    g_tcp_probe_override_config_list = std::move(next_override);
#else
    (void)env;
    (void)ech_config_list;
#endif
}

extern "C" JNIEXPORT void JNICALL
Java_ceui_lisa_http_CronetEchNative_nativeSetQuicProbeConfigOverride(
    JNIEnv* env,
    jclass,
    jbyteArray ech_config_list) {
#if defined(__aarch64__)
    std::vector<std::uint8_t> next_override = ReadJByteArray(env, ech_config_list);
    std::lock_guard<std::mutex> lock(g_config_mutex);
    g_quic_probe_override_config_list = std::move(next_override);
#else
    (void)env;
    (void)ech_config_list;
#endif
}

extern "C" JNIEXPORT void JNICALL
Java_ceui_lisa_http_CronetEchNative_nativeSetQuicAllowCfFallback(
    JNIEnv*,
    jclass,
    jboolean allow) {
    // 保留 JNI 入口兼容 Java 侧调用；正常 QUIC 路径现已始终放行 Cloudflare 兜底证书。
    (void)allow;
}

#if defined(__aarch64__)
static jbyteArray CopyRetrySlotBytesToJByteArray(
    JNIEnv* env, const std::vector<std::uint8_t>& bytes) {
    if (bytes.empty()) {
        return nullptr;
    }
    jbyteArray out = env->NewByteArray(static_cast<jsize>(bytes.size()));
    if (out != nullptr) {
        env->SetByteArrayRegion(
            out, 0, static_cast<jsize>(bytes.size()), reinterpret_cast<const jbyte*>(bytes.data()));
    }
    return out;
}
#endif

extern "C" JNIEXPORT jbyteArray JNICALL
Java_ceui_lisa_http_CronetEchNative_nativeGetLastRetryConfigs(JNIEnv* env, jclass) {
#if defined(__aarch64__)
    std::vector<std::uint8_t> copy;
    {
        std::lock_guard<std::mutex> lock(g_obs_mutex);
        if (g_quic_retry_slot.seq >= g_tcp_retry_slot.seq && g_quic_retry_slot.seq > 0) {
            copy = g_quic_retry_slot.bytes;
        } else if (g_tcp_retry_slot.seq > 0) {
            copy = g_tcp_retry_slot.bytes;
        }
    }
    return CopyRetrySlotBytesToJByteArray(env, copy);
#else
    (void)env;
    return nullptr;
#endif
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_ceui_lisa_http_CronetEchNative_nativeGetQuicRetryConfigs(JNIEnv* env, jclass) {
#if defined(__aarch64__)
    std::vector<std::uint8_t> copy;
    {
        std::lock_guard<std::mutex> lock(g_obs_mutex);
        copy = g_quic_retry_slot.bytes;
    }
    return CopyRetrySlotBytesToJByteArray(env, copy);
#else
    (void)env;
    return nullptr;
#endif
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_ceui_lisa_http_CronetEchNative_nativeGetTcpRetryConfigs(JNIEnv* env, jclass) {
#if defined(__aarch64__)
    std::vector<std::uint8_t> copy;
    {
        std::lock_guard<std::mutex> lock(g_obs_mutex);
        copy = g_tcp_retry_slot.bytes;
    }
    return CopyRetrySlotBytesToJByteArray(env, copy);
#else
    (void)env;
    return nullptr;
#endif
}

extern "C" JNIEXPORT jstring JNICALL
Java_ceui_lisa_http_CronetEchNative_nativeGetLastSslError(JNIEnv* env, jclass) {
#if defined(__aarch64__)
    std::string copy;
    {
        std::lock_guard<std::mutex> lock(g_obs_mutex);
        copy = g_last_ssl_error;
    }
    if (copy.empty()) {
        return nullptr;
    }
    return env->NewStringUTF(copy.c_str());
#else
    (void)env;
    return nullptr;
#endif
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_ceui_lisa_http_CronetEchNative_nativeGetObservationSnapshot(JNIEnv* env, jclass) {
    jlong values[16] = {0};
#if defined(__aarch64__)
    {
        std::lock_guard<std::mutex> lock(g_obs_mutex);
        values[0] = static_cast<jlong>(g_obs_seq);
        values[1] = static_cast<jlong>(std::max(g_quic_retry_slot.seq, g_tcp_retry_slot.seq));
        values[2] = g_last_is_quic ? 1L : 0L;
        values[3] = g_last_accepted ? 1L : 0L;
        values[4] = g_last_rejected ? 1L : 0L;
        values[5] = static_cast<jlong>(g_tcp_accepted_count);
        values[6] = static_cast<jlong>(g_tcp_rejected_count);
        values[7] = static_cast<jlong>(g_quic_accepted_count);
        values[8] = static_cast<jlong>(g_quic_rejected_count);
        values[9] = (g_quic_retry_slot.seq > g_tcp_retry_slot.seq) ? 1L : 0L;
        values[10] = static_cast<jlong>(g_run_hits.load(std::memory_order_relaxed));
        values[11] = static_cast<jlong>(g_run_ech_hits.load(std::memory_order_relaxed));
        values[12] = static_cast<jlong>(g_last_hs_flags.load(std::memory_order_relaxed));
        values[13] = static_cast<jlong>(g_last_hs_diag.load(std::memory_order_relaxed));
        values[14] = static_cast<jlong>(g_quic_retry_slot.seq);
        values[15] = static_cast<jlong>(g_tcp_retry_slot.seq);
    }
#endif
    jlongArray out = env->NewLongArray(16);
    if (out != nullptr) {
        env->SetLongArrayRegion(out, 0, 16, values);
    }
    return out;
}
