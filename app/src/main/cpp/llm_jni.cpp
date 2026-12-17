// Most JNI pomiędzy aplikacją Android a llama.cpp.
// Kod jest zgodny z API llama.cpp z tagu b13412 (nowe API llama_batch_ext / llama_process).

#include <jni.h>
#include <android/log.h>

#include <llama.h>
#include <ggml.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#define LOG_TAG "LocalLLM"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr int DEFAULT_CONTEXT_SIZE = 4096;
constexpr int MAX_BATCH_SIZE = 512;

struct Session {
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    const llama_vocab* vocab = nullptr;
    int n_ctx = 0;
    int n_batch = 0;
    int n_threads = 0;
    std::vector<llama_token> kv_tokens;
    std::atomic<bool> cancel{false};
};

std::once_flag g_backend_once;
std::string g_last_error;

void ensure_backend() {
    std::call_once(g_backend_once, [] {
        llama_log_set([](enum ggml_log_level level, const char* text, void*) {
            int priority = ANDROID_LOG_DEBUG;
            switch (level) {
                case GGML_LOG_LEVEL_ERROR: priority = ANDROID_LOG_ERROR; break;
                case GGML_LOG_LEVEL_WARN:  priority = ANDROID_LOG_WARN;  break;
                case GGML_LOG_LEVEL_INFO:  priority = ANDROID_LOG_INFO;  break;
                default: break;
            }
            __android_log_write(priority, "LocalLLM-llama", text);
        }, nullptr);
        llama_backend_init();
    });
}

std::string jstring_to_utf8(JNIEnv* env, jstring js) {
    if (js == nullptr) return {};
    const jsize n = env->GetStringLength(js);
    const jchar* chars = env->GetStringChars(js, nullptr);
    if (chars == nullptr) return {};

    std::string out;
    out.reserve(static_cast<size_t>(n) * 2);
    for (jsize i = 0; i < n; ++i) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < n) {
            uint32_t low = chars[i + 1];
            if (low >= 0xDC00 && low <= 0xDFFF) {
                cp = 0x10000 + ((cp - 0xD800) << 10) + (low - 0xDC00);
                ++i;
            }
        }
        if (cp < 0x80) {
            out.push_back(static_cast<char>(cp));
        } else if (cp < 0x800) {
            out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else if (cp < 0x10000) {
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
    env->ReleaseStringChars(js, chars);
    return out;
}

jstring utf8_to_jstring(JNIEnv* env, const std::string& s) {
    std::vector<jchar> out;
    out.reserve(s.size());
    for (size_t i = 0; i < s.size();) {
        const unsigned char c = static_cast<unsigned char>(s[i]);
        uint32_t cp = 0xFFFD;
        size_t len = 1;
        if (c < 0x80) {
            cp = c;
        } else if ((c & 0xE0) == 0xC0 && i + 1 < s.size()) {
            cp = ((c & 0x1F) << 6) | (static_cast<unsigned char>(s[i + 1]) & 0x3F);
            len = 2;
        } else if ((c & 0xF0) == 0xE0 && i + 2 < s.size()) {
            cp = ((c & 0x0F) << 12) | ((static_cast<unsigned char>(s[i + 1]) & 0x3F) << 6) |
                 (static_cast<unsigned char>(s[i + 2]) & 0x3F);
            len = 3;
        } else if ((c & 0xF8) == 0xF0 && i + 3 < s.size()) {
            cp = ((c & 0x07) << 18) | ((static_cast<unsigned char>(s[i + 1]) & 0x3F) << 12) |
                 ((static_cast<unsigned char>(s[i + 2]) & 0x3F) << 6) |
                 (static_cast<unsigned char>(s[i + 3]) & 0x3F);
            len = 4;
        }
        i += len;
        if (cp <= 0xFFFF) {
            out.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000;
            out.push_back(static_cast<jchar>(0xD800 + (cp >> 10)));
            out.push_back(static_cast<jchar>(0xDC00 + (cp & 0x3FF)));
        }
    }
    if (out.empty()) return env->NewStringUTF("");
    return env->NewString(out.data(), static_cast<jsize>(out.size()));
}

// Zwraca długość najdłuższego prefiksu, który jest kompletnymi znakami UTF-8.
// Dzięki temu nie wyślemy do Kotlina połowy znaku (np. polskiej litery lub emoji).
size_t complete_utf8_len(const std::string& s) {
    const size_t n = s.size();
    if (n == 0) return 0;

    size_t i = n;
    size_t cont = 0;
    while (i > 0 && cont < 4 && (static_cast<unsigned char>(s[i - 1]) & 0xC0) == 0x80) {
        --i;
        ++cont;
    }
    if (i == 0) return n; // same bajty kontynuacji - nic nie zrobimy lepiej

    const unsigned char lead = static_cast<unsigned char>(s[i - 1]);
    size_t need = 1;
    if (lead < 0x80) need = 1;
    else if ((lead & 0xE0) == 0xC0) need = 2;
    else if ((lead & 0xF0) == 0xE0) need = 3;
    else if ((lead & 0xF8) == 0xF0) need = 4;
    else return n; // nieprawidłowy bajt - przepuszczamy

    const size_t have = n - (i - 1);
    if (have >= need) return n;
    return i - 1;
}

std::string json_escape(const std::string& in) {
    std::string out;
    out.reserve(in.size() + 8);
    for (unsigned char c : in) {
        switch (c) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out.push_back(static_cast<char>(c));
                }
        }
    }
    return out;
}

