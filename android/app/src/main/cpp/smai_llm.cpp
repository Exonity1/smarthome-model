// JNI bridge between Kotlin (com.exo.smai.llm.LlamaNative) and llama.cpp.
//
// Features:
//  - load a GGUF model directly out of the APK (file descriptor + offset of an uncompressed asset)
//    or from a normal file path
//  - format a chat with the chat template embedded in the GGUF
//  - generate text, optionally constrained by a GBNF grammar (used for reliable function calling)
//  - reuse the KV cache across turns (only the new part of the prompt is evaluated)
//  - stream complete UTF-8 chunks back to Kotlin, cancellable

#include <jni.h>

#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include <unistd.h>

#include "llama.h"

#ifdef __ANDROID__
#include <android/log.h>
#define LOG_TAG "smai-llm"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#else
#define LOGI(...) (fprintf(stderr, "[I] " __VA_ARGS__), fputc('\n', stderr))
#define LOGW(...) (fprintf(stderr, "[W] " __VA_ARGS__), fputc('\n', stderr))
#define LOGE(...) (fprintf(stderr, "[E] " __VA_ARGS__), fputc('\n', stderr))
#endif

namespace {

struct Engine {
    llama_model *       model = nullptr;
    llama_context *     ctx   = nullptr;
    const llama_vocab * vocab = nullptr;
    FILE *              fp    = nullptr;  // kept open while the model is alive when loaded from an fd

    std::vector<llama_token> cached;      // tokens currently in the KV cache (sequence 0)
    std::atomic<bool>        cancel{false};
    std::mutex               mtx;         // one generation at a time

    // stats of the last generate() call
    int    lastPromptTokens   = 0;
    int    lastReusedTokens   = 0;
    int    lastGenTokens      = 0;
    double lastPromptSeconds  = 0;
    double lastGenSeconds     = 0;
};

void llama_log_to_logcat(ggml_log_level level, const char * text, void * /*user*/) {
    // llama.cpp is chatty at INFO level; keep warnings and errors only
    if (level == GGML_LOG_LEVEL_ERROR) {
        LOGE("%s", text);
    } else if (level == GGML_LOG_LEVEL_WARN) {
        LOGW("%s", text);
    }
}

void throwJava(JNIEnv * env, const std::string & msg) {
    jclass cls = env->FindClass("java/lang/IllegalStateException");
    if (cls) env->ThrowNew(cls, msg.c_str());
}

std::string bytesToString(JNIEnv * env, jbyteArray arr) {
    if (!arr) return {};
    const jsize n = env->GetArrayLength(arr);
    std::string s(static_cast<size_t>(n), '\0');
    if (n > 0) env->GetByteArrayRegion(arr, 0, n, reinterpret_cast<jbyte *>(&s[0]));
    return s;
}

jbyteArray stringToBytes(JNIEnv * env, const std::string & s) {
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(s.size()));
    if (arr && !s.empty()) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(s.size()), reinterpret_cast<const jbyte *>(s.data()));
    }
    return arr;
}

// Length of the longest prefix of s[from..] that ends on a complete UTF-8 sequence.
size_t completeUtf8End(const std::string & s, size_t from) {
    size_t end = s.size();
    // walk back at most 3 bytes looking for a lead byte whose sequence is incomplete
    for (size_t back = 1; back <= 4 && back <= end - from; ++back) {
        const auto c = static_cast<unsigned char>(s[end - back]);
        if ((c & 0xC0) == 0x80) continue;  // continuation byte, keep looking for the lead
        size_t need = 1;
        if ((c & 0xE0) == 0xC0) need = 2;
        else if ((c & 0xF0) == 0xE0) need = 3;
        else if ((c & 0xF8) == 0xF0) need = 4;
        return back < need ? end - back : end;
    }
    return end;
}

std::string tokenToPiece(const llama_vocab * vocab, llama_token tok) {
    char buf[256];
    int n = llama_token_to_piece(vocab, tok, buf, sizeof(buf), 0, false);
    if (n < 0) {
        std::string big(static_cast<size_t>(-n), '\0');
        n = llama_token_to_piece(vocab, tok, &big[0], -n, 0, false);
        big.resize(n > 0 ? static_cast<size_t>(n) : 0);
        return big;
    }
    return std::string(buf, static_cast<size_t>(n));
}

