// llama_jni.cpp — JNI-мост к llama.cpp для Arona (native engine, Часть В).
// API привязан к b6214: llama_model_load_from_file / llama_new_context_with_model,
// батч llama_batch_get_one, decode-loop с llama_sampler.
#include <jni.h>
#include <string>
#include <vector>
#include <deque>
#include <chrono>
#include <cstring>
#include <cstdio>
#include <mutex>
#include <atomic>
#include <random>
#include <android/log.h>

#include "llama.h"

#define TAG "AronaLlama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static llama_model *g_model = nullptr;
static llama_context *g_ctx = nullptr;
static std::string g_loadedPath;

// Телеметрия последней генерации + кольцевой лог (для /debug/info).
struct GenStat {
    long long promptMs = 0;
    long long totalMs = 0;
    int tokens = 0;
    int reused = 0;
    double tokPerSec = 0.0;
    std::string stopReason; // eog | end_of_turn | eos | user_turn | max_tokens | error
};
static GenStat g_lastStat;
static std::deque<std::string> g_ringLog;

static void ringLog(const std::string &line) {
    g_ringLog.push_back(line);
    while (g_ringLog.size() > 64) g_ringLog.pop_front();
    LOGI("%s", line.c_str());
}

static void traceStage(const char *stage) {
    LOGI("stage: %s", stage);
}

// jbyteArray из сырых UTF-8 байт std::string (никогда NewStringUTF для кириллицы).
static jbyteArray toByteArray(JNIEnv *env, const std::string &result) {
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(result.size()));
    if (arr && !result.empty()) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(result.size()),
                                reinterpret_cast<const jbyte *>(result.data()));
    }
    return arr;
}

// Один мьютекс на весь движок: load/generate/unload никогда не пересекаются.
static std::mutex g_mutex;
// Принудительная остановка генерации (POST /abort / кнопка СТОП).
static std::atomic<bool> g_abort{false};
static std::string g_backendName = "CPU SIMD";
static int offloadedLayers = 0;
static bool hasVulkanBuffer = false;

static void backendLog(ggml_log_level, const char *line, void *) {
    if (strstr(line, "model buffer size") && strstr(line, "Vulkan") && !strstr(line, "Host")) {
        hasVulkanBuffer = true;
        LOGI("%s", line);
    }
    const char *summary = strstr(line, "offloaded ");
    if (summary) {
        sscanf(summary, "offloaded %d", &offloadedLayers);
        LOGI("%s", line);
    }
}

static bool abortCallback(void * /*data*/) { return !g_abort.load(); }