jstring error_json(JNIEnv* env, const std::string& message) {
    return utf8_to_jstring(env, "{\"error\":\"" + json_escape(message) + "\"}");
}

struct SamplerGuard {
    llama_sampler* ptr;
    ~SamplerGuard() { if (ptr) llama_sampler_free(ptr); }
};

struct BatchGuard {
    llama_batch_ext* ptr;
    ~BatchGuard() { if (ptr) llama_batch_ext_free(ptr); }
};

std::string format_context_error(int rc) {
    if (rc == 1) {
        return "skończyło się miejsce w kontekście modelu - zwiększ rozmiar kontekstu w ustawieniach";
    }
    return "błąd przetwarzania danych przez model (kod " + std::to_string(rc) + ")";
}

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_localllm_llm_LlamaBridge_nativeBackendInit(JNIEnv*, jobject) {
    ensure_backend();
}

JNIEXPORT jstring JNICALL
Java_com_localllm_llm_LlamaBridge_nativeLastError(JNIEnv* env, jobject) {
    return utf8_to_jstring(env, g_last_error);
}

JNIEXPORT jlong JNICALL
Java_com_localllm_llm_LlamaBridge_nativeLoadModel(
        JNIEnv* env, jobject, jstring jpath, jint n_ctx, jint n_threads, jint n_gpu_layers) {
    ensure_backend();
    g_last_error.clear();

    const std::string path = jstring_to_utf8(env, jpath);
    if (path.empty()) {
        g_last_error = "pusta ścieżka do modelu";
        return 0;
    }

    const int ctx_size = n_ctx > 0 ? static_cast<int>(n_ctx) : DEFAULT_CONTEXT_SIZE;
    const int threads = std::max(1, std::min(static_cast<int>(n_threads), 16));

    auto* session = new Session();
    session->n_threads = threads;

    llama_model_params model_params = llama_model_default_params();
    model_params.n_gpu_layers = static_cast<int32_t>(n_gpu_layers);

    LOGI("Wczytywanie modelu: %s (n_ctx=%d, threads=%d)", path.c_str(), ctx_size, threads);
    llama_model* model = llama_model_load_from_file(path.c_str(), model_params);
    if (model == nullptr) {
        g_last_error = "nie udało się wczytać pliku modelu (uszkodzony plik, nieobsługiwany format lub za mało pamięci RAM)";
        LOGE("Nie udało się wczytać modelu: %s", path.c_str());
        delete session;
        return 0;
    }

    session->model = model;
    session->vocab = llama_model_get_vocab(model);

    auto create_context = [&](bool quantized_kv) -> llama_context* {
        llama_context_params ctx_params = llama_context_default_params();
        ctx_params.n_ctx = static_cast<uint32_t>(ctx_size);
        ctx_params.n_batch = static_cast<uint32_t>(std::min(ctx_size, MAX_BATCH_SIZE));
        ctx_params.n_ubatch = static_cast<uint32_t>(std::min<int>(static_cast<int>(ctx_params.n_batch), 256));
        ctx_params.n_threads = threads;
        ctx_params.n_threads_batch = threads;
        ctx_params.no_perf = true;
        if (quantized_kv) {
            // Szybsza i mniejsza pamięć KV. W razie problemów poniżej jest fallback do F16.
            ctx_params.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_ENABLED;
            ctx_params.type_k = GGML_TYPE_Q8_0;
            ctx_params.type_v = GGML_TYPE_Q8_0;
        }
        ctx_params.abort_callback = [](void* data) -> bool {
            return static_cast<Session*>(data)->cancel.load();
        };
        ctx_params.abort_callback_data = session;
        return llama_init_from_model(model, ctx_params);
    };

    llama_context* ctx = create_context(true);
    if (ctx == nullptr) {
        LOGW("Nie udało się utworzyć kontekstu z KV Q8_0 + flash attention, próbuję F16");
        ctx = create_context(false);
    }
    if (ctx == nullptr) {
        g_last_error = "nie udało się utworzyć kontekstu modelu (za mało pamięci RAM dla wybranego rozmiaru kontekstu)";
        LOGE("Nie udało się utworzyć kontekstu (n_ctx=%d)", ctx_size);
        llama_model_free(model);
        delete session;
        return 0;
    }

    session->ctx = ctx;
    session->n_ctx = static_cast<int>(llama_n_ctx(ctx));
    session->n_batch = static_cast<int>(llama_n_batch(ctx));

    LOGI("Model wczytany: n_ctx=%d, n_batch=%d, n_ctx_train=%d",
         session->n_ctx, session->n_batch, llama_model_n_ctx_train(model));

    return reinterpret_cast<jlong>(session);
}