bool tokenize(const llama_vocab * vocab, const std::string & text, std::vector<llama_token> & out) {
    int n = -llama_tokenize(vocab, text.data(), static_cast<int32_t>(text.size()), nullptr, 0, true, true);
    if (n <= 0) return false;
    out.resize(static_cast<size_t>(n));
    n = llama_tokenize(vocab, text.data(), static_cast<int32_t>(text.size()), out.data(), n, true, true);
    if (n < 0) return false;
    out.resize(static_cast<size_t>(n));
    return true;
}

llama_sampler * makeChain(float temperature, uint32_t seed) {
    auto params = llama_sampler_chain_default_params();
    params.no_perf = true;
    llama_sampler * chain = llama_sampler_chain_init(params);
    if (temperature <= 0.0f) {
        llama_sampler_chain_add(chain, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(chain, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(chain, llama_sampler_init_min_p(0.05f, 1));
        llama_sampler_chain_add(chain, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(chain, llama_sampler_init_dist(seed));
    }
    return chain;
}

Engine * finishLoad(JNIEnv * env, llama_model * model, FILE * fp, jint nCtx, jint nThreads) {
    if (!model) {
        if (fp) fclose(fp);
        throwJava(env, "Modell konnte nicht geladen werden (GGUF defekt oder Architektur nicht unterstützt)");
        return nullptr;
    }
    auto cparams = llama_context_default_params();
    cparams.n_ctx           = static_cast<uint32_t>(nCtx);
    cparams.n_batch         = 256;
    cparams.n_ubatch        = 256;
    cparams.n_threads       = nThreads;
    cparams.n_threads_batch = nThreads;
    cparams.no_perf         = true;

    llama_context * ctx = llama_init_from_model(model, cparams);
    if (!ctx) {
        llama_model_free(model);
        if (fp) fclose(fp);
        throwJava(env, "llama_init_from_model fehlgeschlagen (zu wenig Speicher?)");
        return nullptr;
    }
    auto * e  = new Engine();
    e->model  = model;
    e->ctx    = ctx;
    e->vocab  = llama_model_get_vocab(model);
    e->fp     = fp;
    LOGI("model loaded: n_ctx=%u threads=%d", llama_n_ctx(ctx), nThreads);
    return e;
}

}  // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_exo_smai_llm_LlamaNative_nativeInit(JNIEnv *, jobject) {
    llama_log_set(llama_log_to_logcat, nullptr);
    llama_backend_init();
}

JNIEXPORT jstring JNICALL
Java_com_exo_smai_llm_LlamaNative_nativeSystemInfo(JNIEnv * env, jobject) {
    return env->NewStringUTF(llama_print_system_info());
}

// Load from an open file descriptor (e.g. AssetFileDescriptor of an uncompressed asset inside the APK).
// The fd is duplicated, so the caller may close its copy afterwards.
JNIEXPORT jlong JNICALL
Java_com_exo_smai_llm_LlamaNative_nativeLoadFromFd(JNIEnv * env, jobject, jint fd, jlong offset,
                                                   jint nCtx, jint nThreads) {
    const int dupFd = dup(fd);
    if (dupFd < 0) {
        throwJava(env, "dup(fd) fehlgeschlagen");
        return 0;
    }
    FILE * fp = fdopen(dupFd, "rb");
    if (!fp) {
        close(dupFd);
        throwJava(env, "fdopen fehlgeschlagen");
        return 0;
    }
    if (fseeko(fp, static_cast<off_t>(offset), SEEK_SET) != 0) {
        fclose(fp);
        throwJava(env, "fseek auf Asset-Offset fehlgeschlagen");
        return 0;
    }
    auto mparams = llama_model_default_params();
    // mmap requires the tensor data to be 32-byte aligned within the APK file. AGP only guarantees
    // 4-byte alignment for uncompressed assets, so fall back to reading into RAM if it is not.
    const bool aligned = (offset % 32) == 0;
    mparams.load_mode = aligned ? LLAMA_LOAD_MODE_MMAP : LLAMA_LOAD_MODE_NONE;
    LOGI("loading model from fd at offset %lld (mmap=%d)", static_cast<long long>(offset), aligned ? 1 : 0);

    llama_model * model = llama_model_load_from_file_ptr(fp, mparams);
    if (!model && aligned) {
        // e.g. GGUF with unusual internal alignment: retry without mmap
        LOGW("mmap load failed, retrying without mmap");
        fseeko(fp, static_cast<off_t>(offset), SEEK_SET);
        mparams.load_mode = LLAMA_LOAD_MODE_NONE;
        model = llama_model_load_from_file_ptr(fp, mparams);
    }
    return reinterpret_cast<jlong>(finishLoad(env, model, fp, nCtx, nThreads));
}

JNIEXPORT jlong JNICALL
Java_com_exo_smai_llm_LlamaNative_nativeLoadFromPath(JNIEnv * env, jobject, jstring jpath, jint nCtx, jint nThreads) {
    const char * path = env->GetStringUTFChars(jpath, nullptr);
    auto mparams = llama_model_default_params();
    llama_model * model = llama_model_load_from_file(path, mparams);
    env->ReleaseStringUTFChars(jpath, path);
    return reinterpret_cast<jlong>(finishLoad(env, model, nullptr, nCtx, nThreads));
}

JNIEXPORT void JNICALL
Java_com_exo_smai_llm_LlamaNative_nativeFree(JNIEnv *, jobject, jlong handle) {
    auto * e = reinterpret_cast<Engine *>(handle);
    if (!e) return;
    e->cancel = true;
    std::lock_guard<std::mutex> lock(e->mtx);
    llama_free(e->ctx);
    llama_model_free(e->model);
    if (e->fp) fclose(e->fp);
    delete e;
}

JNIEXPORT void JNICALL
Java_com_exo_smai_llm_LlamaNative_nativeCancel(JNIEnv *, jobject, jlong handle) {
    auto * e = reinterpret_cast<Engine *>(handle);
    if (e) e->cancel = true;
}

JNIEXPORT jint JNICALL
Java_com_exo_smai_llm_LlamaNative_nativeContextSize(JNIEnv *, jobject, jlong handle) {
    auto * e = reinterpret_cast<Engine *>(handle);
    return e ? static_cast<jint>(llama_n_ctx(e->ctx)) : 0;
}

JNIEXPORT jint JNICALL
Java_com_exo_smai_llm_LlamaNative_nativeCountTokens(JNIEnv * env, jobject, jlong handle, jbyteArray jtext) {
    auto * e = reinterpret_cast<Engine *>(handle);
    if (!e) return 0;
    std::vector<llama_token> toks;
    return tokenize(e->vocab, bytesToString(env, jtext), toks) ? static_cast<jint>(toks.size()) : 0;
}

// Format a chat using the template stored in the GGUF (falls back to chatml).
// roles/contents: parallel arrays; contents are UTF-8 byte arrays.
JNIEXPORT jbyteArray JNICALL
Java_com_exo_smai_llm_LlamaNative_nativeFormatChat(JNIEnv * env, jobject, jlong handle, jobjectArray jroles,
                                                   jobjectArray jcontents, jboolean addAssistant) {
    auto * e = reinterpret_cast<Engine *>(handle);
    if (!e) {
        throwJava(env, "Engine nicht geladen");
        return nullptr;
    }
    const jsize n = env->GetArrayLength(jroles);
    std::vector<std::string> roles(n), contents(n);
    std::vector<llama_chat_message> msgs(n);
    for (jsize i = 0; i < n; ++i) {
        auto jr = static_cast<jstring>(env->GetObjectArrayElement(jroles, i));
        const char * r = env->GetStringUTFChars(jr, nullptr);
        roles[i] = r;
        env->ReleaseStringUTFChars(jr, r);
        env->DeleteLocalRef(jr);
        auto jc = static_cast<jbyteArray>(env->GetObjectArrayElement(jcontents, i));
        contents[i] = bytesToString(env, jc);
        env->DeleteLocalRef(jc);
    }
    for (jsize i = 0; i < n; ++i) msgs[i] = {roles[i].c_str(), contents[i].c_str()};

    const char * tmpl = llama_model_chat_template(e->model, nullptr);
    size_t total = 256;
    for (auto & c : contents) total += c.size() + 64;
    std::vector<char> buf(total * 2);
    int32_t len = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), addAssistant, buf.data(),
                                            static_cast<int32_t>(buf.size()));
    if (len < 0 && tmpl != nullptr) {
        LOGW("chat template of the model not supported by llama_chat_apply_template, using chatml");
        tmpl = "chatml";
        len  = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), addAssistant, buf.data(),
                                         static_cast<int32_t>(buf.size()));
    }
    if (len > static_cast<int32_t>(buf.size())) {
        buf.resize(static_cast<size_t>(len));
        len = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), addAssistant, buf.data(),
                                        static_cast<int32_t>(buf.size()));
    }
    if (len < 0) {
        throwJava(env, "Chat-Template konnte nicht angewendet werden");
        return nullptr;
    }
    return stringToBytes(env, std::string(buf.data(), static_cast<size_t>(len)));
}