static long long nowMs() {
    using namespace std::chrono;
    return (long long) duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

// Hex-цифры для распаковки byte-fallback литералов Gemma "<0xD1>".
static int hexVal(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

// Длина завершённой UTF-8 последовательности, начинающейся с lead-byte
// (0 для невалидного/неполного префикса).
static size_t utf8SeqLen(unsigned char lead) {
    if (lead < 0x80) return 1;
    if ((lead & 0xE0) == 0xC0) return 2;
    if ((lead & 0xF0) == 0xE0) return 3;
    if ((lead & 0xF8) == 0xF0) return 4;
    return 0; // continuation byte или 0xF8..0xFF — невалидный старт
}

// Обрезает в конце буфера неполную UTF-8 последовательность и одиночные
// continuation-байты: без этого String(bytes, UTF_8) в Kotlin даёт по одному
// U+FFFD на обрезанный байт.
static void trimIncompleteUtf8Tail(std::string &s) {
    size_t i = 0;
    size_t lastGood = 0;
    while (i < s.size()) {
        unsigned char lead = static_cast<unsigned char>(s[i]);
        size_t len = utf8SeqLen(lead);
        if (len == 0 || i + len > s.size()) break;
        bool ok = true;
        for (size_t k = 1; k < len; ++k) {
            unsigned char cont = static_cast<unsigned char>(s[i + k]);
            if ((cont & 0xC0) != 0x80) { ok = false; break; }
        }
        if (!ok) break;
        i += len;
        lastGood = i;
    }
    s.resize(lastGood);
}

static std::vector<llama_token> cachedTokens;

static void freeAll() {
    cachedTokens.clear();
    if (g_ctx) { llama_free(g_ctx); g_ctx = nullptr; }
    if (g_model) { llama_model_free(g_model); g_model = nullptr; }
    g_loadedPath.clear();
}

// Explicitly reset the context on a cache miss.
static void clearKv() {
    if (g_ctx) llama_memory_clear(llama_get_memory(g_ctx), true);
}

static const char *getChars(JNIEnv *env, jstring s, std::string &storage) {
    if (!s) return "";
    const char *c = env->GetStringUTFChars(s, nullptr);
    if (!c) return "";
    storage.assign(c);
    env->ReleaseStringUTFChars(s, c);
    return storage.c_str();
}

// Промпт приходит из Kotlin как jbyteArray (prompt.toByteArray(UTF_8)) —
// НИКАКОГО GetStringUTFChars: он отдаёт Modified UTF-8 и портит русские
// буквы на входе в токенизатор (первое слово цело, дальше цепочка U+FFFD).
static bool bytesFromArray(JNIEnv *env, jbyteArray arr, std::string &out) {
    if (!arr) return false;
    jsize len = env->GetArrayLength(arr);
    if (len <= 0) return false;
    out.resize((size_t) len);
    env->GetByteArrayRegion(arr, 0, len,
        reinterpret_cast<jbyte *>(&out[0]));
    return env->ExceptionCheck() == JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_shittim_arona_LlamaEngine_nativeLoad(
        JNIEnv *env, jobject thiz, jstring modelPath, jint contextSize, jint gpuLayers, jboolean flash, jboolean resident) {
    std::lock_guard<std::mutex> lock(g_mutex);
    traceStage("load:start");
    std::string path;
    const char *mp = getChars(env, modelPath, path);
    if (!mp || !*mp) { LOGE("empty model path"); return JNI_FALSE; }

    freeAll();

    llama_log_set(backendLog, nullptr);
    offloadedLayers = 0;
    hasVulkanBuffer = false;
    llama_model_params mparams = llama_model_default_params();
    // Zero layers alone still permits op_offload to schedule work on Vulkan.
    static ggml_backend_dev_t cpuOnly[] = {nullptr};
    if (gpuLayers == 0) mparams.devices = cpuOnly;
    mparams.n_gpu_layers = gpuLayers;
    mparams.use_mmap = true;
    g_model = llama_model_load_from_file(mp, mparams);
    if (!g_model) { LOGE("model load failed"); traceStage("load:failed"); return JNI_FALSE; }

    if (gpuLayers > 0 && (!hasVulkanBuffer || offloadedLayers <= 0)) {
        LOGE("Requested GPU offload unavailable");
        freeAll();
        return JNI_FALSE;
    }
    llama_context_params cparams = llama_context_default_params();
    // Snapdragon 8 Elite: 6 потоков + короткий контекст = быстрый prefill.
    cparams.n_ctx = contextSize > 0 ? (uint32_t) contextSize : 2048;
    cparams.n_threads = 6;
    cparams.n_threads_batch = 6;
    cparams.offload_kqv = gpuLayers > 0 && resident;
    cparams.op_offload = gpuLayers >= 99 && resident;
    // The vector path also handles prompt tokens on Adreno. Large matrix
    // dispatches can exceed the mobile driver timeout on long prompts.
    cparams.n_batch = gpuLayers > 0 ? (resident ? 1 : 32) : 128;
    cparams.n_ubatch = cparams.n_batch;
    cparams.cb_eval = nullptr;
    if (flash) {
        cparams.flash_attn = true;
        cparams.type_k = GGML_TYPE_Q8_0;
        cparams.type_v = GGML_TYPE_Q8_0;
    }
    g_ctx = llama_init_from_model(g_model, cparams);
    g_backendName = (gpuLayers > 0 && g_ctx) ? "Vulkan " + std::to_string(offloadedLayers) : "CPU SIMD";
    traceStage(gpuLayers > 0 ? "load:backend-vulkan" : "load:backend-cpu");
    if (!g_ctx) {
        LOGE("context create failed");
        llama_model_free(g_model);
        g_model = nullptr;
        return JNI_FALSE;
    }
    g_loadedPath = mp;
    LOGI("model loaded (ctx=%d gpuLayers=%d)", (int) cparams.n_ctx, (int) gpuLayers);
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_shittim_arona_LlamaEngine_nativeUnload(JNIEnv *env, jobject thiz) {
    std::lock_guard<std::mutex> lock(g_mutex);
    traceStage("unload");
    freeAll();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_shittim_arona_LlamaEngine_nativeIsLoaded(JNIEnv *env, jobject thiz) {
    return (g_model != nullptr && g_ctx != nullptr) ? JNI_TRUE : JNI_FALSE;
}

// Токенизация фрагмента текста в вектор токенов (add_bos по флагу).
// В b6214 llama_tokenize принимает vocab, а не модель.
// ВАЖНО: add_special=true и parse_special=true обязательны — иначе
// <start_of_turn>/<end_of_turn> токенизируются как обычный текст и
// Gemma 2 теряет структуру диалога (сброс на стандартное приветствие).
static std::vector<llama_token> tokenize(const llama_model *model, const std::string &text, bool add_bos) {
    const llama_vocab *vocab = llama_model_get_vocab(model);
    int n = llama_tokenize(vocab, text.c_str(), (int32_t) text.size(), nullptr, 0, add_bos, true);
    if (n < 0) n = -n;
    std::vector<llama_token> tok((size_t) n);
    int m = llama_tokenize(vocab, text.c_str(), (int32_t) text.size(), tok.data(), n, add_bos, true);
    if (m < 0) tok.clear();
    else tok.resize((size_t) m);
    return tok;
}

// Генерация полного ответа; промпт приходит jbyteArray'ом (UTF-8 из Kotlin).
// Возвращает jbyteArray с сырыми UTF-8 байтами (кириллица безопасна).
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_shittim_arona_LlamaEngine_nativeGenerate(
        JNIEnv *env, jobject thiz, jbyteArray promptBytes, jint maxTokens, jfloat temperature, jint topK, jfloat topP, jboolean reuse) try {
    std::lock_guard<std::mutex> lock(g_mutex);
    g_abort.store(false);
    traceStage("generate:start");
    if (!g_model || !g_ctx) { traceStage("generate:no-model"); return toByteArray(env, ""); }
    std::string prompt;
    if (!bytesFromArray(env, promptBytes, prompt) || prompt.empty()) {
        traceStage("generate:empty-prompt");
        return toByteArray(env, "");
    }

    traceStage("tokenize");
    std::vector<llama_token> tokens = tokenize(g_model, prompt, true);
    if (tokens.empty()) { traceStage("generate:no-tokens"); return toByteArray(env, ""); }

    int nctx = (int) llama_n_ctx(g_ctx);
    int limit = maxTokens > 0 ? maxTokens : 256;
    if ((int) tokens.size() + limit > nctx) limit = nctx - (int) tokens.size();
    if (limit <= 0) { traceStage("generate:no-room"); return toByteArray(env, ""); }

    long long t0 = nowMs();
    // Only reuse a contiguous, matching sequence. Re-evaluate the last input
    // token for logits, even when the prompt is exactly the same.
    auto mem = llama_get_memory(g_ctx);
    size_t common = 0;
    if (reuse && !cachedTokens.empty() && llama_memory_seq_pos_min(mem, 0) == 0 &&
            llama_memory_seq_pos_max(mem, 0) == (llama_pos)cachedTokens.size() - 1) {
        while (common + 1 < tokens.size() && common < cachedTokens.size() &&
               tokens[common] == cachedTokens[common]) ++common;
        if (common && !llama_memory_seq_rm(mem, 0, (llama_pos)common, -1)) common = 0;
    }
    cachedTokens.clear();
    if (!common) clearKv();
    g_lastStat.reused = (int)common;

    // Prefill чанками по n_batch: никогда не превышаем GGML_ASSERT(batch.n_tokens <= n_batch).
    const int32_t chunk = (int32_t) llama_n_batch(g_ctx);
    llama_batch batch = llama_batch_init(chunk, 0, 1);
    bool prefillOk = true;
    for (size_t off = common; off < tokens.size() && prefillOk; off += (size_t) chunk) {
        if (g_abort.load()) { prefillOk = false; break; }
        int32_t n = (int32_t) std::min<size_t>((size_t) chunk, tokens.size() - off);
        batch.n_tokens = n;
        for (int32_t i = 0; i < n; ++i) {
            batch.token[i] = tokens[off + (size_t) i];
            batch.pos[i] = (llama_pos) (off + (size_t) i);
            batch.n_seq_id[i] = 1;
            batch.seq_id[i][0] = 0;
            batch.logits[i] = (i == n - 1) ? 1 : 0;
        }
        if (llama_decode(g_ctx, batch)) { prefillOk = false; break; }
        traceStage("prompt_decode:chunk");
    }
    llama_batch_free(batch);
    if (!prefillOk) {
        LOGE("prefill decode failed");
        g_lastStat.stopReason = "error";
        traceStage("generate:prefill-error");
        return toByteArray(env, "");
    }
    long long promptMs = nowMs() - t0;
    traceStage("token_loop");

    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    llama_sampler *smpl = llama_sampler_chain_init(sparams);
    // Против повторов и «однотипного приветствия»: штрафы + случайный seed.
    llama_sampler_chain_add(smpl, llama_sampler_init_penalties(64, 1.15f, 0.0f, 0.0f));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(topK));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(topP, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist((uint32_t) std::random_device{}()));

    const llama_vocab *vocab = llama_model_get_vocab(g_model);
    llama_token ntok = llama_sampler_sample(smpl, g_ctx, -1);

    // ВАЖНО: токены в текст превращаем ТОЛЬКО через сырые байты в единый
    // out_bytes на всю генерацию. Никаких NewStringUTF/NewString/wstring
    // и никаких onToken-колбэков внутри цикла: однобайтовые byte-fallback
    // токены Gemma 2 иначе дают по одному U+FFFD на байт ("Я ?").
    char piece[512];
    std::vector<uint8_t> out_bytes;
    std::string stopReason = "max_tokens";
    int generated = 0;
    for (int i = 0; i < limit; ++i) {
        // 0) Принудительный abort (POST /abort / кнопка СТОП / таймаут фронта).
        if (g_abort.load()) { stopReason = "aborted"; traceStage("generate:aborted"); break; }
        // 1) EOG-токен словаря (EOS / <end_of_turn> у Gemma) — жёсткая остановка.
        if (llama_vocab_is_eog(vocab, ntok)) { stopReason = "eog"; break; }
        traceStage("detokenize");
        // special=true по ТЗ: piece отдаётся как есть (включая спец-токены,
        // которые ниже режутся по стоп-маркерам в байтах).
        {
            int n = llama_token_to_piece(vocab, ntok, piece, (int32_t) sizeof(piece), 0, true);
            if (n < 0) {
                std::vector<char> big((size_t) -n);
                n = llama_token_to_piece(vocab, ntok, big.data(), (int32_t) big.size(), 0, true);
                if (n > 0) out_bytes.insert(out_bytes.end(),
                    reinterpret_cast<uint8_t *>(big.data()),
                    reinterpret_cast<uint8_t *>(big.data()) + n);
            } else if (n > 0) {
                out_bytes.insert(out_bytes.end(),
                    reinterpret_cast<uint8_t *>(piece),
                    reinterpret_cast<uint8_t *>(piece) + n);
            }
        }
        generated++;

        // 2) Текстовые стоп-маркеры: модель дописала чужой ход / закрыла ответ.
        {
            std::string probe(reinterpret_cast<const char *>(out_bytes.data()), out_bytes.size());
            if (probe.find("<end_of_turn>") != std::string::npos) { stopReason = "end_of_turn"; break; }
            if (probe.find("<eos>") != std::string::npos) { stopReason = "eos"; break; }
            if (probe.find("user\n") != std::string::npos) { stopReason = "user_turn"; break; }
            if (probe.find("<start_of_turn>") != std::string::npos) { stopReason = "user_turn"; break; }
        }

        llama_batch b2 = llama_batch_get_one(&ntok, 1);
        if (llama_decode(g_ctx, b2)) { stopReason = "error"; break; }
        tokens.push_back(ntok);
        ntok = llama_sampler_sample(smpl, g_ctx, -1);
    }
    llama_sampler_free(smpl);
    if (stopReason != "error" && stopReason != "aborted") cachedTokens.swap(tokens);

    // Обрезаем стоп-маркеры и всё после них в сырых байтах (до конверсии).
    std::string raw_bytes(reinterpret_cast<const char *>(out_bytes.data()), out_bytes.size());
    {
        const char *marks[] = {"<end_of_turn>", "<eos>", "<start_of_turn>"};
        size_t cut = std::string::npos;
        for (const char *m : marks) {
            size_t p = raw_bytes.find(m);
            if (p != std::string::npos && (cut == std::string::npos || p < cut)) cut = p;
        }
        size_t pu = raw_bytes.find("user\n");
        if (pu != std::string::npos && (cut == std::string::npos || pu < cut)) cut = pu;
        if (cut != std::string::npos) raw_bytes = raw_bytes.substr(0, cut);
        // Ведущий/хвостовой пробельный мусор после обрезки — тоже в байтах
        // (пробелы/переводы строк ASCII-безопасны для UTF-8 накопителя).
        size_t b = raw_bytes.find_first_not_of(" \t\r\n");
        size_t e = raw_bytes.find_last_not_of(" \t\r\n");
        raw_bytes = (b == std::string::npos) ? std::string()
            : raw_bytes.substr(b, e - b + 1);
    }
    // Если max_tokens оборвал генерацию посреди символа — режем неполный хвост,
    // иначе Kotlin получит по U+FFFD на каждый висячий байт.
    trimIncompleteUtf8Tail(raw_bytes);
    std::string out = raw_bytes;

    long long totalMs = nowMs() - t0;
    double genSec = (totalMs - promptMs) / 1000.0;
    g_lastStat.promptMs = promptMs;
    g_lastStat.totalMs = totalMs;
    g_lastStat.tokens = generated;
    g_lastStat.tokPerSec = genSec > 0.001 ? (generated / genSec) : 0.0;
    g_lastStat.stopReason = stopReason;
    {
        char line[256];
        snprintf(line, sizeof(line),
                 "gen prompt=%lldms total=%lldms tokens=%d tok/s=%.1f stop=%s",
                 promptMs, totalMs, generated, g_lastStat.tokPerSec, stopReason.c_str());
        ringLog(line);
    }

    traceStage("generate:done");
    // Единственная конверсия байты→jbyteArray — здесь, после обрезки.
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(out.size()));
    if (arr && !out.empty()) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(out.size()),
                                reinterpret_cast<const jbyte *>(out.data()));
    }
    return arr;
} catch (const std::exception &error) {
    LOGE("Native generation failed: %s", error.what());
    const bool lost = std::strstr(error.what(), "DeviceLost") != nullptr;
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), lost ? "DeviceLost" : "Backend failure");
    return nullptr;
}

