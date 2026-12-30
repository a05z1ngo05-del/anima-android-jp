// CPU fallback for the tae (Wan 2.1 tiny) decoder, for phones where neither the Vulkan engine
// (no tae wiring yet) nor OpenCL (Mali platform not visible) can run it.
// Reads tae_w21.gguf (f16 weights, ugpu.program layout) and decodes one latent frame:
// clamp -> conv -> 3x MemBlock -> upsample+TGrow+conv (x3 stages) -> conv to RGB.
// MemBlock past frame is zero (single image), TGrow takes the last timestep chunk.
#include <jni.h>
#include <cstdint>
#include <cstring>
#include <cmath>
#include <cstdio>
#include <string>
#include <vector>
#include <map>
#include <thread>
#include <algorithm>

static float f16tof32(uint16_t h) {
    uint32_t sign = (h >> 15) & 1, exp = (h >> 10) & 31, frac = h & 1023, out;
    if (exp == 0) { if (!frac) out = sign << 31; else { exp = 1; while (!(frac & 1024)) { frac <<= 1; exp--; } frac &= 1023; out = (sign << 31) | ((exp + 112) << 23) | (frac << 13); } }
    else if (exp == 31) out = (sign << 31) | (255 << 23) | (frac << 13);
    else out = (sign << 31) | ((exp + 112) << 23) | (frac << 13);
    float f; memcpy(&f, &out, 4); return f;
}


struct Gguf {
    std::vector<uint8_t> data; size_t base = 0; std::string hdr;
    bool load(const char* path) {
        FILE* f = fopen(path, "rb"); if (!f) return false;
        fseek(f, 0, SEEK_END); long n = ftell(f); fseek(f, 0, SEEK_SET);
        data.resize(n); if (fread(data.data(), 1, n, f) != (size_t)n) { fclose(f); return false; } fclose(f);
        uint64_t hn; memcpy(&hn, data.data(), 8); base = 8 + hn;
        hdr.assign((char*)&data[8], hn);
        return hdr.find("decoder.1.weight") != std::string::npos;
    }
    // canonical safetensors tensor: shape + data_offsets from the JSON header
    std::vector<float> raw(const std::string& name, std::vector<int>& shape) {
        std::string key = "\"" + name + "\"";
        size_t p = hdr.find(key); if (p == std::string::npos) return {};
        size_t sp = hdr.find("\"shape\":", p), sb = hdr.find('[', sp), se = hdr.find(']', sb);
        std::string ss = hdr.substr(sb + 1, se - sb - 1);
        shape.clear(); size_t q = 0;
        while (q < ss.size()) { size_t c = ss.find(',', q); shape.push_back(atoi(ss.substr(q, c - q).c_str())); if (c == std::string::npos) break; q = c + 1; }
        size_t dp = hdr.find("\"data_offsets\":", p), db = hdr.find('[', dp);
        long off = atol(hdr.c_str() + db + 1);
        size_t cnt = 1; for (int s : shape) cnt *= s;
        std::vector<float> w(cnt);
        const uint16_t* src = (uint16_t*)&data[base + off];
        for (size_t i = 0; i < cnt; i++) w[i] = f16tof32(src[i]);
        return w;
    }
    // conv weight (cout,cin,ky,kx) -> (cout, ky,kx,cin); 1x1 stays (cout,cin)
    std::vector<float> mat(const std::string& name, int& out, int& in) {
        std::vector<int> sh; auto w = raw(name, sh);
        out = sh[0];
        if (sh.size() == 4 && sh[2] == 3) {
            int cin = sh[1]; in = cin * 9;
            std::vector<float> t(w.size());
            for (int oc = 0; oc < out; oc++) for (int c = 0; c < cin; c++)
                for (int ky = 0; ky < 3; ky++) for (int kx = 0; kx < 3; kx++)
                    t[((size_t)oc * 9 + ky * 3 + kx) * cin + c] = w[(((size_t)oc * cin + c) * 3 + ky) * 3 + kx];
            return t;
        }
        in = sh.size() > 1 ? sh[1] : 1;
        return w;
    }
    std::vector<float> vec(const std::string& name) { std::vector<int> sh; return raw(name, sh); }
};

static int nthreads() { unsigned n = std::thread::hardware_concurrency(); return std::max(1, std::min(8, (int)n)); }

// y[px][cout] = sum_k cols[px][k] * w[cout][k] (+bias, relu)
static void gemm(const std::vector<float>& cols, int px, int k, const std::vector<float>& w, int cout,
                 const std::vector<float>* bias, bool relu, std::vector<float>& y) {
    y.assign((size_t)px * cout, 0);
    int nt = nthreads();
    auto work = [&](int p0, int p1) {
        for (int p = p0; p < p1; p++) {
            const float* c = &cols[(size_t)p * k]; float* o = &y[(size_t)p * cout];
            for (int oc = 0; oc < cout; oc++) {
                const float* wr = &w[(size_t)oc * k]; float acc = bias ? (*bias)[oc] : 0.f;
                for (int i = 0; i < k; i++) acc += c[i] * wr[i];
                o[oc] = relu && acc < 0 ? 0 : acc;
            }
        }
    };
    std::vector<std::thread> th;
    for (int i = 0; i < nt; i++) th.emplace_back(work, px * i / nt, px * (i + 1) / nt);
    for (auto& t : th) t.join();
}

