// JNI bridge between Jerica's Kotlin model runtime and llama.cpp.
// One native session owns one model + one context and supports prefix-cached,
// stateless chat completion.

#include <jni.h>
#include <android/log.h>

#include <dlfcn.h>
#include <sstream>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <exception>
#include <chrono>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"
#include "ggml-backend.h"

#define TAG "JericaLlama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

std::atomic<bool> g_backend_initialized{false};

void android_log_callback(enum ggml_log_level level, const char * text, void * /*user_data*/) {
    if (!text) return;
    int prio = ANDROID_LOG_DEBUG;
    if (level == GGML_LOG_LEVEL_ERROR) prio = ANDROID_LOG_ERROR;
    else if (level == GGML_LOG_LEVEL_WARN) prio = ANDROID_LOG_WARN;
    else if (level == GGML_LOG_LEVEL_INFO) prio = ANDROID_LOG_INFO;
    __android_log_write(prio, TAG, text);
}

struct JericaSession {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;
    int n_ctx = 0;
    int n_batch = 0;
    int n_threads = 0;
    int n_vocab = 0;
    int last_prompt_tokens = 0;
    std::vector<llama_token> cached_prompt;
    std::atomic<bool> cancel{false};
    std::mutex mutex;
};

// ---------------------------------------------------------------------------
// UTF-8 <-> UTF-16 helpers. JNI's "UTF" strings use Modified UTF-8, while
// llama.cpp and Android's UI use standard UTF-8, so we never pass raw bytes
// through NewStringUTF / GetStringUTFChars.
// ---------------------------------------------------------------------------

void append_utf8_from_codepoint(std::string & out, uint32_t cp) {
    if (cp <= 0x7F) {
        out.push_back(static_cast<char>(cp));
    } else if (cp <= 0x7FF) {
        out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else if (cp <= 0xFFFF) {
        out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
        out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else {
        out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
        out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
        out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    }
}

std::string jstring_to_utf8(JNIEnv * env, jstring jstr) {
    if (jstr == nullptr) return {};
    const jsize len = env->GetStringLength(jstr);
    const jchar * chars = env->GetStringChars(jstr, nullptr);
    if (chars == nullptr) return {};
    std::string out;
    out.reserve(static_cast<size_t>(len) * 3);
    for (jsize i = 0; i < len; ++i) {
        uint32_t c = chars[i];
        if (c >= 0xD800 && c <= 0xDBFF && i + 1 < len) {
            uint32_t low = chars[i + 1];
            if (low >= 0xDC00 && low <= 0xDFFF) {
                c = 0x10000 + ((c - 0xD800) << 10) + (low - 0xDC00);
                ++i;
            } else {
                c = 0xFFFD;
            }
        } else if (c >= 0xD800 && c <= 0xDFFF) {
            c = 0xFFFD;
        }
        append_utf8_from_codepoint(out, c);
    }
    env->ReleaseStringChars(jstr, chars);
    return out;
}

jstring utf8_to_jstring(JNIEnv * env, const char * data, size_t len) {
    std::u16string out;
    out.reserve(len);
    size_t i = 0;
    while (i < len) {
        unsigned char c = static_cast<unsigned char>(data[i]);
        uint32_t cp = 0;
        size_t need = 0;
        if (c < 0x80) { cp = c; need = 0; }
        else if ((c & 0xE0) == 0xC0) { cp = c & 0x1F; need = 1; }
        else if ((c & 0xF0) == 0xE0) { cp = c & 0x0F; need = 2; }
        else if ((c & 0xF8) == 0xF0) { cp = c & 0x07; need = 3; }
        else { out.push_back(0xFFFD); ++i; continue; }

        if (need > 0 && i + need >= len) {
            // Incomplete multi-byte sequence at the end of the buffer.
            out.push_back(0xFFFD);
            break;
        }
        bool ok = true;
        for (size_t k = 1; k <= need; ++k) {
            unsigned char cc = static_cast<unsigned char>(data[i + k]);
            if ((cc & 0xC0) != 0x80) { ok = false; break; }
            cp = (cp << 6) | (cc & 0x3F);
        }
        if (!ok) { out.push_back(0xFFFD); ++i; continue; }
        i += need + 1;

        if (cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) {
            out.push_back(0xFFFD);
        } else if (cp <= 0xFFFF) {
            out.push_back(static_cast<char16_t>(cp));
        } else {
            cp -= 0x10000;
            out.push_back(static_cast<char16_t>(0xD800 + (cp >> 10)));
            out.push_back(static_cast<char16_t>(0xDC00 + (cp & 0x3FF)));
        }
    }
    return env->NewString(reinterpret_cast<const jchar *>(out.data()), static_cast<jsize>(out.size()));
}

jstring utf8_to_jstring(JNIEnv * env, const std::string & s) {
    return utf8_to_jstring(env, s.data(), s.size());
}

size_t utf8_complete_prefix(const std::string & s) {
    size_t i = 0, last = 0;
    while (i < s.size()) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        size_t len = 1;
        if ((c & 0xE0) == 0xC0) len = 2;
        else if ((c & 0xF0) == 0xE0) len = 3;
        else if ((c & 0xF8) == 0xF0) len = 4;
        if (i + len > s.size()) break; // incomplete tail: keep buffering
        bool valid = true;
        for (size_t k = 1; k < len; ++k) {
            if ((static_cast<unsigned char>(s[i + k]) & 0xC0) != 0x80) { valid = false; break; }
        }
        if (!valid) { i += 1; last = i; continue; }
        i += len;
        last = i;
    }
    return last;
}

void throw_illegal_state(JNIEnv * env, const std::string & message) {
    jclass cls = env->FindClass("java/lang/IllegalStateException");
    if (cls != nullptr) {
        env->ThrowNew(cls, message.c_str());
        env->DeleteLocalRef(cls);
    }
}

std::vector<llama_token> tokenize_text(
        const llama_vocab * vocab,
        const std::string & text,
        bool add_special,
        bool parse_special) {
    std::vector<llama_token> tokens;
    if (text.empty()) return tokens;
    int32_t cap = static_cast<int32_t>(text.size()) + 16;
    tokens.resize(static_cast<size_t>(cap));
    int32_t n = llama_tokenize(
            vocab, text.data(), static_cast<int32_t>(text.size()),
            tokens.data(), cap, add_special, parse_special);
    if (n < 0) {
        cap = -n;
        tokens.resize(static_cast<size_t>(cap));
        n = llama_tokenize(
                vocab, text.data(), static_cast<int32_t>(text.size()),
                tokens.data(), cap, add_special, parse_special);
    }
    if (n < 0) {
        tokens.clear();
        return tokens;
    }
    tokens.resize(static_cast<size_t>(n));
    return tokens;
}

bool session_abort_callback(void * data) {
    auto * session = static_cast<JericaSession *>(data);
    return session != nullptr && session->cancel.load(std::memory_order_relaxed);
}

void log_backend_devices() {
    const size_t count = ggml_backend_dev_count();
    LOGI("backend_device_count=%zu", count);
    for (size_t i = 0; i < count; ++i) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(i);
        if (dev == nullptr) continue;
        LOGI("backend_device index=%zu name=%s type=%d description=%s",
             i,
             ggml_backend_dev_name(dev),
             static_cast<int>(ggml_backend_dev_type(dev)),
             ggml_backend_dev_description(dev));
    }
}

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_jerica_agent_model_LlamaNative_nativeBackendInit(JNIEnv *, jobject) {
    if (g_backend_initialized.load(std::memory_order_acquire)) return;
    try {
        llama_log_set(android_log_callback, nullptr);
        llama_backend_init();
        g_backend_initialized.store(true, std::memory_order_release);
        LOGI("llama.cpp backend initialised: %s", llama_print_system_info());
        log_backend_devices();
    } catch (const std::exception & e) {
        g_backend_initialized.store(false, std::memory_order_release);
        LOGE("nativeBackendInit: backend exception: %s", e.what());
        // Keep the app alive; nativeGpuAvailable() will select the CPU path.
    } catch (...) {
        g_backend_initialized.store(false, std::memory_order_release);
        LOGE("nativeBackendInit: unknown backend exception; CPU path will be used");
    }
}