// Принудительная остановка текущей генерации (POST /abort, кнопка СТОП).
extern "C" JNIEXPORT void JNICALL
Java_com_shittim_arona_LlamaEngine_nativeAbortGeneration(JNIEnv *env, jobject thiz) {
    g_abort.store(true);
    traceStage("abort:requested");
    (void) abortCallback;
}

// JSON-снимок телеметрии + кольцевого лога для GET /debug/info (jbyteArray).
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_shittim_arona_LlamaEngine_nativeDebugStats(JNIEnv *env, jobject thiz) {
    std::lock_guard<std::mutex> lock(g_mutex);
    std::string logs;
    for (const auto &l : g_ringLog) { logs += l; logs += "\n"; }
    while (!logs.empty() && logs.back() == '\n') logs.pop_back();
    char head[512];
    snprintf(head, sizeof(head),
             "{\"reused\": %d, \"prompt_ms\": %lld, \"total_ms\": %lld, \"tokens\": %d, "
             "\"tok_per_sec\": %.2f, \"stop_reason\": \"%s\", \"backend\": \"%s\", \"logs\": \"",
             g_lastStat.reused, g_lastStat.promptMs, g_lastStat.totalMs, g_lastStat.tokens,
             g_lastStat.tokPerSec, g_lastStat.stopReason.c_str(), g_backendName.c_str());
    std::string esc;
    for (char c : logs) {
        if (c == '"') esc += "\\\"";
        else if (c == '\\') esc += "\\\\";
        else if (c == '\n') esc += "\\n";
        else esc += c;
    }
    std::string js = std::string(head) + esc + "\"}";
    return toByteArray(env, js);
}