// 3x3 conv, x is HxWxCin (channels innermost), weight layout (cout, ky,kx,cin)
static std::vector<float> conv3(Gguf& g, const std::vector<float>& x, int H, int W, int cin,
                                const std::string& name, bool bias, bool relu) {
    int cout, kin; auto w = g.mat(name, cout, kin);
    std::vector<float> cols((size_t)H * W * cin * 9);
    for (int yy = 0; yy < H; yy++) for (int xx = 0; xx < W; xx++) {
        float* c = &cols[((size_t)yy * W + xx) * cin * 9];
        for (int ky = 0; ky < 3; ky++) for (int kx = 0; kx < 3; kx++) {
            int sy = yy + ky - 1, sx = xx + kx - 1;
            float* dst = c + (ky * 3 + kx) * cin;
            if (sy < 0 || sy >= H || sx < 0 || sx >= W) memset(dst, 0, cin * 4);
            else memcpy(dst, &x[((size_t)sy * W + sx) * cin], cin * 4);
        }
    }
    std::vector<float> b; if (bias) b = g.vec(name.substr(0, name.size() - 6) + "bias");
    std::vector<float> y; gemm(cols, H * W, cin * 9, w, cout, bias ? &b : nullptr, relu, y);
    return y;
}
static std::vector<float> conv1(Gguf& g, const std::vector<float>& x, int px, int cin, const std::string& name) {
    int cout, kin; auto w = g.mat(name, cout, kin);
    std::vector<float> y; gemm(x, px, cin, w, cout, nullptr, false, y); return y;
}
static std::vector<float> memblock(Gguf& g, const std::vector<float>& x, int H, int W, int c, const std::string& name) {
    std::vector<float> xin(x.size() * 2, 0);   // [past=0, current]
    for (int i = 0; i < H * W; i++) memcpy(&xin[((size_t)i * 2 + 1) * c], &x[(size_t)i * c], c * 4);
    auto y = conv3(g, xin, H, W, c * 2, name + ".conv.0.weight", true, true);
    y = conv3(g, y, H, W, c, name + ".conv.2.weight", true, true);
    y = conv3(g, y, H, W, c, name + ".conv.4.weight", true, false);
    for (size_t i = 0; i < y.size(); i++) y[i] = std::max(0.f, y[i] + x[i]);
    return y;
}
static std::vector<float> upsample(const std::vector<float>& x, int H, int W, int c) {
    std::vector<float> y((size_t)H * 2 * W * 2 * c);
    for (int yy = 0; yy < H * 2; yy++) for (int xx = 0; xx < W * 2; xx++)
        memcpy(&y[((size_t)yy * W * 2 + xx) * c], &x[((size_t)(yy / 2) * W + xx / 2) * c], c * 4);
    return y;
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_anima_npu_Engine_taeDecodeCpu(JNIEnv* env, jobject, jstring ggufPath, jfloatArray lat, jint H, jint W) {
    const char* path = env->GetStringUTFChars(ggufPath, nullptr);
    Gguf g; bool ok = g.load(path); env->ReleaseStringUTFChars(ggufPath, path);
    if (!ok) return nullptr;
    int px = H * W;
    std::vector<float> x(px * 16);
    env->GetFloatArrayRegion(lat, 0, px * 16, x.data());
    for (auto& v : x) v = tanhf(v / 3.f) * 3.f;
    x = conv3(g, x, H, W, 16, "decoder.1.weight", true, true);
    const char* stages[3][3] = {{"decoder.3","decoder.4","decoder.5"},{"decoder.9","decoder.10","decoder.11"},{"decoder.15","decoder.16","decoder.17"}};
    const char* tg[3] = {"decoder.7", "decoder.13", "decoder.19"};
    const char* cv[3] = {"decoder.8", "decoder.14", "decoder.20"};
    int ch[3] = {256, 128, 64}, chOut[3] = {128, 64, 64};
    int h = H, w = W;
    for (int s = 0; s < 3; s++) {
        for (auto& n : stages[s]) x = memblock(g, x, h, w, ch[s], n);
        x = upsample(x, h, w, ch[s]); h *= 2; w *= 2;
        x = conv1(g, x, h * w, ch[s], std::string(tg[s]) + ".conv.weight");
        if (s > 0) {  // TGrow stride 2: keep the last timestep chunk
            std::vector<float> last((size_t)h * w * ch[s]);
            for (int i = 0; i < h * w; i++) memcpy(&last[(size_t)i * ch[s]], &x[((size_t)i * 2 + 1) * ch[s]], ch[s] * 4);
            x = last;
        }
        x = conv3(g, x, h, w, ch[s], std::string(cv[s]) + ".weight", false, s == 2);
    }
    x = conv3(g, x, h, w, 64, "decoder.22.weight", true, false);
    jfloatArray out = env->NewFloatArray(h * w * 3);
    std::vector<float> rgb(h * w * 3);
    memcpy(rgb.data(), x.data(), rgb.size() * 4);
    env->SetFloatArrayRegion(out, 0, h * w * 3, rgb.data());
    return out;
}