JNIEXPORT jboolean JNICALL
Java_com_jerica_agent_model_LlamaNative_nativeGpuAvailable(JNIEnv *, jobject) {
    if (!g_backend_initialized.load(std::memory_order_acquire)) {
        LOGW("llama backend is not initialised; GPU inference is disabled");
        return JNI_FALSE;
    }
    try {
        const size_t count = ggml_backend_dev_count();
        for (size_t i = 0; i < count; ++i) {
            ggml_backend_dev_t dev = ggml_backend_dev_get(i);
            if (dev == nullptr) continue;
            const auto type = ggml_backend_dev_type(dev);
            // Adreno is an integrated SoC GPU; backends may classify it as IGPU.
            if (type == GGML_BACKEND_DEVICE_TYPE_GPU || type == GGML_BACKEND_DEVICE_TYPE_IGPU) {
                LOGI("GPU backend device available: %s type=%d description=%s",
                     ggml_backend_dev_name(dev),
                     static_cast<int>(type),
                     ggml_backend_dev_description(dev));
                return JNI_TRUE;
            }
        }
    } catch (const std::exception & e) {
        LOGE("nativeGpuAvailable: backend enumeration failed: %s; using CPU", e.what());
    } catch (...) {
        LOGE("nativeGpuAvailable: unknown backend enumeration failure; using CPU");
    }
    LOGW("No usable GPU backend device registered; CPU inference will be used");
    return JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_jerica_agent_model_LlamaNative_nativeLoadModel(
        JNIEnv * env,
        jobject,
        jstring jpath,
        jint n_ctx,
        jint n_threads,
        jint n_batch,
        jint n_gpu_layers,
        jboolean use_mmap,
        jboolean use_mlock) {
    const std::string path = jstring_to_utf8(env, jpath);
    auto session = std::make_unique<JericaSession>();
    session->n_ctx = std::max(512, static_cast<int>(n_ctx));
    session->n_threads = std::max(1, static_cast<int>(n_threads));
    session->n_batch = std::max(32, std::min(static_cast<int>(n_batch), session->n_ctx));

    llama_model_params model_params = llama_model_default_params();
    model_params.n_gpu_layers = std::max(-1, static_cast<int>(n_gpu_layers));
    model_params.load_mode = use_mmap == JNI_TRUE
            ? (use_mlock == JNI_TRUE ? LLAMA_LOAD_MODE_MMAP_MLOCK : LLAMA_LOAD_MODE_MMAP)
            : (use_mlock == JNI_TRUE ? LLAMA_LOAD_MODE_MLOCK : LLAMA_LOAD_MODE_NONE);
    model_params.check_tensors = false;

    LOGI("Loading model %s (n_ctx=%d, threads=%d, batch=%d, gpu_layers=%d, mmap=%d)",
         path.c_str(), session->n_ctx, session->n_threads, session->n_batch,
         model_params.n_gpu_layers, use_mmap ? 1 : 0);
    try {
        session->model = llama_model_load_from_file(path.c_str(), model_params);
    } catch (const std::exception & e) {
        LOGE("nativeLoadModel: backend exception while loading model: %s", e.what());
        throw_illegal_state(env, std::string("模型加载时 GPU/后端异常：") + e.what());
        return 0;
    } catch (...) {
        LOGE("nativeLoadModel: unknown backend exception while loading model");
        throw_illegal_state(env, "模型加载时发生未知 GPU/后端异常");
        return 0;
    }
    if (session->model == nullptr) {
        throw_illegal_state(env, "无法加载模型文件（文件损坏、格式不支持或内存不足）");
        return 0;
    }
    session->vocab = llama_model_get_vocab(session->model);

    llama_context_params ctx_params = llama_context_default_params();
    ctx_params.n_ctx = static_cast<uint32_t>(session->n_ctx);
    ctx_params.n_batch = static_cast<uint32_t>(session->n_batch);
    ctx_params.n_ubatch = static_cast<uint32_t>(session->n_batch);
    ctx_params.n_seq_max = 1;
    ctx_params.n_threads = session->n_threads;
    ctx_params.n_threads_batch = session->n_threads;
    ctx_params.no_perf = true;
    ctx_params.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_DISABLED;
    ctx_params.abort_callback = session_abort_callback;
    ctx_params.abort_callback_data = session.get();

    try {
        session->ctx = llama_init_from_model(session->model, ctx_params);
    } catch (const std::exception & e) {
        LOGE("nativeLoadModel: backend exception while creating context: %s", e.what());
        llama_model_free(session->model);
        session->model = nullptr;
        throw_illegal_state(env, std::string("创建模型上下文时 GPU/后端异常：") + e.what());
        return 0;
    } catch (...) {
        LOGE("nativeLoadModel: unknown backend exception while creating context");
        llama_model_free(session->model);
        session->model = nullptr;
        throw_illegal_state(env, "创建模型上下文时发生未知 GPU/后端异常");
        return 0;
    }
    if (session->ctx == nullptr) {
        llama_model_free(session->model);
        throw_illegal_state(env, "无法创建模型上下文（内存不足，请降低上下文长度或使用更小的模型）");
        return 0;
    }
    LOGI("Model ready (n_ctx=%u)", llama_n_ctx(session->ctx));
    return reinterpret_cast<jlong>(session.release());
}

JNIEXPORT void JNICALL
Java_com_jerica_agent_model_LlamaNative_nativeFree(JNIEnv *, jobject, jlong handle) {
    auto * session = reinterpret_cast<JericaSession *>(handle);
    if (session == nullptr) return;
    {
        std::lock_guard<std::mutex> lock(session->mutex);
        session->cancel.store(true);
        if (session->ctx != nullptr) llama_free(session->ctx);
        if (session->model != nullptr) llama_model_free(session->model);
        session->ctx = nullptr;
        session->model = nullptr;
    }
    delete session;
}

JNIEXPORT jint JNICALL
Java_com_jerica_agent_model_LlamaNative_nativeLastPromptTokenCount(
        JNIEnv *, jobject, jlong handle) {
    auto * session = reinterpret_cast<JericaSession *>(handle);
    if (session == nullptr) return 0;
    return static_cast<jint>(session->last_prompt_tokens);
}

JNIEXPORT jint JNICALL
Java_com_jerica_agent_model_LlamaNative_nativeContextSize(JNIEnv *, jobject, jlong handle) {
    auto * session = reinterpret_cast<JericaSession *>(handle);
    if (session == nullptr || session->ctx == nullptr) return 0;
    return static_cast<jint>(llama_n_ctx(session->ctx));
}

JNIEXPORT void JNICALL
Java_com_jerica_agent_model_LlamaNative_nativeCancel(JNIEnv *, jobject, jlong handle) {
    auto * session = reinterpret_cast<JericaSession *>(handle);
    if (session != nullptr) session->cancel.store(true);
}

JNIEXPORT jstring JNICALL
Java_com_jerica_agent_model_LlamaNative_nativeChatTemplate(
        JNIEnv * env,
        jobject,
        jlong handle,
        jobjectArray jroles,
        jobjectArray jcontents,
        jboolean add_assistant) {
    auto * session = reinterpret_cast<JericaSession *>(handle);
    if (session == nullptr || session->model == nullptr) return nullptr;

    const char * tmpl = llama_model_chat_template(session->model, nullptr);
    if (tmpl == nullptr) return nullptr;

    const jsize n = env->GetArrayLength(jroles);
    if (n <= 0 || n != env->GetArrayLength(jcontents)) return nullptr;

    std::vector<std::string> role_storage;
    std::vector<std::string> content_storage;
    role_storage.reserve(static_cast<size_t>(n));
    content_storage.reserve(static_cast<size_t>(n));
    for (jsize i = 0; i < n; ++i) {
        auto jrole = static_cast<jstring>(env->GetObjectArrayElement(jroles, i));
        auto jcontent = static_cast<jstring>(env->GetObjectArrayElement(jcontents, i));
        role_storage.push_back(jstring_to_utf8(env, jrole));
        content_storage.push_back(jstring_to_utf8(env, jcontent));
        if (jrole) env->DeleteLocalRef(jrole);
        if (jcontent) env->DeleteLocalRef(jcontent);
    }
    std::vector<llama_chat_message> messages(static_cast<size_t>(n));
    size_t total_chars = 0;
    for (jsize i = 0; i < n; ++i) {
        messages[i].role = role_storage[i].c_str();
        messages[i].content = content_storage[i].c_str();
        total_chars += role_storage[i].size() + content_storage[i].size();
    }

    std::vector<char> buffer(total_chars * 2 + 512);
    int32_t needed = llama_chat_apply_template(
            tmpl, messages.data(), static_cast<size_t>(n),
            add_assistant == JNI_TRUE, buffer.data(), static_cast<int32_t>(buffer.size()));
    if (needed < 0) return nullptr;
    if (static_cast<size_t>(needed) >= buffer.size()) {
        buffer.resize(static_cast<size_t>(needed) + 1);
        needed = llama_chat_apply_template(
                tmpl, messages.data(), static_cast<size_t>(n),
                add_assistant == JNI_TRUE, buffer.data(), static_cast<int32_t>(buffer.size()));
        if (needed < 0) return nullptr;
    }
    return utf8_to_jstring(env, buffer.data(), static_cast<size_t>(needed));
}

JNIEXPORT jint JNICALL
Java_com_jerica_agent_model_LlamaNative_nativeTokenCount(
        JNIEnv * env, jobject, jlong handle, jstring jtext,
        jboolean add_special, jboolean parse_special) {
    auto * session = reinterpret_cast<JericaSession *>(handle);
    if (session == nullptr || session->vocab == nullptr) return 0;
    const std::string text = jstring_to_utf8(env, jtext);
    auto tokens = tokenize_text(session->vocab, text, add_special == JNI_TRUE, parse_special == JNI_TRUE);
    return static_cast<jint>(tokens.size());
}

JNIEXPORT jstring JNICALL
Java_com_jerica_agent_model_LlamaNative_nativeGenerate(
        JNIEnv * env,
        jobject,
        jlong handle,
        jstring jprompt,
        jint max_tokens,
        jfloat temperature,
        jfloat top_p,
        jint top_k,
        jfloat min_p,
        jfloat repeat_penalty,
        jint seed,
        jobject callback) {
    auto * session = reinterpret_cast<JericaSession *>(handle);
    if (session == nullptr || session->ctx == nullptr) {
        throw_illegal_state(env, "模型会话未初始化");
        return nullptr;
    }

    std::lock_guard<std::mutex> lock(session->mutex);
    session->cancel.store(false, std::memory_order_relaxed);

    const auto total_start = std::chrono::steady_clock::now();
    const std::string prompt = jstring_to_utf8(env, jprompt);
    const auto tokenize_start = std::chrono::steady_clock::now();
    std::vector<llama_token> tokens = tokenize_text(session->vocab, prompt, false, true);
    const auto tokenize_end = std::chrono::steady_clock::now();
    session->last_prompt_tokens = static_cast<int>(tokens.size());
    if (tokens.empty()) {
        throw_illegal_state(env, "提示词为空");
        return nullptr;
    }

    const int n_ctx = static_cast<int>(llama_n_ctx(session->ctx));
    if (static_cast<int>(tokens.size()) >= n_ctx) {
        throw_illegal_state(env, "提示词长度 " + std::to_string(tokens.size()) +
                                 " 超过上下文上限 " + std::to_string(n_ctx));
        return nullptr;
    }
    int max_new = std::min(static_cast<int>(max_tokens), n_ctx - static_cast<int>(tokens.size()));
    if (max_new <= 0) {
        throw_illegal_state(env, "上下文已满，无法生成");
        return nullptr;
    }

    llama_memory_t mem = llama_get_memory(session->ctx);

    // Reuse the KV cache for the longest common prefix with the previous prompt.
    const auto cache_match_start = std::chrono::steady_clock::now();
    const size_t cache_previous_tokens = session->cached_prompt.size();
    size_t common = 0;
    const size_t shared_limit = std::min(tokens.size(), cache_previous_tokens);
    while (common < shared_limit && tokens[common] == session->cached_prompt[common]) {
        ++common;
    }
    const auto cache_match_end = std::chrono::steady_clock::now();
    const size_t cache_lcp_tokens = common;
    const bool cache_prefix_mismatch = common < shared_limit;
    const long long cache_divergence_index = cache_prefix_mismatch ? static_cast<long long>(common) : -1LL;
    const char * cache_reason = cache_previous_tokens == 0 ? "cold"
            : cache_prefix_mismatch ? "prefix_mismatch"
            : tokens.size() <= cache_previous_tokens ? "prompt_is_cached_prefix"
            : "prefix_extended";
    if (common >= tokens.size()) {
        // We still need logits for the last prompt token.
        common = tokens.size() - 1;
    }
    const auto cache_trim_start = std::chrono::steady_clock::now();
    bool cache_trim_failed = false;
    if (common > 0) {
        if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(common), -1)) {
            LOGE("seq_rm failed, clearing KV cache");
            common = 0;
            cache_trim_failed = true;
        }
    }
    if (common == 0) {
        llama_memory_clear(mem, true);
    }
    const auto cache_trim_end = std::chrono::steady_clock::now();
    if (cache_trim_failed) cache_reason = "seq_rm_failed";
    const size_t cache_hit_tokens = common;
    const size_t cache_miss_tokens = tokens.size() - common;
    const size_t cache_rewind_tokens = cache_previous_tokens > common ? cache_previous_tokens - common : 0;
    session->cached_prompt.clear();

    const auto prefill_start = std::chrono::steady_clock::now();
    const auto batch_alloc_start = std::chrono::steady_clock::now();
    llama_batch batch = llama_batch_init(static_cast<int32_t>(session->n_batch), 0, 1);
    const auto batch_alloc_end = std::chrono::steady_clock::now();
    bool prompt_ok = true;
    for (size_t offset = common; offset < tokens.size();) {
        if (session->cancel.load(std::memory_order_relaxed)) {
            prompt_ok = false;
            break;
        }
        const int chunk = static_cast<int>(std::min<size_t>(static_cast<size_t>(session->n_batch), tokens.size() - offset));
        batch.n_tokens = chunk;
        for (int j = 0; j < chunk; ++j) {
            const size_t idx = offset + static_cast<size_t>(j);
            batch.token[j] = tokens[idx];
            batch.pos[j] = static_cast<llama_pos>(idx);
            batch.n_seq_id[j] = 1;
            batch.seq_id[j][0] = 0;
            batch.logits[j] = (idx + 1 == tokens.size()) ? 1 : 0;
        }
        int rc = 0;
        try {
            rc = llama_decode(session->ctx, batch);
        } catch (const std::exception & e) {
            LOGE("nativeGenerate: backend exception during prompt decode: %s", e.what());
            llama_batch_free(batch);
            llama_memory_clear(mem, true);
            throw_illegal_state(env, std::string("提示词计算时 GPU/后端异常：") + e.what());
            return nullptr;
        } catch (...) {
            LOGE("nativeGenerate: unknown backend exception during prompt decode");
            llama_batch_free(batch);
            llama_memory_clear(mem, true);
            throw_illegal_state(env, "提示词计算时发生未知 GPU/后端异常");
            return nullptr;
        }
        if (rc != 0) {
            LOGE("llama_decode failed during prompt processing (rc=%d, offset=%zu)", rc, offset);
            prompt_ok = false;
            break;
        }
        offset += static_cast<size_t>(chunk);
    }
    llama_batch_free(batch);
    const auto prefill_end = std::chrono::steady_clock::now();

    if (!prompt_ok) {
        llama_memory_clear(mem, true);
        return utf8_to_jstring(env, std::string());
    }
    session->cached_prompt = tokens;

    llama_sampler_chain_params sampler_params = llama_sampler_chain_default_params();
    sampler_params.no_perf = true;
    llama_sampler * chain = llama_sampler_chain_init(sampler_params);
    if (repeat_penalty > 1.0001f) {
        llama_sampler_chain_add(chain, llama_sampler_init_penalties(
                llama_vocab_n_tokens(session->vocab), 64, repeat_penalty, 0.0f, 0.0f));
    }
    if (temperature <= 0.01f) {
        llama_sampler_chain_add(chain, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(chain, llama_sampler_init_top_k(top_k > 0 ? top_k : 40));
        llama_sampler_chain_add(chain, llama_sampler_init_top_p(top_p > 0.f ? top_p : 0.9f, 1));
        llama_sampler_chain_add(chain, llama_sampler_init_min_p(min_p > 0.f ? min_p : 0.05f, 1));
        llama_sampler_chain_add(chain, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(chain, llama_sampler_init_dist(static_cast<uint32_t>(seed)));
    }

    jclass callback_cls = nullptr;
    jmethodID on_token = nullptr;
    if (callback != nullptr) {
        callback_cls = env->GetObjectClass(callback);
        on_token = env->GetMethodID(callback_cls, "onToken", "(Ljava/lang/String;)V");
        if (on_token == nullptr) env->ExceptionClear();
    }

    std::string full;
    std::string pending;
    const auto decode_start = std::chrono::steady_clock::now();
    int generated_tokens = 0;
    // Keep successfully decoded assistant tokens in the prefix cache. The next
    // chat-template prompt contains the previous assistant message verbatim;
    // its tokenized prefix can therefore reuse these KV entries as well.
    std::vector<llama_token> generated_cache_tokens;
    generated_cache_tokens.reserve(static_cast<size_t>(max_new));

    auto emit_pending = [&](bool flush_all) -> bool {
        if (pending.empty()) return true;
        const size_t complete = flush_all ? pending.size() : utf8_complete_prefix(pending);
        if (complete == 0) return true;
        std::string piece = pending.substr(0, complete);
        pending.erase(0, complete);
        full += piece;
        if (on_token != nullptr) {
            jstring jpiece = utf8_to_jstring(env, piece);
            env->CallVoidMethod(callback, on_token, jpiece);
            env->DeleteLocalRef(jpiece);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                return false;
            }
        }
        return true;
    };

    for (int i = 0; i < max_new; ++i) {
        if (session->cancel.load(std::memory_order_relaxed)) break;

        llama_token id;
        try {
            id = llama_sampler_sample(chain, session->ctx, -1);
        } catch (const std::exception & e) {
            LOGE("nativeGenerate: backend exception while sampling token: %s", e.what());
            if (chain != nullptr) llama_sampler_free(chain);
            if (callback_cls != nullptr) env->DeleteLocalRef(callback_cls);
            llama_memory_clear(mem, true);
            session->cached_prompt.clear();
            session->cancel.store(false, std::memory_order_relaxed);
            throw_illegal_state(env, std::string("采样 Token 时 GPU/后端异常：") + e.what());
            return nullptr;
        } catch (...) {
            LOGE("nativeGenerate: unknown backend exception while sampling token");
            if (chain != nullptr) llama_sampler_free(chain);
            if (callback_cls != nullptr) env->DeleteLocalRef(callback_cls);
            llama_memory_clear(mem, true);
            session->cached_prompt.clear();
            session->cancel.store(false, std::memory_order_relaxed);
            throw_illegal_state(env, "采样 Token 时发生未知 GPU/后端异常");
            return nullptr;
        }
        if (llama_vocab_is_eog(session->vocab, id)) break;
        llama_sampler_accept(chain, id);
        ++generated_tokens;

        char buf[128];
        int n = llama_token_to_piece(session->vocab, id, buf, sizeof(buf), 0, false);
        if (n < 0) {
            n = -n;
            if (n > 0) {
                std::vector<char> tmp(static_cast<size_t>(n));
                int m = llama_token_to_piece(session->vocab, id, tmp.data(), n, 0, false);
                if (m > 0) pending.append(tmp.data(), static_cast<size_t>(m));
            }
        } else if (n > 0) {
            pending.append(buf, static_cast<size_t>(n));
        }

        if (!emit_pending(false)) break;

        if (i + 1 >= max_new) break;
        llama_batch next = llama_batch_get_one(&id, 1);
        int rc = 0;
        try {
            rc = llama_decode(session->ctx, next);
        } catch (const std::exception & e) {
            LOGE("nativeGenerate: backend exception during token decode: %s", e.what());
            if (chain != nullptr) llama_sampler_free(chain);
            if (callback_cls != nullptr) env->DeleteLocalRef(callback_cls);
            llama_memory_clear(mem, true);
            session->cached_prompt.clear();
            session->cancel.store(false, std::memory_order_relaxed);
            throw_illegal_state(env, std::string("生成 Token 时 GPU/后端异常：") + e.what());
            return nullptr;
        } catch (...) {
            LOGE("nativeGenerate: unknown backend exception during token decode");
            if (chain != nullptr) llama_sampler_free(chain);
            if (callback_cls != nullptr) env->DeleteLocalRef(callback_cls);
            llama_memory_clear(mem, true);
            session->cached_prompt.clear();
            session->cancel.store(false, std::memory_order_relaxed);
            throw_illegal_state(env, "生成 Token 时发生未知 GPU/后端异常");
            return nullptr;
        }
        if (rc != 0) {
            LOGW("llama_decode failed during generation (rc=%d)", rc);
            break;
        }
        // The sampled token is now resident in the KV cache. Only record it
        // after llama_decode succeeds; the final sampled token is intentionally
        // omitted because it is not decoded by this loop.
        generated_cache_tokens.push_back(id);
    }
    emit_pending(true);
    session->cached_prompt.insert(
            session->cached_prompt.end(),
            generated_cache_tokens.begin(),
            generated_cache_tokens.end());
    const auto decode_end = std::chrono::steady_clock::now();

    if (chain != nullptr) llama_sampler_free(chain);
    if (callback_cls != nullptr) env->DeleteLocalRef(callback_cls);
    session->cancel.store(false, std::memory_order_relaxed);

    const auto ms = [](const auto & a, const auto & b) {
        return std::chrono::duration_cast<std::chrono::milliseconds>(b - a).count();
    };
    const double prefill_seconds = std::max(0.001, ms(prefill_start, prefill_end) / 1000.0);
    const double decode_seconds = std::max(0.001, ms(decode_start, decode_end) / 1000.0);
    LOGI("INFER prompt_chars=%zu prompt_tokens=%zu tokenize_ms=%lld cache_hit=%zu cache_miss=%zu cache_prev_tokens=%zu cache_lcp_tokens=%zu cache_diverge_at=%lld cache_rewind_tokens=%zu cache_reason=%s cache_match_ms=%lld cache_trim_ms=%lld batch_alloc_ms=%lld prefill_ms=%lld prefill_tps=%.2f generated_tokens=%d cache_extend=%zu decode_ms=%lld decode_tps=%.2f threads=%d batch=%d total_ms=%lld",
         prompt.size(), tokens.size(), static_cast<long long>(ms(tokenize_start, tokenize_end)),
         cache_hit_tokens, cache_miss_tokens, cache_previous_tokens, cache_lcp_tokens,
         cache_divergence_index, cache_rewind_tokens, cache_reason,
         static_cast<long long>(ms(cache_match_start, cache_match_end)),
         static_cast<long long>(ms(cache_trim_start, cache_trim_end)),
         static_cast<long long>(ms(batch_alloc_start, batch_alloc_end)),
         static_cast<long long>(ms(prefill_start, prefill_end)),
         cache_miss_tokens / prefill_seconds,
         generated_tokens, generated_cache_tokens.size(),
         static_cast<long long>(ms(decode_start, decode_end)),
         generated_tokens / decode_seconds,
         session->n_threads, session->n_batch,
         static_cast<long long>(ms(total_start, decode_end)));
    return utf8_to_jstring(env, full);
}