JNIEXPORT void JNICALL
Java_com_localllm_llm_LlamaBridge_nativeFreeModel(JNIEnv*, jobject, jlong handle) {
    auto* session = reinterpret_cast<Session*>(handle);
    if (session == nullptr) return;
    if (session->ctx) llama_free(session->ctx);
    if (session->model) llama_model_free(session->model);
    delete session;
    LOGI("Model zwolniony");
}

JNIEXPORT void JNICALL
Java_com_localllm_llm_LlamaBridge_nativeResetCancel(JNIEnv*, jobject, jlong handle) {
    auto* session = reinterpret_cast<Session*>(handle);
    if (session) session->cancel.store(false);
}

JNIEXPORT void JNICALL
Java_com_localllm_llm_LlamaBridge_nativeCancel(JNIEnv*, jobject, jlong handle) {
    auto* session = reinterpret_cast<Session*>(handle);
    if (session) session->cancel.store(true);
}

JNIEXPORT jstring JNICALL
Java_com_localllm_llm_LlamaBridge_nativeApplyChatTemplate(
        JNIEnv* env, jobject, jlong handle, jobjectArray jroles, jobjectArray jcontents,
        jboolean add_assistant, jboolean enable_thinking) {
    auto* session = reinterpret_cast<Session*>(handle);
    if (session == nullptr || session->model == nullptr) {
        return utf8_to_jstring(env, "");
    }

    const jsize n = std::min(env->GetArrayLength(jroles), env->GetArrayLength(jcontents));
    std::vector<std::string> roles(static_cast<size_t>(n));
    std::vector<std::string> contents(static_cast<size_t>(n));
    size_t total_chars = 0;

    for (jsize i = 0; i < n; ++i) {
        auto jr = static_cast<jstring>(env->GetObjectArrayElement(jroles, i));
        auto jc = static_cast<jstring>(env->GetObjectArrayElement(jcontents, i));
        roles[static_cast<size_t>(i)] = jstring_to_utf8(env, jr);
        contents[static_cast<size_t>(i)] = jstring_to_utf8(env, jc);
        if (jr) env->DeleteLocalRef(jr);
        if (jc) env->DeleteLocalRef(jc);
    }

    const char* raw_tmpl = llama_model_chat_template(session->model, nullptr);
    const std::string tmpl_str = raw_tmpl != nullptr ? raw_tmpl : "";

    // Qwen3 i podobne modele obsługują miękkie wyłączanie myślenia przez /no_think.
    // Nie przekazujemy kwargsów do szablonu (C API ich nie ma), więc dopisujemy znacznik
    // do ostatniej wiadomości użytkownika.
    if (enable_thinking != JNI_TRUE && n > 0 &&
        tmpl_str.find("enable_thinking") != std::string::npos) {
        int target = -1;
        for (jsize i = n - 1; i >= 0; --i) {
            if (roles[static_cast<size_t>(i)] == "user") {
                target = static_cast<int>(i);
                break;
            }
        }
        if (target < 0) target = static_cast<int>(n) - 1;
        auto& c = contents[static_cast<size_t>(target)];
        if (c.find("/no_think") == std::string::npos) {
            c += " /no_think";
        }
    }

    for (jsize i = 0; i < n; ++i) {
        total_chars += roles[i].size() + contents[i].size();
    }

    std::vector<llama_chat_message> messages(static_cast<size_t>(n));
    for (jsize i = 0; i < n; ++i) {
        messages[static_cast<size_t>(i)].role = roles[static_cast<size_t>(i)].c_str();
        messages[static_cast<size_t>(i)].content = contents[static_cast<size_t>(i)].c_str();
    }

    std::string result;
    bool ok = false;

    if (!tmpl_str.empty() && n > 0) {
        std::vector<char> buffer(total_chars * 2 + 1024);
        int32_t written = llama_chat_apply_template(
                raw_tmpl, messages.data(), static_cast<size_t>(n),
                add_assistant == JNI_TRUE, buffer.data(), static_cast<int32_t>(buffer.size()));
        if (written > static_cast<int32_t>(buffer.size())) {
            buffer.resize(static_cast<size_t>(written) + 1);
            written = llama_chat_apply_template(
                    raw_tmpl, messages.data(), static_cast<size_t>(n),
                    add_assistant == JNI_TRUE, buffer.data(), static_cast<int32_t>(buffer.size()));
        }
        if (written > 0) {
            result.assign(buffer.data(), static_cast<size_t>(written));
            ok = true;
        }
    }

    if (!ok) {
        // Uniwersalny fallback dla modeli bez rozpoznanego szablonu czatu.
        for (jsize i = 0; i < n; ++i) {
            result += "<|im_start|>";
            result += roles[static_cast<size_t>(i)];
            result += "\n";
            result += contents[static_cast<size_t>(i)];
            result += "<|im_end|>\n";
        }
        if (add_assistant == JNI_TRUE) {
            result += "<|im_start|>assistant\n";
        }
    }

    // Jeśli szablon wstępnie otworzył blok myślenia, przy wyłączonym myśleniu
    // zamykamy go od razu pustą treścią, żeby model przeszedł do odpowiedzi.
    if (enable_thinking != JNI_TRUE) {
        const std::string open_tag = "<think>";
        if (result.size() >= open_tag.size() &&
            result.compare(result.size() - open_tag.size(), open_tag.size(), open_tag) == 0) {
            result.resize(result.size() - open_tag.size());
            result += "\n\n";
        }
    }

    return utf8_to_jstring(env, result);
}