// Generate a completion for the (already formatted) prompt.
//  grammar: GBNF (UTF-8) or null/empty for free text
//  listener: object with method `boolean onPiece(byte[])`; return false to stop
// Returns the full generated text as UTF-8 bytes.
JNIEXPORT jbyteArray JNICALL
Java_com_exo_smai_llm_LlamaNative_nativeGenerate(JNIEnv * env, jobject, jlong handle, jbyteArray jprompt,
                                                 jbyteArray jgrammar, jint maxTokens, jfloat temperature,
                                                 jint seed, jobject listener) {
    auto * e = reinterpret_cast<Engine *>(handle);
    if (!e) {
        throwJava(env, "Engine nicht geladen");
        return nullptr;
    }
    std::lock_guard<std::mutex> lock(e->mtx);
    e->cancel = false;

    jmethodID onPiece = nullptr;
    if (listener) {
        jclass cls = env->GetObjectClass(listener);
        onPiece    = env->GetMethodID(cls, "onPiece", "([B)Z");
        env->DeleteLocalRef(cls);
        if (!onPiece) return nullptr;  // NoSuchMethodError pending
    }

    const std::string prompt  = bytesToString(env, jprompt);
    const std::string grammar = bytesToString(env, jgrammar);

    std::vector<llama_token> tokens;
    if (!tokenize(e->vocab, prompt, tokens) || tokens.empty()) {
        throwJava(env, "Tokenisierung fehlgeschlagen");
        return nullptr;
    }
    const int nCtx = static_cast<int>(llama_n_ctx(e->ctx));
    if (static_cast<int>(tokens.size()) + maxTokens > nCtx) {
        throwJava(env, "Prompt zu lang für den Kontext (" + std::to_string(tokens.size()) + " + " +
                           std::to_string(maxTokens) + " > " + std::to_string(nCtx) + " Tokens)");
        return nullptr;
    }

    // ---- KV cache reuse: keep the common prefix, evaluate only the rest ----
    size_t keep = 0;
    while (keep < e->cached.size() && keep < tokens.size() && e->cached[keep] == tokens[keep]) ++keep;
    if (keep == tokens.size()) --keep;  // need at least one token to get fresh logits
    llama_memory_t mem = llama_get_memory(e->ctx);
    if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(keep), -1)) {
        // some architectures (sliding window / recurrent) cannot drop a partial sequence
        llama_memory_clear(mem, true);
        keep = 0;
    }
    e->cached.resize(keep);

    const auto t0 = std::chrono::steady_clock::now();
    const int nBatch = 256;
    for (size_t i = keep; i < tokens.size(); i += nBatch) {
        const int n = static_cast<int>(std::min(tokens.size() - i, static_cast<size_t>(nBatch)));
        if (e->cancel) break;
        const int rc = llama_decode(e->ctx, llama_batch_get_one(&tokens[i], n));
        if (rc != 0) {
            llama_memory_clear(mem, true);
            e->cached.clear();
            throwJava(env, "llama_decode (Prompt) fehlgeschlagen: " + std::to_string(rc));
            return nullptr;
        }
        e->cached.insert(e->cached.end(), tokens.begin() + i, tokens.begin() + i + n);
    }
    const auto t1 = std::chrono::steady_clock::now();
    e->lastPromptTokens  = static_cast<int>(tokens.size());
    e->lastReusedTokens  = static_cast<int>(keep);
    e->lastPromptSeconds = std::chrono::duration<double>(t1 - t0).count();

    // ---- sampling setup ----
    llama_sampler * chain = makeChain(temperature, static_cast<uint32_t>(seed));
    llama_sampler * gram  = nullptr;
    if (!grammar.empty()) {
        gram = llama_sampler_init_grammar(e->vocab, grammar.c_str(), "root");
        if (!gram) {
            llama_sampler_free(chain);
            throwJava(env, "GBNF-Grammatik ungültig");
            return nullptr;
        }
    }
    const int nVocab = llama_vocab_n_tokens(e->vocab);
    std::vector<llama_token_data> cand(static_cast<size_t>(nVocab));

    std::string out;
    size_t emitted = 0;
    int generated = 0;
    bool stoppedByListener = false;

    while (generated < maxTokens && !e->cancel) {
        const float * logits = llama_get_logits_ith(e->ctx, -1);
        for (llama_token t = 0; t < nVocab; ++t) cand[t] = {t, logits[t], 0.0f};
        llama_token_data_array arr = {cand.data(), cand.size(), -1, false};

        llama_token tok;
        if (gram) {
            // Fast path: sample without grammar, then check the token against the grammar.
            // Only if it is rejected, apply the (expensive) grammar mask over the whole vocabulary.
            llama_sampler_apply(chain, &arr);
            tok = arr.data[arr.selected].id;
            llama_token_data single = {tok, 1.0f, 0.0f};
            llama_token_data_array one = {&single, 1, -1, false};
            llama_sampler_apply(gram, &one);
            if (std::isinf(single.logit) && single.logit < 0) {
                for (llama_token t = 0; t < nVocab; ++t) cand[t] = {t, logits[t], 0.0f};
                arr = {cand.data(), cand.size(), -1, false};
                llama_sampler_apply(gram, &arr);
                llama_sampler_apply(chain, &arr);
                tok = arr.data[arr.selected].id;
            }
            llama_sampler_accept(gram, tok);
        } else {
            llama_sampler_apply(chain, &arr);
            tok = arr.data[arr.selected].id;
        }
        llama_sampler_accept(chain, tok);

        if (llama_vocab_is_eog(e->vocab, tok)) break;

        out += tokenToPiece(e->vocab, tok);
        ++generated;

        const size_t end = completeUtf8End(out, emitted);
        if (listener && end > emitted) {
            jbyteArray chunk = stringToBytes(env, out.substr(emitted, end - emitted));
            const jboolean cont = env->CallBooleanMethod(listener, onPiece, chunk);
            env->DeleteLocalRef(chunk);
            emitted = end;
            if (env->ExceptionCheck()) break;
            if (!cont) {
                stoppedByListener = true;
            }
        }

        if (llama_decode(e->ctx, llama_batch_get_one(&tok, 1)) != 0) {
            LOGE("llama_decode (generation) failed");
            break;
        }
        e->cached.push_back(tok);
        if (stoppedByListener) break;
    }
    const auto t2 = std::chrono::steady_clock::now();
    e->lastGenTokens  = generated;
    e->lastGenSeconds = std::chrono::duration<double>(t2 - t1).count();

    llama_sampler_free(chain);
    if (gram) llama_sampler_free(gram);
    if (env->ExceptionCheck()) return nullptr;
    return stringToBytes(env, out);
}

JNIEXPORT jstring JNICALL
Java_com_exo_smai_llm_LlamaNative_nativeLastStats(JNIEnv * env, jobject, jlong handle) {
    auto * e = reinterpret_cast<Engine *>(handle);
    if (!e) return env->NewStringUTF("");
    char buf[256];
    const int evaluated = e->lastPromptTokens - e->lastReusedTokens;
    snprintf(buf, sizeof(buf), "Prompt %d Tok (%d neu, %.1f s) · Antwort %d Tok (%.1f Tok/s)",
             e->lastPromptTokens, evaluated, e->lastPromptSeconds, e->lastGenTokens,
             e->lastGenSeconds > 0 ? e->lastGenTokens / e->lastGenSeconds : 0.0);
    return env->NewStringUTF(buf);
}

}  // extern "C"