JNIEXPORT jstring JNICALL
Java_com_jerica_agent_model_LlamaNative_nativeOpenClProbe(JNIEnv * env, jobject) {
    constexpr const char * library_path = "/system_ext/lib64/libOpenCL_system.so";
    using cl_int = int32_t;
    using cl_uint = uint32_t;
    using cl_bitfield = uint64_t;
    using cl_device_type = cl_bitfield;
    using cl_platform_id = void *;
    using cl_device_id = void *;
    using get_platform_ids_fn = cl_int (*)(cl_uint, cl_platform_id *, cl_uint *);
    using get_platform_info_fn = cl_int (*)(cl_platform_id, cl_uint, size_t, void *, size_t *);
    using get_device_ids_fn = cl_int (*)(cl_platform_id, cl_device_type, cl_uint, cl_device_id *, cl_uint *);
    using get_device_info_fn = cl_int (*)(cl_device_id, cl_uint, size_t, void *, size_t *);

    std::ostringstream out;
    out << "library=" << library_path << "\n";
    dlerror();
    void * handle = dlopen(library_path, RTLD_NOW | RTLD_LOCAL);
    if (handle == nullptr) {
        const char * error = dlerror();
        out << "dlopen=FAILED\n";
        out << "dlerror=" << (error != nullptr ? error : "unknown") << "\n";
        LOGE("OpenCL probe dlopen failed: %s", error != nullptr ? error : "unknown");
        return utf8_to_jstring(env, out.str());
    }

    auto get_platform_ids = reinterpret_cast<get_platform_ids_fn>(dlsym(handle, "clGetPlatformIDs"));
    auto get_platform_info = reinterpret_cast<get_platform_info_fn>(dlsym(handle, "clGetPlatformInfo"));
    auto get_device_ids = reinterpret_cast<get_device_ids_fn>(dlsym(handle, "clGetDeviceIDs"));
    auto get_device_info = reinterpret_cast<get_device_info_fn>(dlsym(handle, "clGetDeviceInfo"));
    out << "dlopen=OK\n";
    out << "symbol.clGetPlatformIDs=" << (get_platform_ids ? "OK" : "MISSING") << "\n";
    out << "symbol.clGetPlatformInfo=" << (get_platform_info ? "OK" : "MISSING") << "\n";
    out << "symbol.clGetDeviceIDs=" << (get_device_ids ? "OK" : "MISSING") << "\n";
    out << "symbol.clGetDeviceInfo=" << (get_device_info ? "OK" : "MISSING") << "\n";

    if (!get_platform_ids || !get_platform_info || !get_device_ids || !get_device_info) {
        out << "probe=INCOMPLETE\n";
        dlclose(handle);
        return utf8_to_jstring(env, out.str());
    }

    constexpr cl_uint CL_PLATFORM_NAME = 0x0902;
    constexpr cl_uint CL_PLATFORM_VENDOR = 0x0903;
    constexpr cl_uint CL_DEVICE_NAME = 0x102B;
    constexpr cl_uint CL_DEVICE_VENDOR = 0x102C;
    constexpr cl_device_type CL_DEVICE_TYPE_ALL = 0xFFFFFFFFULL;
    cl_uint platform_count = 0;
    const cl_int platform_count_rc = get_platform_ids(0, nullptr, &platform_count);
    out << "clGetPlatformIDs.count_rc=" << platform_count_rc << "\n";
    out << "platform_count=" << platform_count << "\n";
    if (platform_count_rc != 0 || platform_count == 0) {
        out << "probe=" << (platform_count_rc == 0 ? "NO_PLATFORMS" : "PLATFORM_ENUMERATION_FAILED") << "\n";
        dlclose(handle);
        return utf8_to_jstring(env, out.str());
    }

    std::vector<cl_platform_id> platforms(platform_count);
    const cl_int platforms_rc = get_platform_ids(platform_count, platforms.data(), nullptr);
    out << "clGetPlatformIDs.list_rc=" << platforms_rc << "\n";
    if (platforms_rc != 0) {
        out << "probe=PLATFORM_LIST_FAILED\n";
        dlclose(handle);
        return utf8_to_jstring(env, out.str());
    }

    auto read_info = [](auto fn, auto object, cl_uint key) -> std::string {
        size_t size = 0;
        if (fn(object, key, 0, nullptr, &size) != 0 || size == 0 || size > 4096) return {};
        std::vector<char> value(size + 1, '\0');
        if (fn(object, key, size, value.data(), nullptr) != 0) return {};
        return std::string(value.data());
    };

    cl_uint total_devices = 0;
    for (cl_uint i = 0; i < platform_count; ++i) {
        const std::string platform_name = read_info(get_platform_info, platforms[i], CL_PLATFORM_NAME);
        const std::string platform_vendor = read_info(get_platform_info, platforms[i], CL_PLATFORM_VENDOR);
        out << "platform[" << i << "].name=" << (platform_name.empty() ? "<unavailable>" : platform_name) << "\n";
        out << "platform[" << i << "].vendor=" << (platform_vendor.empty() ? "<unavailable>" : platform_vendor) << "\n";
        cl_uint device_count = 0;
        const cl_int device_count_rc = get_device_ids(platforms[i], CL_DEVICE_TYPE_ALL, 0, nullptr, &device_count);
        out << "platform[" << i << "].clGetDeviceIDs.count_rc=" << device_count_rc << "\n";
        out << "platform[" << i << "].device_count=" << device_count << "\n";
        if (device_count_rc != 0 || device_count == 0) continue;
        std::vector<cl_device_id> devices(device_count);
        const cl_int devices_rc = get_device_ids(platforms[i], CL_DEVICE_TYPE_ALL, device_count, devices.data(), nullptr);
        out << "platform[" << i << "].clGetDeviceIDs.list_rc=" << devices_rc << "\n";
        if (devices_rc != 0) continue;
        for (cl_uint j = 0; j < device_count; ++j) {
            ++total_devices;
            const std::string device_name = read_info(get_device_info, devices[j], CL_DEVICE_NAME);
            const std::string device_vendor = read_info(get_device_info, devices[j], CL_DEVICE_VENDOR);
            out << "device[" << i << "][" << j << "].name=" << (device_name.empty() ? "<unavailable>" : device_name) << "\n";
            out << "device[" << i << "][" << j << "].vendor=" << (device_vendor.empty() ? "<unavailable>" : device_vendor) << "\n";
        }
    }
    out << "total_device_count=" << total_devices << "\n";
    out << "probe=" << (total_devices > 0 ? "GPU_DEVICE_FOUND" : "NO_DEVICES") << "\n";
    LOGI("OpenCL probe completed: platforms=%u devices=%u", platform_count, total_devices);
    dlclose(handle);
    return utf8_to_jstring(env, out.str());
}

} // extern "C"