JNIEXPORT jstring JNICALL
Java_com_localllm_llm_LlamaBridge_nativeGenerate(
        JNIEnv* env, jobject, jlong handle, jstring jprompt,
        jfloat temperature, jint top_k, jfloat top_p, jfloat min_p,
        jfloat repeat_penalty, jint max_tokens, jint seed, jobject callback) {
    auto* session = reinterpret_cast<Session*>(handle);
    if (session == nullptr || session->ctx == nullptr || session->vocab == nullptr) {
        return error_json(env, "model nie jest załadowany");
    }
    if (callback == nullptr) {
        return error_json(env, "brak obiektu callback");
    }

    const auto t_start = std::chrono::steady_clock::now();
    auto elapsed_ms = [&]() -> long long {
        return std::chrono::duration_cast<std::chrono::milliseconds>(
                std::chrono::steady_clock::now() - t_start).count();
    };
    auto make_stats = [&](int prompt_tokens, int generated, bool cancelled, bool truncated,
                          int cached_tokens) -> jstring {
        char buf[320];
        std::snprintf(buf, sizeof(buf),
                      "{\"promptTokens\":%d,\"generatedTokens\":%d,\"ms\":%lld,"
                      "\"cancelled\":%s,\"promptTruncated\":%s,\"cachedTokens\":%d}",
                      prompt_tokens, generated, elapsed_ms(),
                      cancelled ? "true" : "false", truncated ? "true" : "false", cached_tokens);
        return utf8_to_jstring(env, buf);
    };

    jclass callback_class = env->GetObjectClass(callback);
    jmethodID on_token = callback_class ? env->GetMethodID(callback_class, "onToken", "(Ljava/lang/String;)V") : nullptr;
    if (on_token == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (callback_class) env->DeleteLocalRef(callback_class);
        return error_json(env, "nieprawidłowy callback");
    }

    if (session->cancel.load()) {
        env->DeleteLocalRef(callback_class);
        return make_stats(0, 0, true, false, 0);
    }

    const std::string prompt = jstring_to_utf8(env, jprompt);
    const int max_new_requested = std::max(1, static_cast<int>(max_tokens));
    const int n_ctx = session->n_ctx;

    // Tokenizacja promptu.
    int32_t n_prompt = -llama_tokenize(session->vocab, prompt.c_str(),
                                       static_cast<int32_t>(prompt.size()),
                                       nullptr, 0, true, true);
    if (n_prompt <= 0) {
        env->DeleteLocalRef(callback_class);
        return error_json(env, "nie udało się przetworzyć tekstu na tokeny (pusty prompt?)");
    }

    std::vector<llama_token> tokens(static_cast<size_t>(n_prompt));
    if (llama_tokenize(session->vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
                       tokens.data(), static_cast<int32_t>(tokens.size()), true, true) < 0) {
        env->DeleteLocalRef(callback_class);
        return error_json(env, "nie udało się przetworzyć tekstu na tokeny");
    }

    // Zostaw miejsce na odpowiedź; w razie potrzeby utnij najstarszą część promptu.
    int max_new = std::min(max_new_requested, std::max(1, n_ctx / 2));
    const int max_prompt = std::max(1, n_ctx - max_new);
    bool truncated = false;
    if (static_cast<int>(tokens.size()) > max_prompt) {
        truncated = true;
        const llama_token bos = llama_vocab_bos(session->vocab);
        const bool has_bos = !tokens.empty() && tokens[0] == bos;
        if (has_bos && max_prompt > 1) {
            std::vector<llama_token> cut;
            cut.reserve(static_cast<size_t>(max_prompt));
            cut.push_back(bos);
            cut.insert(cut.end(), tokens.end() - (max_prompt - 1), tokens.end());
            tokens.swap(cut);
        } else {
            tokens.erase(tokens.begin(), tokens.end() - max_prompt);
        }
        LOGW("Prompt skrócony do %d tokenów (n_ctx=%d)", max_prompt, n_ctx);
    }
    const int n_prompt_tokens = static_cast<int>(tokens.size());

    // Wykorzystanie wspólnego prefiksu z poprzedniego wywołania (cache KV).
    // Historia czatu rośnie z każdą turą, więc zwykle przeliczamy tylko nowy fragment.
    size_t common = 0;
    const size_t max_common = std::min(tokens.size(), session->kv_tokens.size());
    while (common < max_common && tokens[common] == session->kv_tokens[common]) {
        ++common;
    }
    if (common == tokens.size() && common > 0) {
        // Musimy przeliczyć ostatni token promptu, żeby otrzymać logity do próbkowania.
        --common;
    }
    llama_memory_t memory = llama_get_memory(session->ctx);
    if (common > 0) {
        if (!llama_memory_seq_rm(memory, 0, static_cast<llama_pos>(common), -1)) {
            common = 0;
        }
    }
    if (common == 0) {
        llama_memory_clear(memory, true);
        session->kv_tokens.clear();
    } else {
        session->kv_tokens.resize(common);
    }
    const int cached_tokens = static_cast<int>(common);
    if (cached_tokens > 0) {
        LOGI("Ponowne użycie %d tokenów z cache KV (prompt: %d)", cached_tokens, n_prompt_tokens);
    }

    // Łańcuch samplerów.
    auto chain_params = llama_sampler_chain_default_params();
    chain_params.no_perf = true;
    llama_sampler* sampler = llama_sampler_chain_init(chain_params);
    if (sampler == nullptr) {
        env->DeleteLocalRef(callback_class);
        return error_json(env, "nie udało się utworzyć samplera");
    }
    SamplerGuard sampler_guard{sampler};

    const int32_t n_vocab = llama_vocab_n_tokens(session->vocab);
    if (repeat_penalty > 1.0001f) {
        llama_sampler_chain_add(sampler, llama_sampler_init_penalties(
                n_vocab, 64, repeat_penalty, 0.0f, 0.0f));
    }
    if (temperature <= 0.0f) {
        llama_sampler_chain_add(sampler, llama_sampler_init_greedy());
    } else {
        if (top_k > 0) {
            llama_sampler_chain_add(sampler, llama_sampler_init_top_k(static_cast<int32_t>(top_k)));
        }
        if (top_p > 0.0f && top_p < 1.0f) {
            llama_sampler_chain_add(sampler, llama_sampler_init_top_p(top_p, 1));
        }
        if (min_p > 0.0f) {
            llama_sampler_chain_add(sampler, llama_sampler_init_min_p(min_p, 1));
        }
        llama_sampler_chain_add(sampler, llama_sampler_init_temp(temperature));
        const uint32_t use_seed = seed < 0
                ? static_cast<uint32_t>(std::chrono::high_resolution_clock::now().time_since_epoch().count())
                : static_cast<uint32_t>(seed);
        llama_sampler_chain_add(sampler, llama_sampler_init_dist(use_seed));
    }

    llama_batch_ext* batch = llama_batch_ext_init(session->ctx);
    if (batch == nullptr) {
        env->DeleteLocalRef(callback_class);
        return error_json(env, "nie udało się utworzyć batcha");
    }
    BatchGuard batch_guard{batch};

    std::string pending; // bajty niepełnego znaku UTF-8
    bool callback_broken = false;

    auto flush_complete = [&]() {
        const size_t cut = complete_utf8_len(pending);
        if (cut == 0) return;
        jstring piece = utf8_to_jstring(env, pending.substr(0, cut));
        if (piece != nullptr) {
            env->CallVoidMethod(callback, on_token, piece);
            env->DeleteLocalRef(piece);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                session->cancel.store(true);
                callback_broken = true;
            }
        }
        pending.erase(0, cut);
    };

    bool cancelled = false;
    std::string error;

    // 1. Przetwarzanie promptu w kawałkach po n_batch tokenów (tylko od wspólnego prefiksu).
    const int n_batch = session->n_batch > 0 ? session->n_batch : MAX_BATCH_SIZE;
    int pos = static_cast<int>(common);
    for (int off = static_cast<int>(common); off < n_prompt_tokens && error.empty(); off += n_batch) {
        if (session->cancel.load()) { cancelled = true; break; }

        const int chunk = std::min(n_batch, n_prompt_tokens - off);
        llama_batch_ext_clear(batch);
        for (int i = 0; i < chunk; ++i) {
            const int32_t idx = llama_batch_ext_add_token(batch, 0, tokens[static_cast<size_t>(off + i)]);
            if (idx < 0) {
                error = "błąd budowania batcha";
                break;
            }
            const llama_pos p = static_cast<llama_pos>(pos + i);
            llama_batch_ext_set_pos(batch, idx, &p);
        }
        if (!error.empty()) break;

        const bool last_chunk = (off + chunk >= n_prompt_tokens);
        if (last_chunk) {
            llama_batch_ext_set_output_logits(batch, chunk - 1, true);
        }

        const int rc = llama_process(session->ctx, LLAMA_PROCESS_TYPE_DECODE, batch);
        if (rc == 2) { cancelled = true; session->kv_tokens.clear(); break; }
        if (rc != 0) { error = format_context_error(rc); session->kv_tokens.clear(); break; }
        session->kv_tokens.insert(session->kv_tokens.end(),
                                  tokens.begin() + off, tokens.begin() + off + chunk);
        pos += chunk;
    }

    // 2. Generowanie kolejnych tokenów.
    int generated = 0;
    while (error.empty() && !cancelled && !callback_broken && generated < max_new && pos < n_ctx) {
        if (session->cancel.load()) { cancelled = true; break; }

        const llama_token token = llama_sampler_sample(sampler, session->ctx, -1);
        if (token == LLAMA_TOKEN_NULL) {
            error = "model nie zwrócił tokenu";
            break;
        }
        if (llama_vocab_is_eog(session->vocab, token)) {
            break;
        }

        char buf[256];
        int n = llama_token_to_piece(session->vocab, token, buf, sizeof(buf), 0, true);
        if (n < 0) {
            std::vector<char> big(static_cast<size_t>(-n) + 1);
            n = llama_token_to_piece(session->vocab, token, big.data(), static_cast<int32_t>(big.size()), 0, true);
            if (n > 0) {
                pending.append(big.data(), static_cast<size_t>(n));
                flush_complete();
            }
        } else if (n > 0) {
            pending.append(buf, static_cast<size_t>(n));
            flush_complete();
        }

        ++generated;
        if (callback_broken) { cancelled = true; break; }
        if (generated >= max_new) break;

        // Dokładamy wygenerowany token i liczymy logity dla następnego.
        llama_batch_ext_clear(batch);
        const int32_t idx = llama_batch_ext_add_token(batch, 0, token);
        if (idx < 0) {
            error = "błąd budowania batcha";
            break;
        }
        const llama_pos p = static_cast<llama_pos>(pos);
        llama_batch_ext_set_pos(batch, idx, &p);
        llama_batch_ext_set_output_logits(batch, idx, true);

        const int rc = llama_process(session->ctx, LLAMA_PROCESS_TYPE_DECODE, batch);
        if (rc == 2) { cancelled = true; session->kv_tokens.clear(); break; }
        if (rc != 0) { error = format_context_error(rc); session->kv_tokens.clear(); break; }
        session->kv_tokens.push_back(token);
        ++pos;

        if (session->cancel.load()) { cancelled = true; break; }
    }

    // Na końcu można oddać jeszcze kompletny (niepusty) fragment, jeśli taki został.
    if (!callback_broken && error.empty() && !pending.empty() &&
        complete_utf8_len(pending) == pending.size()) {
        jstring piece = utf8_to_jstring(env, pending);
        if (piece != nullptr) {
            env->CallVoidMethod(callback, on_token, piece);
            env->DeleteLocalRef(piece);
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
    }

    env->DeleteLocalRef(callback_class);

    if (!error.empty()) {
        return error_json(env, error);
    }
    return make_stats(n_prompt_tokens, generated, cancelled, truncated, cached_tokens);
}