// ---------------------------------------------------------------------------
// Multimodal vision session (Qwen3-VL via libmtmd).
// Kept separate from text sessions: image chunks use M-RoPE positions and
// cannot safely share the text-only prefix cache.
// ---------------------------------------------------------------------------

#include "mtmd.h"
#include "mtmd-helper.h"

namespace {

struct JericaVisionSession {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    mtmd_context * mtmd = nullptr;
    const llama_vocab * vocab = nullptr;
    int n_batch = 0;
    int n_threads = 0;
    std::atomic<bool> cancel{false};
    std::mutex mutex;
};

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_jerica_agent_model_VisionNative_nativeLoad(
        JNIEnv * env, jobject,
        jstring jmodel_path, jstring jmmproj_path,
        jint n_ctx, jint n_threads, jint n_batch, jint n_gpu_layers) {
    const std::string model_path = jstring_to_utf8(env, jmodel_path);
    const std::string mmproj_path = jstring_to_utf8(env, jmmproj_path);
    if (model_path.empty() || mmproj_path.empty()) {
        throw_illegal_state(env, "视觉模型或 mmproj 路径为空");
        return 0;
    }

    // Backend initialization is shared with text sessions and is performed
    // by LlamaRuntime.ensureBackend() before this JNI entry point.
    auto session = std::make_unique<JericaVisionSession>();
    session->n_threads = std::max(1, static_cast<int>(n_threads));
    session->n_batch = std::max(32, std::min(static_cast<int>(n_batch), static_cast<int>(n_ctx)));

    llama_model_params model_params = llama_model_default_params();
    model_params.n_gpu_layers = std::max(-1, static_cast<int>(n_gpu_layers));
    model_params.load_mode = LLAMA_LOAD_MODE_MMAP;
    model_params.check_tensors = false;

    LOGI("Loading vision model %s (n_ctx=%d, threads=%d, batch=%d, gpu_layers=%d)",
         model_path.c_str(), static_cast<int>(n_ctx), session->n_threads,
         session->n_batch, model_params.n_gpu_layers);
    try {
        session->model = llama_model_load_from_file(model_path.c_str(), model_params);
    } catch (const std::exception & e) {
        LOGE("VisionNative.nativeLoad: backend exception while loading model: %s", e.what());
        throw_illegal_state(env, std::string("视觉模型加载时 GPU/后端异常：") + e.what());
        return 0;
    } catch (...) {
        LOGE("VisionNative.nativeLoad: unknown backend exception while loading model");
        throw_illegal_state(env, "视觉模型加载时发生未知 GPU/后端异常");
        return 0;
    }
    if (session->model == nullptr) {
        throw_illegal_state(env, "无法加载视觉语言模型（文件损坏、GPU 后端不可用或内存不足）");
        return 0;
    }
    session->vocab = llama_model_get_vocab(session->model);

    llama_context_params ctx_params = llama_context_default_params();
    ctx_params.n_ctx = static_cast<uint32_t>(std::max(1024, static_cast<int>(n_ctx)));
    ctx_params.n_batch = static_cast<uint32_t>(session->n_batch);
    ctx_params.n_ubatch = static_cast<uint32_t>(session->n_batch);
    ctx_params.n_seq_max = 1;
    ctx_params.n_threads = session->n_threads;
    ctx_params.n_threads_batch = session->n_threads;
    ctx_params.no_perf = true;
    ctx_params.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_DISABLED;
    try {
        session->ctx = llama_init_from_model(session->model, ctx_params);
    } catch (const std::exception & e) {
        LOGE("VisionNative.nativeLoad: backend exception while creating context: %s", e.what());
        llama_model_free(session->model);
        session->model = nullptr;
        throw_illegal_state(env, std::string("创建视觉模型上下文时 GPU/后端异常：") + e.what());
        return 0;
    } catch (...) {
        LOGE("VisionNative.nativeLoad: unknown backend exception while creating context");
        llama_model_free(session->model);
        session->model = nullptr;
        throw_illegal_state(env, "创建视觉模型上下文时发生未知 GPU/后端异常");
        return 0;
    }
    if (session->ctx == nullptr) {
        llama_model_free(session->model);
        session->model = nullptr;
        throw_illegal_state(env, "无法创建视觉模型上下文（内存不足）");
        return 0;
    }

    mtmd_context_params mtmd_params = mtmd_context_params_default();
    mtmd_params.use_gpu = n_gpu_layers != 0;
    mtmd_params.n_threads = session->n_threads;
    mtmd_params.print_timings = true;
    try {
        session->mtmd = mtmd_init_from_file(mmproj_path.c_str(), session->model, mtmd_params);
    } catch (const std::exception & e) {
        LOGE("VisionNative.nativeLoad: backend exception while loading mmproj: %s", e.what());
        llama_free(session->ctx);
        llama_model_free(session->model);
        session->ctx = nullptr;
        session->model = nullptr;
        throw_illegal_state(env, std::string("加载视觉投影模型时 GPU/后端异常：") + e.what());
        return 0;
    } catch (...) {
        LOGE("VisionNative.nativeLoad: unknown backend exception while loading mmproj");
        llama_free(session->ctx);
        llama_model_free(session->model);
        session->ctx = nullptr;
        session->model = nullptr;
        throw_illegal_state(env, "加载视觉投影模型时发生未知 GPU/后端异常");
        return 0;
    }
    if (session->mtmd == nullptr || !mtmd_support_vision(session->mtmd)) {
        if (session->mtmd != nullptr) mtmd_free(session->mtmd);
        llama_free(session->ctx);
        llama_model_free(session->model);
        throw_illegal_state(env, "无法加载视觉投影模型 mmproj，或该文件不支持图像输入");
        return 0;
    }

    LOGI("Vision model ready (n_ctx=%u, vision=1, gpu_layers=%d)",
         llama_n_ctx(session->ctx), model_params.n_gpu_layers);
    return reinterpret_cast<jlong>(session.release());
}

JNIEXPORT void JNICALL
Java_com_jerica_agent_model_VisionNative_nativeFree(JNIEnv *, jobject, jlong handle) {
    auto * session = reinterpret_cast<JericaVisionSession *>(handle);
    if (session == nullptr) return;
    {
        std::lock_guard<std::mutex> lock(session->mutex);
        session->cancel.store(true);
        if (session->mtmd != nullptr) mtmd_free(session->mtmd);
        if (session->ctx != nullptr) llama_free(session->ctx);
        if (session->model != nullptr) llama_model_free(session->model);
        session->mtmd = nullptr;
        session->ctx = nullptr;
        session->model = nullptr;
    }
    delete session;
}

JNIEXPORT void JNICALL
Java_com_jerica_agent_model_VisionNative_nativeCancel(JNIEnv *, jobject, jlong handle) {
    auto * session = reinterpret_cast<JericaVisionSession *>(handle);
    if (session != nullptr) session->cancel.store(true);
}

JNIEXPORT jstring JNICALL
Java_com_jerica_agent_model_VisionNative_nativeGenerate(
        JNIEnv * env, jobject, jlong handle,
        jobjectArray jroles, jobjectArray jcontents, jbyteArray jimage,
        jint max_tokens, jfloat temperature, jfloat top_p, jint top_k,
        jfloat repeat_penalty, jint seed, jobject callback) {
    auto * session = reinterpret_cast<JericaVisionSession *>(handle);
    if (session == nullptr || session->ctx == nullptr || session->mtmd == nullptr) {
        throw_illegal_state(env, "视觉模型会话未初始化");
        return nullptr;
    }
    if (jimage == nullptr || env->GetArrayLength(jimage) <= 0) {
        throw_illegal_state(env, "屏幕截图为空");
        return nullptr;
    }

    std::lock_guard<std::mutex> lock(session->mutex);
    session->cancel.store(false, std::memory_order_relaxed);

    const jsize count = env->GetArrayLength(jroles);
    if (count <= 0 || count != env->GetArrayLength(jcontents)) {
        throw_illegal_state(env, "视觉对话消息格式无效");
        return nullptr;
    }

    const char * marker = mtmd_default_marker();
    if (marker == nullptr || marker[0] == '\0') {
        throw_illegal_state(env, "libmtmd 未提供图像占位符");
        return nullptr;
    }

    std::vector<std::string> role_storage;
    std::vector<std::string> content_storage;
    role_storage.reserve(static_cast<size_t>(count));
    content_storage.reserve(static_cast<size_t>(count));
    int last_user = -1;
    for (jsize i = 0; i < count; ++i) {
        auto jr = static_cast<jstring>(env->GetObjectArrayElement(jroles, i));
        auto jc = static_cast<jstring>(env->GetObjectArrayElement(jcontents, i));
        role_storage.push_back(jstring_to_utf8(env, jr));
        content_storage.push_back(jstring_to_utf8(env, jc));
        if (jr) env->DeleteLocalRef(jr);
        if (jc) env->DeleteLocalRef(jc);
        if (role_storage.back() == "user") last_user = static_cast<int>(i);
    }
    if (last_user < 0) {
        throw_illegal_state(env, "视觉请求缺少 user 消息");
        return nullptr;
    }
    content_storage[static_cast<size_t>(last_user)].append("\n").append(marker);

    const char * chat_template = llama_model_chat_template(session->model, nullptr);
    if (chat_template == nullptr) {
        throw_illegal_state(env, "视觉模型没有可用的 Chat Template");
        return nullptr;
    }
    std::vector<llama_chat_message> messages(static_cast<size_t>(count));
    size_t total_chars = 0;
    for (jsize i = 0; i < count; ++i) {
        messages[static_cast<size_t>(i)].role = role_storage[static_cast<size_t>(i)].c_str();
        messages[static_cast<size_t>(i)].content = content_storage[static_cast<size_t>(i)].c_str();
        total_chars += role_storage[static_cast<size_t>(i)].size() +
                       content_storage[static_cast<size_t>(i)].size();
    }
    std::vector<char> prompt_buffer(total_chars * 3 + 2048);
    int32_t prompt_size = llama_chat_apply_template(
            chat_template, messages.data(), messages.size(), true,
            prompt_buffer.data(), static_cast<int32_t>(prompt_buffer.size()));
    if (prompt_size < 0) {
        throw_illegal_state(env, "无法应用视觉模型 Chat Template");
        return nullptr;
    }
    if (static_cast<size_t>(prompt_size) >= prompt_buffer.size()) {
        prompt_buffer.resize(static_cast<size_t>(prompt_size) + 1);
        prompt_size = llama_chat_apply_template(
                chat_template, messages.data(), messages.size(), true,
                prompt_buffer.data(), static_cast<int32_t>(prompt_buffer.size()));
        if (prompt_size < 0) {
            throw_illegal_state(env, "视觉模型 Chat Template 输出过长");
            return nullptr;
        }
    }
    const std::string prompt(prompt_buffer.data(), static_cast<size_t>(prompt_size));

    const jsize image_size = env->GetArrayLength(jimage);
    std::vector<unsigned char> image_bytes(static_cast<size_t>(image_size));
    env->GetByteArrayRegion(jimage, 0, image_size,
                            reinterpret_cast<jbyte *>(image_bytes.data()));
    if (env->ExceptionCheck()) return nullptr;

    const auto vision_start = std::chrono::steady_clock::now();
    auto bitmap_result = mtmd_helper_bitmap_init_from_buf(
            session->mtmd, image_bytes.data(), image_bytes.size(),
            false, mtmd_helper_init_opt_default());
    const auto bitmap_done = std::chrono::steady_clock::now();
    if (bitmap_result.bitmap == nullptr) {
        throw_illegal_state(env, "libmtmd 无法解码屏幕截图（请使用 JPEG 或 PNG）");
        return nullptr;
    }

    mtmd_input_text input_text{
        prompt.data(), prompt.size(), false, true
    };
    const mtmd_bitmap * bitmaps[] = { bitmap_result.bitmap };
    mtmd_input_chunks * chunks = mtmd_input_chunks_init();
    if (chunks == nullptr) {
        mtmd_bitmap_free(bitmap_result.bitmap);
        throw_illegal_state(env, "无法分配视觉输入缓冲区");
        return nullptr;
    }
    const int32_t tokenize_rc = mtmd_tokenize(
            session->mtmd, chunks, &input_text, bitmaps, 1);
    const auto tokenize_done = std::chrono::steady_clock::now();
    mtmd_bitmap_free(bitmap_result.bitmap);
    if (bitmap_result.video_ctx != nullptr) mtmd_helper_video_free(bitmap_result.video_ctx);
    if (tokenize_rc != 0) {
        mtmd_input_chunks_free(chunks);
        throw_illegal_state(env, "视觉输入分词失败（libmtmd tokenize error）");
        return nullptr;
    }

    llama_memory_clear(llama_get_memory(session->ctx), true);
    llama_pos n_past = 0;
    int32_t eval_rc = 0;
    try {
        eval_rc = mtmd_helper_eval_chunks(
                session->mtmd, session->ctx, chunks, 0, 0,
                session->n_batch, true, &n_past);
    } catch (const std::exception & e) {
        LOGE("VisionNative.nativeGenerate: backend exception during image prefill: %s", e.what());
        mtmd_input_chunks_free(chunks);
        llama_memory_clear(llama_get_memory(session->ctx), true);
        throw_illegal_state(env, std::string("视觉图像预填充时 GPU/后端异常：") + e.what());
        return nullptr;
    } catch (...) {
        LOGE("VisionNative.nativeGenerate: unknown backend exception during image prefill");
        mtmd_input_chunks_free(chunks);
        llama_memory_clear(llama_get_memory(session->ctx), true);
        throw_illegal_state(env, "视觉图像预填充时发生未知 GPU/后端异常");
        return nullptr;
    }
    const auto prefill_done = std::chrono::steady_clock::now();
    const size_t prompt_tokens = mtmd_helper_get_n_tokens(chunks);
    mtmd_input_chunks_free(chunks);
    if (eval_rc != 0) {
        llama_memory_clear(llama_get_memory(session->ctx), true);
        throw_illegal_state(env, "视觉模型无法处理当前截图（图像编码或上下文长度错误）");
        return nullptr;
    }

    const int available_tokens = static_cast<int>(llama_n_ctx(session->ctx)) - static_cast<int>(n_past);
    if (available_tokens <= 0) {
        llama_memory_clear(llama_get_memory(session->ctx), true);
        throw_illegal_state(env, "截图视觉 Token 已占满上下文，请降低截图分辨率或上下文长度");
        return nullptr;
    }
    const int remaining = std::min(std::max(1, static_cast<int>(max_tokens)), available_tokens);

    llama_sampler_chain_params sampler_params = llama_sampler_chain_default_params();
    sampler_params.no_perf = true;
    llama_sampler * sampler = llama_sampler_chain_init(sampler_params);
    if (repeat_penalty > 1.0001f) {
        llama_sampler_chain_add(sampler, llama_sampler_init_penalties(llama_vocab_n_tokens(session->vocab), 64, repeat_penalty, 0.0f, 0.0f));
    }
    if (temperature <= 0.01f) {
        llama_sampler_chain_add(sampler, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(sampler, llama_sampler_init_top_k(top_k > 0 ? top_k : 40));
        llama_sampler_chain_add(sampler, llama_sampler_init_top_p(top_p > 0.f ? top_p : 0.9f, 1));
        llama_sampler_chain_add(sampler, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(sampler, llama_sampler_init_dist(static_cast<uint32_t>(seed)));
    }

    jclass callback_cls = nullptr;
    jmethodID on_token = nullptr;
    if (callback != nullptr) {
        callback_cls = env->GetObjectClass(callback);
        on_token = env->GetMethodID(callback_cls, "onToken", "(Ljava/lang/String;)V");
        if (on_token == nullptr) env->ExceptionClear();
    }

    std::string full;
    std::string pending;
    auto emit_pending = [&](bool flush_all) -> bool {
        if (pending.empty()) return true;
        const size_t complete = flush_all ? pending.size() : utf8_complete_prefix(pending);
        if (complete == 0) return true;
        std::string piece = pending.substr(0, complete);
        pending.erase(0, complete);
        full += piece;
        if (on_token != nullptr) {
            jstring jp = utf8_to_jstring(env, piece);
            env->CallVoidMethod(callback, on_token, jp);
            env->DeleteLocalRef(jp);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                return false;
            }
        }
        return true;
    };

    int generated = 0;
    const auto decode_start = std::chrono::steady_clock::now();
    for (int i = 0; i < remaining; ++i) {
        if (session->cancel.load(std::memory_order_relaxed)) break;
        llama_token token;
        try {
            token = llama_sampler_sample(sampler, session->ctx, -1);
        } catch (const std::exception & e) {
            LOGE("VisionNative.nativeGenerate: backend exception while sampling token: %s", e.what());
            if (sampler != nullptr) llama_sampler_free(sampler);
            if (callback_cls != nullptr) env->DeleteLocalRef(callback_cls);
            llama_memory_clear(llama_get_memory(session->ctx), true);
            session->cancel.store(false, std::memory_order_relaxed);
            throw_illegal_state(env, std::string("视觉采样 Token 时 GPU/后端异常：") + e.what());
            return nullptr;
        } catch (...) {
            LOGE("VisionNative.nativeGenerate: unknown backend exception while sampling token");
            if (sampler != nullptr) llama_sampler_free(sampler);
            if (callback_cls != nullptr) env->DeleteLocalRef(callback_cls);
            llama_memory_clear(llama_get_memory(session->ctx), true);
            session->cancel.store(false, std::memory_order_relaxed);
            throw_illegal_state(env, "视觉采样 Token 时发生未知 GPU/后端异常");
            return nullptr;
        }
        if (llama_vocab_is_eog(session->vocab, token)) break;
        llama_sampler_accept(sampler, token);
        ++generated;

        char piece[128];
        int piece_size = llama_token_to_piece(session->vocab, token, piece, sizeof(piece), 0, false);
        if (piece_size < 0) {
            piece_size = -piece_size;
            std::vector<char> large(static_cast<size_t>(piece_size));
            const int actual = llama_token_to_piece(session->vocab, token, large.data(), piece_size, 0, false);
            if (actual > 0) pending.append(large.data(), static_cast<size_t>(actual));
        } else if (piece_size > 0) {
            pending.append(piece, static_cast<size_t>(piece_size));
        }
        if (!emit_pending(false)) break;
        if (i + 1 >= remaining) break;

        llama_batch next = llama_batch_get_one(const_cast<llama_token *>(&token), 1);
        int decode_rc = 0;
        try {
            decode_rc = llama_decode(session->ctx, next);
        } catch (const std::exception & e) {
            LOGE("VisionNative.nativeGenerate: backend exception during token decode: %s", e.what());
            if (sampler != nullptr) llama_sampler_free(sampler);
            if (callback_cls != nullptr) env->DeleteLocalRef(callback_cls);
            llama_memory_clear(llama_get_memory(session->ctx), true);
            session->cancel.store(false, std::memory_order_relaxed);
            throw_illegal_state(env, std::string("视觉生成 Token 时 GPU/后端异常：") + e.what());
            return nullptr;
        } catch (...) {
            LOGE("VisionNative.nativeGenerate: unknown backend exception during token decode");
            if (sampler != nullptr) llama_sampler_free(sampler);
            if (callback_cls != nullptr) env->DeleteLocalRef(callback_cls);
            llama_memory_clear(llama_get_memory(session->ctx), true);
            session->cancel.store(false, std::memory_order_relaxed);
            throw_illegal_state(env, "视觉生成 Token 时发生未知 GPU/后端异常");
            return nullptr;
        }
        if (decode_rc != 0) {
            LOGE("llama_decode failed during vision generation");
            break;
        }
    }
    emit_pending(true);

    if (sampler != nullptr) llama_sampler_free(sampler);
    if (callback_cls != nullptr) env->DeleteLocalRef(callback_cls);
    llama_memory_clear(llama_get_memory(session->ctx), true);
    const bool was_cancelled = session->cancel.load(std::memory_order_relaxed);
    const bool hit_generation_limit = generated >= remaining && !was_cancelled;
    session->cancel.store(false, std::memory_order_relaxed);
    const auto decode_done = std::chrono::steady_clock::now();
    const auto ms = [](auto from, auto to) {
        return std::chrono::duration_cast<std::chrono::milliseconds>(to - from).count();
    };

    LOGI("VISION_INFER image_bytes=%d prompt_tokens=%zu generated_tokens=%d max_tokens=%d hit_limit=%d cancelled=%d n_past=%d "
         "bitmap_ms=%lld tokenize_ms=%lld prefill_ms=%lld decode_ms=%lld total_ms=%lld",
         image_size, prompt_tokens, generated, remaining,
         hit_generation_limit ? 1 : 0, was_cancelled ? 1 : 0, static_cast<int>(n_past),
         static_cast<long long>(ms(vision_start, bitmap_done)),
         static_cast<long long>(ms(bitmap_done, tokenize_done)),
         static_cast<long long>(ms(tokenize_done, prefill_done)),
         static_cast<long long>(ms(decode_start, decode_done)),
         static_cast<long long>(ms(vision_start, decode_done)));
    return utf8_to_jstring(env, full);
}

} // extern "C"