JNIEXPORT jstring JNICALL
Java_com_localllm_llm_LlamaBridge_nativeModelInfo(JNIEnv* env, jobject, jlong handle) {
    auto* session = reinterpret_cast<Session*>(handle);
    if (session == nullptr || session->model == nullptr) {
        return utf8_to_jstring(env, "{}");
    }

    char desc[256] = {0};
    llama_model_desc(session->model, desc, sizeof(desc));

    const uint64_t params = llama_model_n_params(session->model);
    const int32_t ctx_train = llama_model_n_ctx_train(session->model);
    const int32_t vocab = llama_vocab_n_tokens(session->vocab);

    char buf[512];
    std::snprintf(buf, sizeof(buf),
                  "{\"description\":\"%s\",\"params\":%llu,\"contextTrain\":%d,\"context\":%d,\"vocab\":%d}",
                  json_escape(desc).c_str(), static_cast<unsigned long long>(params),
                  ctx_train, session->n_ctx, vocab);
    return utf8_to_jstring(env, buf);
}

JNIEXPORT jstring JNICALL
Java_com_localllm_llm_LlamaBridge_nativeSystemInfo(JNIEnv* env, jobject) {
    ensure_backend();
    const char* info = llama_print_system_info();
    return utf8_to_jstring(env, info ? info : "");
}

} // extern "C"
