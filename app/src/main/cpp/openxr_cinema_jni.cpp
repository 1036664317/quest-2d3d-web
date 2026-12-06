#define XR_USE_PLATFORM_ANDROID
#define XR_USE_GRAPHICS_API_OPENGL_ES

#include <jni.h>
#include <android/log.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <openxr/openxr.h>
#include <openxr/openxr_platform.h>

#include <atomic>
#include <chrono>
#include <cmath>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "xr_math.h"

#define LOG_TAG "Quest3DOpenXR"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#ifndef GL_RGBA8
#define GL_RGBA8 0x8058
#endif
#ifndef GL_SRGB8_ALPHA8
#define GL_SRGB8_ALPHA8 0x8C43
#endif
#ifndef GL_R8
#define GL_R8 0x8229
#endif
#ifndef GL_RED
#define GL_RED 0x1903
#endif
#ifndef GL_DEPTH_COMPONENT24
#define GL_DEPTH_COMPONENT24 0x81A6
#endif

namespace {

constexpr int OPT_W = 160;
constexpr int OPT_H = 90;
constexpr int REF_W = 256;
constexpr int REF_H = 144;
constexpr int MESH_COLS = 120;
constexpr int MESH_ROWS = 68;
constexpr int VID_COPY_W = 1280;
constexpr int VID_COPY_H = 720;

// Gesture action IDs sent to Kotlin
constexpr int ACTION_TOGGLE_PLAY = 1;
constexpr int ACTION_NEXT_VIDEO = 2;
constexpr int ACTION_PREV_VIDEO = 3;
constexpr int ACTION_SEEK_FORWARD = 4;
constexpr int ACTION_SEEK_BACK = 5;
constexpr int ACTION_CYCLE_DEPTH = 6;
constexpr int ACTION_EXIT_CINEMA = 7;
constexpr int ACTION_RECENTER = 8;

struct Fbo {
  GLuint fbo = 0;
  GLuint tex = 0;
  int w = 0;
  int h = 0;
};

struct SwapchainCtx {
  XrSwapchain handle = XR_NULL_HANDLE;
  int32_t width = 0;
  int32_t height = 0;
  std::vector<XrSwapchainImageOpenGLESKHR> images;
  std::vector<GLuint> fbos;
  std::vector<GLuint> depthRbs;
};

struct PinchState {
  bool indexPinching = false;
  XrVector3f indexStartPos{};
  double indexStartTime = 0.0;
  bool indexDragged = false;
  bool holdRecenterTriggered = false;

  bool middlePinching = false;
  double middleStartTime = 0.0;
  bool exitTriggered = false;

  bool ringPinching = false;
  double ringStartTime = 0.0;
};

struct EngineState {
  JavaVM* jvm = nullptr;
  jobject activityRef = nullptr;

  jmethodID midOnGlReady = nullptr;
  jmethodID midOnOpenXrFailed = nullptr;
  jmethodID midUpdateVideoTex = nullptr;
  jmethodID midOnAiCaptureFrame = nullptr;
  jmethodID midOnGestureAction = nullptr;
  jmethodID midOnSessionEnded = nullptr;

  std::thread renderThread;
  std::atomic<bool> running{false};
  std::atomic<bool> stopRequested{false};
  std::atomic<bool> recenterRequested{true};

  std::atomic<int> videoWidth{16};
  std::atomic<int> videoHeight{9};

  std::atomic<float> depthScale{0.016f};
  std::atomic<float> convergence{0.72f};
  std::atomic<float> depthContrast{1.10f};
  std::atomic<bool> swapEyes{false};
  std::atomic<bool> useAiDepth{true};
  std::atomic<int> aiMaxDim{168};

  std::mutex aiMutex;
  std::vector<uint8_t> pendingAiBytes;
  int pendingAiW = 0;
  int pendingAiH = 0;
  bool hasPendingAi = false;

  // Screen placement in LOCAL space
  bool hasInitialCenter = false;
  XrVector3f screenOrigin{0.0f, 0.0f, 0.0f};
  float screenYawRad = 0.0f;
};

EngineState gState;

const char* VS_QUAD_OES = R"(
attribute vec2 aPosition;
uniform mat4 uTexMatrix;
varying vec2 vTexCoord;
void main() {
  vec2 uv = aPosition * 0.5 + 0.5;
  vTexCoord = (uTexMatrix * vec4(uv, 0.0, 1.0)).xy;
  gl_Position = vec4(aPosition, 0.0, 1.0);
}
)";

const char* FS_COPY_OES = R"(
#extension GL_OES_EGL_image_external : require
precision mediump float;
uniform samplerExternalOES uOesTex;
varying vec2 vTexCoord;
void main() {
  gl_FragColor = texture2D(uOesTex, vTexCoord);
}
)";

const char* VS_QUAD_2D = R"(
attribute vec2 aPosition;
varying vec2 vTexCoord;
void main() {
  vTexCoord = aPosition * 0.5 + 0.5;
  gl_Position = vec4(aPosition, 0.0, 1.0);
}
)";

const char* FS_COPY_2D = R"(
precision mediump float;
uniform sampler2D uSourceTex;
varying vec2 vTexCoord;
void main() {
  gl_FragColor = texture2D(uSourceTex, vTexCoord);
}
)";

// Multi-cue 60fps optical depth (FBO bottom=0, top=1)
const char* FS_OPTICAL_RAW = R"(
precision highp float;
uniform sampler2D uVideoTex;
uniform vec2 uTexel;
varying vec2 vTexCoord;

float getLuma(vec3 c) {
  return dot(c, vec3(0.299, 0.587, 0.114));
}

void main() {
  vec3 c0 = texture2D(uVideoTex, vTexCoord).rgb;

  float lTL = getLuma(texture2D(uVideoTex, vTexCoord + vec2(-uTexel.x, -uTexel.y)).rgb);
  float lTC = getLuma(texture2D(uVideoTex, vTexCoord + vec2(0.0, -uTexel.y)).rgb);
  float lTR = getLuma(texture2D(uVideoTex, vTexCoord + vec2(uTexel.x, -uTexel.y)).rgb);
  float lML = getLuma(texture2D(uVideoTex, vTexCoord + vec2(-uTexel.x, 0.0)).rgb);
  float lMR = getLuma(texture2D(uVideoTex, vTexCoord + vec2(uTexel.x, 0.0)).rgb);
  float lBL = getLuma(texture2D(uVideoTex, vTexCoord + vec2(-uTexel.x, uTexel.y)).rgb);
  float lBC = getLuma(texture2D(uVideoTex, vTexCoord + vec2(0.0, uTexel.y)).rgb);
  float lBR = getLuma(texture2D(uVideoTex, vTexCoord + vec2(uTexel.x, uTexel.y)).rgb);

  float gx = -lTL - 2.0 * lML - lBL + lTR + 2.0 * lMR + lBR;
  float gy = -lTL - 2.0 * lTC - lTR + lBL + 2.0 * lBC + lBR;
  float sharpness = clamp(sqrt(gx * gx + gy * gy) * 1.45, 0.0, 1.0);

  // OpenGL FBO convention: vTexCoord.y = 0 bottom (near), 1 top (far)
  float verticalPrior = 1.0 - smoothstep(0.02, 0.95, vTexCoord.y);

  vec2 dCenter = (vTexCoord - vec2(0.5, 0.44)) * vec2(1.45, 1.30);
  float saliency = exp(-dot(dCenter, dCenter) * 1.65);

  float warmCue = clamp((c0.r - c0.b) * 1.2 + (c0.r - c0.g) * 0.4, 0.0, 1.0);

  float depth = clamp(
    verticalPrior * 0.44 +
    saliency * 0.28 +
    sharpness * 0.20 +
    warmCue * 0.08,
    0.02, 0.98
  );
  gl_FragColor = vec4(depth, depth, depth, 1.0);
}
)";

const char* FS_BLUR = R"(
precision mediump float;
uniform sampler2D uSourceTex;
uniform vec2 uStep;
varying vec2 vTexCoord;

void main() {
  float sum = 0.0;
  sum += texture2D(uSourceTex, vTexCoord - uStep * 4.0).r * 0.05;
  sum += texture2D(uSourceTex, vTexCoord - uStep * 3.0).r * 0.09;
  sum += texture2D(uSourceTex, vTexCoord - uStep * 2.0).r * 0.12;
  sum += texture2D(uSourceTex, vTexCoord - uStep * 1.0).r * 0.15;
  sum += texture2D(uSourceTex, vTexCoord).r * 0.18;
  sum += texture2D(uSourceTex, vTexCoord + uStep * 1.0).r * 0.15;
  sum += texture2D(uSourceTex, vTexCoord + uStep * 2.0).r * 0.12;
  sum += texture2D(uSourceTex, vTexCoord + uStep * 3.0).r * 0.09;
  sum += texture2D(uSourceTex, vTexCoord + uStep * 4.0).r * 0.05;
  gl_FragColor = vec4(sum, sum, sum, 1.0);
}
)";

const char* FS_REFINE = R"(
precision highp float;
uniform sampler2D uRawDepthTex;
uniform sampler2D uVideoTex;
uniform vec2 uTexel;
uniform float uContrast;
varying vec2 vTexCoord;

void main() {
  vec3 centerCol = texture2D(uVideoTex, vTexCoord).rgb;
  float centerD = texture2D(uRawDepthTex, vTexCoord).r;

  float accDepth = 0.0;
  float accWeight = 0.0;

  for (int dy = -1; dy <= 1; dy++) {
    for (int dx = -1; dx <= 1; dx++) {
      vec2 offset = vec2(float(dx), float(dy)) * uTexel;
      vec2 suv = clamp(vTexCoord + offset, 0.001, 0.999);
      vec3 sCol = texture2D(uVideoTex, suv).rgb;
      float sDepth = texture2D(uRawDepthTex, suv).r;

      float spatialDist2 = float(dx * dx + dy * dy);
      float wSpatial = exp(-spatialDist2 * 0.25);

      vec3 cDiff = centerCol - sCol;
      float colorDist2 = dot(cDiff, cDiff);
      float wColor = exp(-colorDist2 * 22.0);

      float wFg = 1.0 + max(0.0, sDepth - centerD) * 0.70;

      float w = wSpatial * wColor * wFg;
      accDepth += sDepth * w;
      accWeight += w;
    }
  }

  float refined = accDepth / max(accWeight, 0.0001);
  refined = clamp((refined - 0.5) * uContrast + 0.5, 0.0, 1.0);
  gl_FragColor = vec4(refined, refined, refined, 1.0);
}
)";

const char* VS_XR_CINEMA_MESH = R"(
precision highp float;
attribute vec2 aGridUV;
uniform sampler2D uDepthMap;
uniform mat4 uProjView;
uniform mat4 uModel;
uniform float uEyeOffset;
uniform float uDepthScale;
uniform float uConvergence;
uniform float uSwapEyes;
uniform float uScreenWidth;
uniform float uScreenHeight;
uniform float uScreenDist;
varying vec2 vTexCoord;
varying float vDepth;

void main() {
  float d = texture2D(uDepthMap, aGridUV).r;
  float eye = uEyeOffset * (uSwapEyes > 0.5 ? -1.0 : 1.0);

  float radius = 4.2;
  float arcSpan = uScreenWidth / radius;
  float theta = (aGridUV.x - 0.5) * arcSpan;

  float tangentShift = -(d - uConvergence) * eye * uDepthScale * uScreenWidth * 0.85;
  float reliefZ = (d - uConvergence) * uDepthScale * 5.0;

  float x = sin(theta) * (radius - reliefZ) + cos(theta) * tangentShift;
  float y = (aGridUV.y - 0.5) * uScreenHeight;
  float z = -(uScreenDist - radius + cos(theta) * (radius - reliefZ)) + sin(theta) * tangentShift;

  gl_Position = uProjView * (uModel * vec4(x, y, z, 1.0));
  vTexCoord = aGridUV;
  vDepth = d;
}
)";

const char* FS_XR_CINEMA_MESH = R"(
precision highp float;
uniform sampler2D uVideoTex;
uniform sampler2D uDepthMap;
uniform vec2 uDepthTexel;
varying vec2 vTexCoord;
varying float vDepth;

void main() {
  float dL = texture2D(uDepthMap, clamp(vTexCoord - vec2(uDepthTexel.x, 0.0), 0.001, 0.999)).r;
  float dR = texture2D(uDepthMap, clamp(vTexCoord + vec2(uDepthTexel.x, 0.0), 0.001, 0.999)).r;
  float dGrad = dR - dL;
  float absGrad = abs(dGrad);

  vec2 sampleUV = vTexCoord;
  float localMax = max(dL, dR);
  if (absGrad > 0.08 && (localMax - vDepth) > 0.03) {
    float bgDir = dGrad > 0.0 ? -1.0 : 1.0;
    float bias = clamp((absGrad - 0.08) * 2.4, 0.0, 1.0) * 0.0045 * bgDir;
    sampleUV.x += bias;
  }
  gl_FragColor = texture2D(uVideoTex, clamp(sampleUV, 0.001, 0.999));
}
)";

// Simple 3D hand marker billboard/cube shader
const char* VS_MARKER = R"(
attribute vec2 aPosition;
uniform mat4 uProjView;
uniform vec3 uWorldPos;
uniform float uSize;
void main() {
  vec4 centerClip = uProjView * vec4(uWorldPos, 1.0);
  gl_Position = centerClip + vec4(aPosition.x * uSize, aPosition.y * uSize, 0.0, 0.0);
}
)";

const char* FS_MARKER = R"(
precision mediump float;
uniform vec4 uColor;
void main() {
  gl_FragColor = uColor;
}
)";

GLuint CompileShader(GLenum type, const char* src) {
  GLuint s = glCreateShader(type);
  glShaderSource(s, 1, &src, nullptr);
  glCompileShader(s);
  GLint ok = 0;
  glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
  if (!ok) {
    char log[512]{};
    glGetShaderInfoLog(s, sizeof(log), nullptr, log);
    LOGE("Shader compile error: %s", log);
    glDeleteShader(s);
    return 0;
  }
  return s;
}

GLuint LinkProgram(const char* vsSrc, const char* fsSrc) {
  GLuint vs = CompileShader(GL_VERTEX_SHADER, vsSrc);
  GLuint fs = CompileShader(GL_FRAGMENT_SHADER, fsSrc);
  if (!vs || !fs) return 0;
  GLuint p = glCreateProgram();
  glAttachShader(p, vs);
  glAttachShader(p, fs);
  glLinkProgram(p);
  glDeleteShader(vs);
  glDeleteShader(fs);
  GLint ok = 0;
  glGetProgramiv(p, GL_LINK_STATUS, &ok);
  if (!ok) {
    char log[512]{};
    glGetProgramInfoLog(p, sizeof(log), nullptr, log);
    LOGE("Program link error: %s", log);
    glDeleteProgram(p);
    return 0;
  }
  return p;
}

Fbo CreateFbo(int w, int h) {
  Fbo f{};
  f.w = w;
  f.h = h;
  glGenTextures(1, &f.tex);
  glBindTexture(GL_TEXTURE_2D, f.tex);
  glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
  glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
  glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
  glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
  glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);

  glGenFramebuffers(1, &f.fbo);
  glBindFramebuffer(GL_FRAMEBUFFER, f.fbo);
  glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, f.tex, 0);
  glBindFramebuffer(GL_FRAMEBUFFER, 0);
  return f;
}

void DestroyFbo(Fbo& f) {
  if (f.fbo) glDeleteFramebuffers(1, &f.fbo);
  if (f.tex) glDeleteTextures(1, &f.tex);
  f = {};
}

double NowSeconds() {
  using namespace std::chrono;
  return duration_cast<duration<double>>(steady_clock::now().time_since_epoch()).count();
}

void CallOnOpenXrFailed(JNIEnv* env, const char* reason) {
  if (!gState.activityRef || !gState.midOnOpenXrFailed) return;
  jstring jMsg = env->NewStringUTF(reason ? reason : "OpenXR unavailable");
  env->CallVoidMethod(gState.activityRef, gState.midOnOpenXrFailed, jMsg);
  env->DeleteLocalRef(jMsg);
}

void CallOnGestureAction(JNIEnv* env, int actionId) {
  if (!gState.activityRef || !gState.midOnGestureAction) return;
  env->CallVoidMethod(gState.activityRef, gState.midOnGestureAction, static_cast<jint>(actionId));
}

void ComputeAiDimensions(int vw, int vh, int maxDim, int& outW, int& outH) {
  auto snap14 = [](int n) {
    int s = ((n + 7) / 14) * 14;
    return s < 112 ? 112 : s;
  };
  float aspect = (vw > 0 && vh > 0) ? (static_cast<float>(vw) / static_cast<float>(vh)) : (16.0f / 9.0f);
  if (aspect >= 1.0f) {
    outW = snap14(maxDim);
    outH = snap14(static_cast<int>(std::round(maxDim / aspect)));
  } else {
    outW = snap14(static_cast<int>(std::round(maxDim * aspect)));
    outH = snap14(maxDim);
  }
}

void ProcessHandPinch(
    JNIEnv* env,
    PinchState& state,
    PinchState& otherState,
    const XrHandJointLocationEXT* joints,
    bool jointsActive,
    double nowSec,
    bool& outPinchActive,
    XrVector3f& outPinchPos) {
  outPinchActive = false;
  if (!jointsActive) {
    state.indexPinching = false;
    state.middlePinching = false;
    state.ringPinching = false;
    return;
  }

  const auto& thumb = joints[XR_HAND_JOINT_THUMB_TIP_EXT];
  const auto& index = joints[XR_HAND_JOINT_INDEX_TIP_EXT];
  const auto& middle = joints[XR_HAND_JOINT_MIDDLE_TIP_EXT];
  const auto& ring = joints[XR_HAND_JOINT_RING_TIP_EXT];

  constexpr XrSpaceLocationFlags kValid = XR_SPACE_LOCATION_POSITION_VALID_BIT;
  if ((thumb.locationFlags & kValid) == 0 || (index.locationFlags & kValid) == 0) {
    state.indexPinching = false;
    return;
  }

  outPinchPos = index.pose.position;
  const float idxDist = xrm::Dist(thumb.pose.position, index.pose.position);

  // Index + Thumb pinch (Play/Pause tap, Up/Down next/prev, Left/Right seek, Long hold recenter)
  if (!state.indexPinching) {
    if (idxDist < 0.023f) {
      state.indexPinching = true;
      state.indexStartPos = index.pose.position;
      state.indexStartTime = nowSec;
      state.indexDragged = false;
      state.holdRecenterTriggered = false;
    }
  } else {
    outPinchActive = true;
    const float dx = index.pose.position.x - state.indexStartPos.x;
    const float dy = index.pose.position.y - state.indexStartPos.y;
    const float dz = index.pose.position.z - state.indexStartPos.z;
    const float moveMag = std::sqrt(dx * dx + dy * dy + dz * dz);
    if (moveMag > 0.045f) state.indexDragged = true;

    const double heldSec = nowSec - state.indexStartTime;
    if (!state.indexDragged && !state.holdRecenterTriggered && heldSec > 1.25) {
      state.holdRecenterTriggered = true;
      gState.recenterRequested.store(true);
      CallOnGestureAction(env, ACTION_RECENTER);
    }

    if (idxDist > 0.036f) {
      state.indexPinching = false;
      if (!state.holdRecenterTriggered) {
        if (std::fabs(dy) > 0.085f && std::fabs(dy) > std::fabs(dx) * 1.25f) {
          CallOnGestureAction(env, dy > 0.0f ? ACTION_NEXT_VIDEO : ACTION_PREV_VIDEO);
        } else if (std::fabs(dx) > 0.095f && std::fabs(dx) > std::fabs(dy) * 1.25f) {
          CallOnGestureAction(env, dx > 0.0f ? ACTION_SEEK_FORWARD : ACTION_SEEK_BACK);
        } else if (!state.indexDragged && heldSec < 0.55) {
          CallOnGestureAction(env, ACTION_TOGGLE_PLAY);
        }
      }
    }
  }

  // Middle + Thumb pinch hold (> 0.85s) -> Exit Cinema
  if ((middle.locationFlags & kValid) != 0) {
    const float midDist = xrm::Dist(thumb.pose.position, middle.pose.position);
    if (!state.middlePinching) {
      if (midDist < 0.022f && idxDist > 0.040f) {
        state.middlePinching = true;
        state.middleStartTime = nowSec;
        state.exitTriggered = false;
      }
    } else {
      if (!state.exitTriggered && (nowSec - state.middleStartTime) > 0.85) {
        state.exitTriggered = true;
        CallOnGestureAction(env, ACTION_EXIT_CINEMA);
      }
      if (midDist > 0.036f) {
        state.middlePinching = false;
      }
    }
  }

  // Ring + Thumb pinch tap -> Cycle 3D Depth Strength
  if ((ring.locationFlags & kValid) != 0) {
    const float ringDist = xrm::Dist(thumb.pose.position, ring.pose.position);
    if (!state.ringPinching) {
      if (ringDist < 0.022f && idxDist > 0.040f) {
        state.ringPinching = true;
        state.ringStartTime = nowSec;
      }
    } else if (ringDist > 0.036f) {
      const double dur = nowSec - state.ringStartTime;
      state.ringPinching = false;
      if (dur < 0.65 && !otherState.ringPinching) {
        CallOnGestureAction(env, ACTION_CYCLE_DEPTH);
      }
    }
  }
}

void RunOpenXrLoop() {
  struct RunningGuard {
    ~RunningGuard() { gState.running.store(false); }
  } runningGuard;

  JNIEnv* env = nullptr;
  if (gState.jvm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) {
    LOGE("AttachCurrentThread failed");
    return;
  }

  // 1. Initialize headless Pbuffer EGL ES 3.0 context
  EGLDisplay eglDisplay = eglGetDisplay(EGL_DEFAULT_DISPLAY);
  if (eglDisplay == EGL_NO_DISPLAY || !eglInitialize(eglDisplay, nullptr, nullptr)) {
    CallOnOpenXrFailed(env, "EGL 初始化失败");
    gState.jvm->DetachCurrentThread();
    return;
  }

  const EGLint configAttribs[] = {
      EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
      EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
      EGL_RED_SIZE, 8,
      EGL_GREEN_SIZE, 8,
      EGL_BLUE_SIZE, 8,
      EGL_ALPHA_SIZE, 8,
      EGL_NONE,
  };
  EGLConfig eglConfig = nullptr;
  EGLint numConfigs = 0;
  if (!eglChooseConfig(eglDisplay, configAttribs, &eglConfig, 1, &numConfigs) || numConfigs == 0) {
    eglTerminate(eglDisplay);
    CallOnOpenXrFailed(env, "未找到可用的 EGL ES3 配置");
    gState.jvm->DetachCurrentThread();
    return;
  }

  const EGLint pbufferAttribs[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
  EGLSurface eglSurface = eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttribs);
  const EGLint ctxAttribs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
  EGLContext eglContext = eglCreateContext(eglDisplay, eglConfig, EGL_NO_CONTEXT, ctxAttribs);
  if (eglSurface == EGL_NO_SURFACE || eglContext == EGL_NO_CONTEXT ||
      !eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
    if (eglContext != EGL_NO_CONTEXT) eglDestroyContext(eglDisplay, eglContext);
    if (eglSurface != EGL_NO_SURFACE) eglDestroySurface(eglDisplay, eglSurface);
    eglTerminate(eglDisplay);
    CallOnOpenXrFailed(env, "创建 EGL 上下文失败");
    gState.jvm->DetachCurrentThread();
    return;
  }

  // 2. Initialize OpenXR Android Loader
  PFN_xrInitializeLoaderKHR pfnInitializeLoaderKHR = nullptr;
  xrGetInstanceProcAddr(
      XR_NULL_HANDLE, "xrInitializeLoaderKHR", reinterpret_cast<PFN_xrVoidFunction*>(&pfnInitializeLoaderKHR));
  if (pfnInitializeLoaderKHR) {
    XrLoaderInitInfoAndroidKHR loaderInit{};
    loaderInit.type = XR_TYPE_LOADER_INIT_INFO_ANDROID_KHR;
    loaderInit.applicationVM = gState.jvm;
    loaderInit.applicationContext = gState.activityRef;
    XrResult lres = pfnInitializeLoaderKHR(reinterpret_cast<const XrLoaderInitInfoBaseHeaderKHR*>(&loaderInit));
    if (XR_FAILED(lres)) {
      LOGW("xrInitializeLoaderKHR returned %d", lres);
    }
  }

  // 3. Query supported instance extensions
  uint32_t extCount = 0;
  xrEnumerateInstanceExtensionProperties(nullptr, 0, &extCount, nullptr);
  std::vector<XrExtensionProperties> availExts(extCount, {XR_TYPE_EXTENSION_PROPERTIES});
  if (extCount > 0) {
    xrEnumerateInstanceExtensionProperties(nullptr, extCount, &extCount, availExts.data());
  }

  auto hasExt = [&](const char* name) {
    for (const auto& e : availExts) {
      if (std::strcmp(e.extensionName, name) == 0) return true;
    }
    return false;
  };

  if (!hasExt(XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME) ||
      !hasExt(XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME)) {
    eglMakeCurrent(eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(eglDisplay, eglContext);
    eglDestroySurface(eglDisplay, eglSurface);
    eglTerminate(eglDisplay);
    CallOnOpenXrFailed(env, "当前设备不支持 OpenXR VR 运行时");
    gState.jvm->DetachCurrentThread();
    return;
  }

  std::vector<const char*> enabledExts = {
      XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME,
      XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME,
  };
  bool handTrackingExtEnabled = false;
  if (hasExt(XR_EXT_HAND_TRACKING_EXTENSION_NAME)) {
    enabledExts.push_back(XR_EXT_HAND_TRACKING_EXTENSION_NAME);
    handTrackingExtEnabled = true;
  }

  // 4. Create XrInstance
  XrInstanceCreateInfoAndroidKHR androidInstInfo{};
  androidInstInfo.type = XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR;
  androidInstInfo.applicationVM = gState.jvm;
  androidInstInfo.applicationActivity = gState.activityRef;

  XrInstanceCreateInfo instInfo{};
  instInfo.type = XR_TYPE_INSTANCE_CREATE_INFO;
  instInfo.next = &androidInstInfo;
  std::strncpy(instInfo.applicationInfo.applicationName, "Quest3DBrowser", XR_MAX_APPLICATION_NAME_SIZE - 1);
  instInfo.applicationInfo.applicationVersion = 1;
  std::strncpy(instInfo.applicationInfo.engineName, "Quest3DCinema", XR_MAX_ENGINE_NAME_SIZE - 1);
  instInfo.applicationInfo.engineVersion = 1;
  instInfo.applicationInfo.apiVersion = XR_API_VERSION_1_0;
  instInfo.enabledExtensionCount = static_cast<uint32_t>(enabledExts.size());
  instInfo.enabledExtensionNames = enabledExts.data();

  XrInstance instance = XR_NULL_HANDLE;
  if (XR_FAILED(xrCreateInstance(&instInfo, &instance))) {
    eglMakeCurrent(eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(eglDisplay, eglContext);
    eglDestroySurface(eglDisplay, eglSurface);
    eglTerminate(eglDisplay);
    CallOnOpenXrFailed(env, "OpenXR 实例创建失败（非头显环境）");
    gState.jvm->DetachCurrentThread();
    return;
  }

  // 5. Get System ID & Graphics Requirements
  XrSystemGetInfo sysInfo{XR_TYPE_SYSTEM_GET_INFO};
  sysInfo.formFactor = XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY;
  XrSystemId systemId = XR_NULL_SYSTEM_ID;
  if (XR_FAILED(xrGetSystem(instance, &sysInfo, &systemId))) {
    xrDestroyInstance(instance);
    eglMakeCurrent(eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(eglDisplay, eglContext);
    eglDestroySurface(eglDisplay, eglSurface);
    eglTerminate(eglDisplay);
    CallOnOpenXrFailed(env, "未检测到 VR 头显显示系统");
    gState.jvm->DetachCurrentThread();
    return;
  }

  PFN_xrGetOpenGLESGraphicsRequirementsKHR pfnGetGlesReqs = nullptr;
  xrGetInstanceProcAddr(
      instance, "xrGetOpenGLESGraphicsRequirementsKHR", reinterpret_cast<PFN_xrVoidFunction*>(&pfnGetGlesReqs));
  XrGraphicsRequirementsOpenGLESKHR glesReqs{XR_TYPE_GRAPHICS_REQUIREMENTS_OPENGL_ES_KHR};
  if (pfnGetGlesReqs) {
    pfnGetGlesReqs(instance, systemId, &glesReqs);
  }

  XrSystemHandTrackingPropertiesEXT handProps{XR_TYPE_SYSTEM_HAND_TRACKING_PROPERTIES_EXT};
  XrSystemProperties sysProps{XR_TYPE_SYSTEM_PROPERTIES};
  if (handTrackingExtEnabled) {
    sysProps.next = &handProps;
  }
  xrGetSystemProperties(instance, systemId, &sysProps);
  bool supportsHandTracking = handTrackingExtEnabled && (handProps.supportsHandTracking == XR_TRUE);

  // 6. Create XrSession
  XrGraphicsBindingOpenGLESAndroidKHR glesBinding{};
  glesBinding.type = XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR;
  glesBinding.display = eglDisplay;
  glesBinding.config = eglConfig;
  glesBinding.context = eglContext;

  XrSessionCreateInfo sessInfo{XR_TYPE_SESSION_CREATE_INFO};
  sessInfo.next = &glesBinding;
  sessInfo.systemId = systemId;

  XrSession session = XR_NULL_HANDLE;
  if (XR_FAILED(xrCreateSession(instance, &sessInfo, &session))) {
    xrDestroyInstance(instance);
    eglMakeCurrent(eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(eglDisplay, eglContext);
    eglDestroySurface(eglDisplay, eglSurface);
    eglTerminate(eglDisplay);
    CallOnOpenXrFailed(env, "创建 OpenXR 会话失败");
    gState.jvm->DetachCurrentThread();
    return;
  }

  // 7. Create LOCAL reference space
  XrReferenceSpaceCreateInfo spaceInfo{XR_TYPE_REFERENCE_SPACE_CREATE_INFO};
  spaceInfo.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_LOCAL;
  spaceInfo.poseInReferenceSpace.orientation = {0.0f, 0.0f, 0.0f, 1.0f};
  spaceInfo.poseInReferenceSpace.position = {0.0f, 0.0f, 0.0f};
  XrSpace appSpace = XR_NULL_HANDLE;
  xrCreateReferenceSpace(session, &spaceInfo, &appSpace);

  // 8. Setup Stereo Swapchains
  uint32_t viewCount = 0;
  xrEnumerateViewConfigurationViews(instance, systemId, XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO, 0, &viewCount, nullptr);
  std::vector<XrViewConfigurationView> viewConfigs(viewCount, {XR_TYPE_VIEW_CONFIGURATION_VIEW});
  xrEnumerateViewConfigurationViews(
      instance, systemId, XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO, viewCount, &viewCount, viewConfigs.data());

  uint32_t fmtCount = 0;
  xrEnumerateSwapchainFormats(session, 0, &fmtCount, nullptr);
  std::vector<int64_t> formats(fmtCount);
  xrEnumerateSwapchainFormats(session, fmtCount, &fmtCount, formats.data());
  int64_t chosenFormat = formats.empty() ? GL_RGBA8 : formats[0];
  for (int64_t f : formats) {
    if (f == GL_RGBA8) {
      chosenFormat = f;
      break;
    }
  }
  if (chosenFormat != GL_RGBA8) {
    for (int64_t f : formats) {
      if (f == GL_SRGB8_ALPHA8) {
        chosenFormat = f;
        break;
      }
    }
  }

  std::vector<SwapchainCtx> swapchains(viewCount);
  for (uint32_t i = 0; i < viewCount; ++i) {
    auto& sc = swapchains[i];
    sc.width = static_cast<int32_t>(viewConfigs[i].recommendedImageRectWidth);
    sc.height = static_cast<int32_t>(viewConfigs[i].recommendedImageRectHeight);

    XrSwapchainCreateInfo scInfo{XR_TYPE_SWAPCHAIN_CREATE_INFO};
    scInfo.usageFlags = XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT | XR_SWAPCHAIN_USAGE_SAMPLED_BIT;
    scInfo.format = chosenFormat;
    scInfo.sampleCount = 1;
    scInfo.width = static_cast<uint32_t>(sc.width);
    scInfo.height = static_cast<uint32_t>(sc.height);
    scInfo.faceCount = 1;
    scInfo.arraySize = 1;
    scInfo.mipCount = 1;
    xrCreateSwapchain(session, &scInfo, &sc.handle);

    uint32_t imgCount = 0;
    xrEnumerateSwapchainImages(sc.handle, 0, &imgCount, nullptr);
    sc.images.assign(imgCount, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR});
    xrEnumerateSwapchainImages(
        sc.handle, imgCount, &imgCount, reinterpret_cast<XrSwapchainImageBaseHeader*>(sc.images.data()));

    sc.fbos.resize(imgCount);
    sc.depthRbs.resize(imgCount);
    glGenFramebuffers(static_cast<GLsizei>(imgCount), sc.fbos.data());
    glGenRenderbuffers(static_cast<GLsizei>(imgCount), sc.depthRbs.data());
    for (uint32_t j = 0; j < imgCount; ++j) {
      glBindRenderbuffer(GL_RENDERBUFFER, sc.depthRbs[j]);
      glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH_COMPONENT24, sc.width, sc.height);

      glBindFramebuffer(GL_FRAMEBUFFER, sc.fbos[j]);
      glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, sc.images[j].image, 0);
      glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, sc.depthRbs[j]);
    }
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glBindRenderbuffer(GL_RENDERBUFFER, 0);
  }

  // 9. Optional Hand Tracking Setup
  PFN_xrCreateHandTrackerEXT pfnCreateHandTracker = nullptr;
  PFN_xrDestroyHandTrackerEXT pfnDestroyHandTracker = nullptr;
  PFN_xrLocateHandJointsEXT pfnLocateHandJoints = nullptr;
  XrHandTrackerEXT handTrackers[2] = {XR_NULL_HANDLE, XR_NULL_HANDLE};

  if (supportsHandTracking) {
    xrGetInstanceProcAddr(instance, "xrCreateHandTrackerEXT", reinterpret_cast<PFN_xrVoidFunction*>(&pfnCreateHandTracker));
    xrGetInstanceProcAddr(instance, "xrDestroyHandTrackerEXT", reinterpret_cast<PFN_xrVoidFunction*>(&pfnDestroyHandTracker));
    xrGetInstanceProcAddr(instance, "xrLocateHandJointsEXT", reinterpret_cast<PFN_xrVoidFunction*>(&pfnLocateHandJoints));
    if (pfnCreateHandTracker && pfnLocateHandJoints) {
      for (int h = 0; h < 2; ++h) {
        XrHandTrackerCreateInfoEXT htInfo{XR_TYPE_HAND_TRACKER_CREATE_INFO_EXT};
        htInfo.hand = (h == 0) ? XR_HAND_LEFT_EXT : XR_HAND_RIGHT_EXT;
        htInfo.handJointSet = XR_HAND_JOINT_SET_DEFAULT_EXT;
        if (XR_FAILED(pfnCreateHandTracker(session, &htInfo, &handTrackers[h]))) {
          handTrackers[h] = XR_NULL_HANDLE;
        }
      }
    }
  }

  // 10. Create OpenGL ES programs, geometry & textures
  GLuint progCopyOes = LinkProgram(VS_QUAD_OES, FS_COPY_OES);
  GLuint progCopy2d = LinkProgram(VS_QUAD_2D, FS_COPY_2D);
  GLuint progOpt = LinkProgram(VS_QUAD_2D, FS_OPTICAL_RAW);
  GLuint progBlur = LinkProgram(VS_QUAD_2D, FS_BLUR);
  GLuint progRefine = LinkProgram(VS_QUAD_2D, FS_REFINE);
  GLuint progCinema = LinkProgram(VS_XR_CINEMA_MESH, FS_XR_CINEMA_MESH);
  GLuint progMarker = LinkProgram(VS_MARKER, FS_MARKER);

  // OES external texture for Media3 ExoPlayer SurfaceTexture
  GLuint oesTex = 0;
  glGenTextures(1, &oesTex);
  glBindTexture(GL_TEXTURE_EXTERNAL_OES, oesTex);
  glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
  glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
  glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
  glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);

  // AI R8 Depth Texture
  GLuint aiDepthTex = 0;
  glGenTextures(1, &aiDepthTex);
  glBindTexture(GL_TEXTURE_2D, aiDepthTex);
  glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
  glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
  glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
  glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
  uint8_t midByte = 128;
  glTexImage2D(GL_TEXTURE_2D, 0, GL_R8, 1, 1, 0, GL_RED, GL_UNSIGNED_BYTE, &midByte);

  Fbo fboVideo2d = CreateFbo(VID_COPY_W, VID_COPY_H);
  Fbo fboOpticalRaw = CreateFbo(OPT_W, OPT_H);
  Fbo fboBlurH = CreateFbo(OPT_W, OPT_H);
  Fbo fboBlurV = CreateFbo(OPT_W, OPT_H);
  Fbo fboRefined = CreateFbo(REF_W, REF_H);
  Fbo fboAiCapture{};
  std::vector<uint8_t> aiCaptureScratch;

  // Quad VBO
  const GLfloat quadVerts[] = {-1.f, -1.f, 1.f, -1.f, -1.f, 1.f, -1.f, 1.f, 1.f, -1.f, 1.f, 1.f};
  GLuint quadVbo = 0;
  glGenBuffers(1, &quadVbo);
  glBindBuffer(GL_ARRAY_BUFFER, quadVbo);
  glBufferData(GL_ARRAY_BUFFER, sizeof(quadVerts), quadVerts, GL_STATIC_DRAW);

  // Curved Cinema Mesh VBO + IBO
  std::vector<GLfloat> meshVerts((MESH_COLS + 1) * (MESH_ROWS + 1) * 2);
  int vPtr = 0;
  for (int r = 0; r <= MESH_ROWS; ++r) {
    float v = static_cast<float>(r) / MESH_ROWS;
    for (int c = 0; c <= MESH_COLS; ++c) {
      meshVerts[vPtr++] = static_cast<float>(c) / MESH_COLS;
      meshVerts[vPtr++] = v;
    }
  }
  std::vector<GLushort> meshIndices(MESH_COLS * MESH_ROWS * 6);
  int iPtr = 0;
  const int stride = MESH_COLS + 1;
  for (int r = 0; r < MESH_ROWS; ++r) {
    for (int c = 0; c < MESH_COLS; ++c) {
      GLushort i0 = static_cast<GLushort>(r * stride + c);
      GLushort i1 = i0 + 1;
      GLushort i2 = static_cast<GLushort>((r + 1) * stride + c);
      GLushort i3 = i2 + 1;
      meshIndices[iPtr++] = i0; meshIndices[iPtr++] = i2; meshIndices[iPtr++] = i1;
      meshIndices[iPtr++] = i1; meshIndices[iPtr++] = i2; meshIndices[iPtr++] = i3;
    }
  }
  GLuint meshVbo = 0, meshIbo = 0;
  glGenBuffers(1, &meshVbo);
  glBindBuffer(GL_ARRAY_BUFFER, meshVbo);
  glBufferData(GL_ARRAY_BUFFER, meshVerts.size() * sizeof(GLfloat), meshVerts.data(), GL_STATIC_DRAW);
  glGenBuffers(1, &meshIbo);
  glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, meshIbo);
  glBufferData(GL_ELEMENT_ARRAY_BUFFER, meshIndices.size() * sizeof(GLushort), meshIndices.data(), GL_STATIC_DRAW);
  const GLsizei meshIndexCount = static_cast<GLsizei>(meshIndices.size());

  // Notify Kotlin SurfaceTexture is ready
  env->CallVoidMethod(gState.activityRef, gState.midOnGlReady, static_cast<jint>(oesTex));

  // Uniform & attribute caches
  const GLint attrQuadOes = glGetAttribLocation(progCopyOes, "aPosition");
  const GLint uOesTexMatrix = glGetUniformLocation(progCopyOes, "uTexMatrix");
  const GLint uOesSampler = glGetUniformLocation(progCopyOes, "uOesTex");

  const GLint attrQuadCopy = glGetAttribLocation(progCopy2d, "aPosition");
  const GLint uCopy2dTex = glGetUniformLocation(progCopy2d, "uSourceTex");

  const GLint attrOpt = glGetAttribLocation(progOpt, "aPosition");
  const GLint uOptVid = glGetUniformLocation(progOpt, "uVideoTex");
  const GLint uOptTexel = glGetUniformLocation(progOpt, "uTexel");

  const GLint attrBlur = glGetAttribLocation(progBlur, "aPosition");
  const GLint uBlurTex = glGetUniformLocation(progBlur, "uSourceTex");
  const GLint uBlurStep = glGetUniformLocation(progBlur, "uStep");

  const GLint attrRef = glGetAttribLocation(progRefine, "aPosition");
  const GLint uRefRaw = glGetUniformLocation(progRefine, "uRawDepthTex");
  const GLint uRefVid = glGetUniformLocation(progRefine, "uVideoTex");
  const GLint uRefTexel = glGetUniformLocation(progRefine, "uTexel");
  const GLint uRefContrast = glGetUniformLocation(progRefine, "uContrast");

  const GLint attrCinema = glGetAttribLocation(progCinema, "aGridUV");
  const GLint uCinDepthMap = glGetUniformLocation(progCinema, "uDepthMap");
  const GLint uCinVideoTex = glGetUniformLocation(progCinema, "uVideoTex");
  const GLint uCinProjView = glGetUniformLocation(progCinema, "uProjView");
  const GLint uCinModel = glGetUniformLocation(progCinema, "uModel");
  const GLint uCinEyeOffset = glGetUniformLocation(progCinema, "uEyeOffset");
  const GLint uCinDepthScale = glGetUniformLocation(progCinema, "uDepthScale");
  const GLint uCinConv = glGetUniformLocation(progCinema, "uConvergence");
  const GLint uCinSwap = glGetUniformLocation(progCinema, "uSwapEyes");
  const GLint uCinScreenW = glGetUniformLocation(progCinema, "uScreenWidth");
  const GLint uCinScreenH = glGetUniformLocation(progCinema, "uScreenHeight");
  const GLint uCinScreenDist = glGetUniformLocation(progCinema, "uScreenDist");
  const GLint uCinDepthTexel = glGetUniformLocation(progCinema, "uDepthTexel");

  const GLint attrMarker = glGetAttribLocation(progMarker, "aPosition");
  const GLint uMarkerPv = glGetUniformLocation(progMarker, "uProjView");
  const GLint uMarkerPos = glGetUniformLocation(progMarker, "uWorldPos");
  const GLint uMarkerSize = glGetUniformLocation(progMarker, "uSize");
  const GLint uMarkerColor = glGetUniformLocation(progMarker, "uColor");

  jfloatArray jTexMatrix = env->NewFloatArray(16);
  float texMatrix[16] = {1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};

  bool sessionRunning = false;
  bool exitRequested = false;
  bool aiDepthReady = false;
  double lastAiUploadSec = 0.0;
  double lastAiCaptureSec = 0.0;

  PinchState pinchStates[2]{};
  gState.hasInitialCenter = false;
  gState.recenterRequested.store(true);

  std::vector<XrView> views(viewCount, {XR_TYPE_VIEW});
  std::vector<XrCompositionLayerProjectionView> projViews(viewCount, {XR_TYPE_COMPOSITION_LAYER_PROJECTION_VIEW});

  // 11. OpenXR Main Render Loop
  while (!gState.stopRequested.load() && !exitRequested) {
    XrEventDataBuffer eventData{XR_TYPE_EVENT_DATA_BUFFER};
    while (xrPollEvent(instance, &eventData) == XR_SUCCESS) {
      if (eventData.type == XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED) {
        auto* scEvent = reinterpret_cast<XrEventDataSessionStateChanged*>(&eventData);
        switch (scEvent->state) {
          case XR_SESSION_STATE_READY: {
            XrSessionBeginInfo beginInfo{XR_TYPE_SESSION_BEGIN_INFO};
            beginInfo.primaryViewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
            if (XR_SUCCEEDED(xrBeginSession(session, &beginInfo))) {
              sessionRunning = true;
            }
            break;
          }
          case XR_SESSION_STATE_STOPPING:
            sessionRunning = false;
            xrEndSession(session);
            break;
          case XR_SESSION_STATE_EXITING:
          case XR_SESSION_STATE_LOSS_PENDING:
            sessionRunning = false;
            exitRequested = true;
            break;
          default:
            break;
        }
      }
      eventData = {XR_TYPE_EVENT_DATA_BUFFER};
    }

    if (!sessionRunning) {
      std::this_thread::sleep_for(std::chrono::milliseconds(15));
      continue;
    }

    XrFrameWaitInfo waitInfo{XR_TYPE_FRAME_WAIT_INFO};
    XrFrameState frameState{XR_TYPE_FRAME_STATE};
    if (XR_FAILED(xrWaitFrame(session, &waitInfo, &frameState))) {
      continue;
    }

    XrFrameBeginInfo beginFrameInfo{XR_TYPE_FRAME_BEGIN_INFO};
    xrBeginFrame(session, &beginFrameInfo);

    bool renderedLayer = false;
    double nowSec = NowSeconds();

    if (frameState.shouldRender == XR_TRUE) {
      XrViewLocateInfo viewLocateInfo{XR_TYPE_VIEW_LOCATE_INFO};
      viewLocateInfo.viewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
      viewLocateInfo.displayTime = frameState.predictedDisplayTime;
      viewLocateInfo.space = appSpace;

      XrViewState viewState{XR_TYPE_VIEW_STATE};
      uint32_t outViewCount = 0;
      XrResult vres = xrLocateViews(session, &viewLocateInfo, &viewState, viewCount, &outViewCount, views.data());

      if (XR_SUCCEEDED(vres) && outViewCount == viewCount &&
          (viewState.viewStateFlags & XR_VIEW_STATE_ORIENTATION_VALID_BIT) != 0) {

        // Auto-center screen in front of user on initial frame or recenter request
        if (!gState.hasInitialCenter || gState.recenterRequested.exchange(false)) {
          const auto& pose = views[0].pose;
          const float qx = pose.orientation.x;
          const float qy = pose.orientation.y;
          const float qz = pose.orientation.z;
          const float qw = pose.orientation.w;
          // Head forward vector = rotate (0, 0, -1) by q
          const float fwdX = -2.0f * (qx * qz + qw * qy);
          const float fwdZ = -(1.0f - 2.0f * (qx * qx + qy * qy));
          gState.screenOrigin = pose.position;
          gState.screenYawRad = std::atan2(-fwdX, -fwdZ);
          gState.hasInitialCenter = true;
        }

        // Update SurfaceTexture from ExoPlayer
        env->CallBooleanMethod(gState.activityRef, gState.midUpdateVideoTex, jTexMatrix);
        env->GetFloatArrayRegion(jTexMatrix, 0, 16, texMatrix);

        glDisable(GL_DEPTH_TEST);
        glDisable(GL_CULL_FACE);

        // Pass 0A: Copy OES video frame into upright RGBA Texture2D
        glBindFramebuffer(GL_FRAMEBUFFER, fboVideo2d.fbo);
        glViewport(0, 0, fboVideo2d.w, fboVideo2d.h);
        glUseProgram(progCopyOes);
        glBindBuffer(GL_ARRAY_BUFFER, quadVbo);
        glEnableVertexAttribArray(attrQuadOes);
        glVertexAttribPointer(attrQuadOes, 2, GL_FLOAT, GL_FALSE, 0, nullptr);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, oesTex);
        glUniform1i(uOesSampler, 0);
        glUniformMatrix4fv(uOesTexMatrix, 1, GL_FALSE, texMatrix);
        glDrawArrays(GL_TRIANGLES, 0, 6);

        // Pass 0B: Throttled AI capture readback (~55ms)
        if (gState.useAiDepth.load() && (nowSec - lastAiCaptureSec) >= 0.055) {
          lastAiCaptureSec = nowSec;
          int capW = 0, capH = 0;
          ComputeAiDimensions(gState.videoWidth.load(), gState.videoHeight.load(), gState.aiMaxDim.load(), capW, capH);
          if (fboAiCapture.w != capW || fboAiCapture.h != capH) {
            DestroyFbo(fboAiCapture);
            fboAiCapture = CreateFbo(capW, capH);
          }
          const size_t needBytes = static_cast<size_t>(capW) * static_cast<size_t>(capH) * 4;
          if (aiCaptureScratch.size() != needBytes) {
            aiCaptureScratch.resize(needBytes);
          }
          glBindFramebuffer(GL_FRAMEBUFFER, fboAiCapture.fbo);
          glViewport(0, 0, capW, capH);
          glUseProgram(progCopy2d);
          glBindBuffer(GL_ARRAY_BUFFER, quadVbo);
          glEnableVertexAttribArray(attrQuadCopy);
          glVertexAttribPointer(attrQuadCopy, 2, GL_FLOAT, GL_FALSE, 0, nullptr);
          glActiveTexture(GL_TEXTURE0);
          glBindTexture(GL_TEXTURE_2D, fboVideo2d.tex);
          glUniform1i(uCopy2dTex, 0);
          glDrawArrays(GL_TRIANGLES, 0, 6);
          glReadPixels(0, 0, capW, capH, GL_RGBA, GL_UNSIGNED_BYTE, aiCaptureScratch.data());

          jbyteArray jRgba = env->NewByteArray(static_cast<jsize>(needBytes));
          if (jRgba) {
            env->SetByteArrayRegion(jRgba, 0, static_cast<jsize>(needBytes), reinterpret_cast<const jbyte*>(aiCaptureScratch.data()));
            env->CallVoidMethod(gState.activityRef, gState.midOnAiCaptureFrame, jRgba, capW, capH);
            env->DeleteLocalRef(jRgba);
          }
        }

        // Upload latest AI depth map if available
        {
          std::lock_guard<std::mutex> lock(gState.aiMutex);
          if (gState.hasPendingAi && gState.pendingAiW > 0 && gState.pendingAiH > 0) {
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, aiDepthTex);
            glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
            glTexImage2D(
                GL_TEXTURE_2D, 0, GL_R8,
                gState.pendingAiW, gState.pendingAiH, 0,
                GL_RED, GL_UNSIGNED_BYTE, gState.pendingAiBytes.data());
            aiDepthReady = true;
            lastAiUploadSec = nowSec;
            gState.hasPendingAi = false;
          }
        }

        const bool useAi = gState.useAiDepth.load() && aiDepthReady && (nowSec - lastAiUploadSec < 3.5);

        // Pass 1: 60fps Optical Depth fallback
        if (!useAi) {
          glBindFramebuffer(GL_FRAMEBUFFER, fboOpticalRaw.fbo);
          glViewport(0, 0, OPT_W, OPT_H);
          glUseProgram(progOpt);
          glBindBuffer(GL_ARRAY_BUFFER, quadVbo);
          glEnableVertexAttribArray(attrOpt);
          glVertexAttribPointer(attrOpt, 2, GL_FLOAT, GL_FALSE, 0, nullptr);
          glActiveTexture(GL_TEXTURE0);
          glBindTexture(GL_TEXTURE_2D, fboVideo2d.tex);
          glUniform1i(uOptVid, 0);
          glUniform2f(uOptTexel, 1.0f / OPT_W, 1.0f / OPT_H);
          glDrawArrays(GL_TRIANGLES, 0, 6);

          glBindFramebuffer(GL_FRAMEBUFFER, fboBlurH.fbo);
          glViewport(0, 0, OPT_W, OPT_H);
          glUseProgram(progBlur);
          glBindBuffer(GL_ARRAY_BUFFER, quadVbo);
          glEnableVertexAttribArray(attrBlur);
          glVertexAttribPointer(attrBlur, 2, GL_FLOAT, GL_FALSE, 0, nullptr);
          glActiveTexture(GL_TEXTURE0);
          glBindTexture(GL_TEXTURE_2D, fboOpticalRaw.tex);
          glUniform1i(uBlurTex, 0);
          glUniform2f(uBlurStep, 1.8f / OPT_W, 0.0f);
          glDrawArrays(GL_TRIANGLES, 0, 6);

          glBindFramebuffer(GL_FRAMEBUFFER, fboBlurV.fbo);
          glViewport(0, 0, OPT_W, OPT_H);
          glBindTexture(GL_TEXTURE_2D, fboBlurH.tex);
          glUniform2f(uBlurStep, 0.0f, 1.8f / OPT_H);
          glDrawArrays(GL_TRIANGLES, 0, 6);
        }

        // Pass 2: Edge-aware Joint Bilateral Refinement
        glBindFramebuffer(GL_FRAMEBUFFER, fboRefined.fbo);
        glViewport(0, 0, REF_W, REF_H);
        glUseProgram(progRefine);
        glBindBuffer(GL_ARRAY_BUFFER, quadVbo);
        glEnableVertexAttribArray(attrRef);
        glVertexAttribPointer(attrRef, 2, GL_FLOAT, GL_FALSE, 0, nullptr);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, useAi ? aiDepthTex : fboBlurV.tex);
        glUniform1i(uRefRaw, 0);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, fboVideo2d.tex);
        glUniform1i(uRefVid, 1);
        glUniform2f(uRefTexel, 1.35f / REF_W, 1.35f / REF_H);
        glUniform1f(uRefContrast, gState.depthContrast.load());
        glDrawArrays(GL_TRIANGLES, 0, 6);

        // Hand tracking poll
        bool pinchActive[2] = {false, false};
        XrVector3f handPositions[2]{};
        bool handValid[2] = {false, false};
        if (pfnLocateHandJoints) {
          for (int h = 0; h < 2; ++h) {
            if (handTrackers[h] == XR_NULL_HANDLE) continue;
            XrHandJointLocationEXT jointLocs[XR_HAND_JOINT_COUNT_EXT]{};
            XrHandJointLocationsEXT jointsResult{XR_TYPE_HAND_JOINT_LOCATIONS_EXT};
            jointsResult.jointCount = XR_HAND_JOINT_COUNT_EXT;
            jointsResult.jointLocations = jointLocs;

            XrHandJointsLocateInfoEXT locateInfo{XR_TYPE_HAND_JOINTS_LOCATE_INFO_EXT};
            locateInfo.baseSpace = appSpace;
            locateInfo.time = frameState.predictedDisplayTime;
            if (XR_SUCCEEDED(pfnLocateHandJoints(handTrackers[h], &locateInfo, &jointsResult))) {
              const bool active = (jointsResult.isActive == XR_TRUE);
              handValid[h] = active;
              ProcessHandPinch(
                  env, pinchStates[h], pinchStates[1 - h],
                  jointLocs, active, nowSec,
                  pinchActive[h], handPositions[h]);
            }
          }
        }

        const xrm::Mat4 screenModel = xrm::Multiply(
            xrm::Translation(gState.screenOrigin.x, gState.screenOrigin.y, gState.screenOrigin.z),
            xrm::RotateY(gState.screenYawRad));
        const int vw = gState.videoWidth.load();
        const int vh = gState.videoHeight.load();
        const float aspect = (vw > 0 && vh > 0) ? (static_cast<float>(vw) / static_cast<float>(vh)) : (16.0f / 9.0f);
        const float clampedAspect = aspect < 0.56f ? 0.56f : (aspect > 2.35f ? 2.35f : aspect);
        const float screenW = 3.6f;
        const float screenH = screenW / clampedAspect;

        const float dScale = gState.depthScale.load();
        const float conv = gState.convergence.load();
        const float swapF = gState.swapEyes.load() ? 1.0f : 0.0f;

        // Pass 3: Stereo Eye Rendering into OpenXR Swapchains
        for (uint32_t eyeIdx = 0; eyeIdx < viewCount; ++eyeIdx) {
          auto& sc = swapchains[eyeIdx];
          uint32_t imgIdx = 0;
          XrSwapchainImageAcquireInfo acqInfo{XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO};
          if (XR_FAILED(xrAcquireSwapchainImage(sc.handle, &acqInfo, &imgIdx))) continue;

          XrSwapchainImageWaitInfo waitImgInfo{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
          waitImgInfo.timeout = XR_INFINITE_DURATION;
          xrWaitSwapchainImage(sc.handle, &waitImgInfo);

          glBindFramebuffer(GL_FRAMEBUFFER, sc.fbos[imgIdx]);
          glViewport(0, 0, sc.width, sc.height);
          glEnable(GL_DEPTH_TEST);
          glDepthFunc(GL_LESS);
          glClearColor(0.015f, 0.018f, 0.03f, 1.0f);
          glClearDepthf(1.0f);
          glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);

          const xrm::Mat4 proj = xrm::CreateProjectionFov(views[eyeIdx].fov, 0.05f, 100.0f);
          const xrm::Mat4 view = xrm::InvertRigidBody(xrm::CreateFromPose(views[eyeIdx].pose));
          const xrm::Mat4 projView = xrm::Multiply(proj, view);
          const float eyeOffset = (eyeIdx == 0) ? -1.0f : 1.0f;

          glUseProgram(progCinema);
          glBindBuffer(GL_ARRAY_BUFFER, meshVbo);
          glEnableVertexAttribArray(attrCinema);
          glVertexAttribPointer(attrCinema, 2, GL_FLOAT, GL_FALSE, 0, nullptr);
          glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, meshIbo);

          glActiveTexture(GL_TEXTURE0);
          glBindTexture(GL_TEXTURE_2D, fboRefined.tex);
          glUniform1i(uCinDepthMap, 0);

          glActiveTexture(GL_TEXTURE1);
          glBindTexture(GL_TEXTURE_2D, fboVideo2d.tex);
          glUniform1i(uCinVideoTex, 1);

          glUniformMatrix4fv(uCinProjView, 1, GL_FALSE, projView.m);
          glUniformMatrix4fv(uCinModel, 1, GL_FALSE, screenModel.m);
          glUniform1f(uCinEyeOffset, eyeOffset);
          glUniform1f(uCinDepthScale, dScale);
          glUniform1f(uCinConv, conv);
          glUniform1f(uCinSwap, swapF);
          glUniform1f(uCinScreenW, screenW);
          glUniform1f(uCinScreenH, screenH);
          glUniform1f(uCinScreenDist, 2.8f);
          glUniform2f(uCinDepthTexel, 1.5f / REF_W, 1.5f / REF_H);

          glDrawElements(GL_TRIANGLES, meshIndexCount, GL_UNSIGNED_SHORT, nullptr);

          // Render small bare-hand pinch cursor indicators
          for (int h = 0; h < 2; ++h) {
            if (!handValid[h]) continue;
            glUseProgram(progMarker);
            glBindBuffer(GL_ARRAY_BUFFER, quadVbo);
            glEnableVertexAttribArray(attrMarker);
            glVertexAttribPointer(attrMarker, 2, GL_FLOAT, GL_FALSE, 0, nullptr);
            glUniformMatrix4fv(uMarkerPv, 1, GL_FALSE, projView.m);
            glUniform3f(uMarkerPos, handPositions[h].x, handPositions[h].y, handPositions[h].z);
            glUniform1f(uMarkerSize, pinchActive[h] ? 0.016f : 0.009f);
            if (pinchActive[h]) {
              glUniform4f(uMarkerColor, 0.15f, 0.92f, 0.56f, 1.0f);
            } else {
              glUniform4f(uMarkerColor, 0.0f, 0.82f, 1.0f, 0.85f);
            }
            glDrawArrays(GL_TRIANGLES, 0, 6);
          }

          glBindFramebuffer(GL_FRAMEBUFFER, 0);

          XrSwapchainImageReleaseInfo relInfo{XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO};
          xrReleaseSwapchainImage(sc.handle, &relInfo);

          projViews[eyeIdx] = {XR_TYPE_COMPOSITION_LAYER_PROJECTION_VIEW};
          projViews[eyeIdx].pose = views[eyeIdx].pose;
          projViews[eyeIdx].fov = views[eyeIdx].fov;
          projViews[eyeIdx].subImage.swapchain = sc.handle;
          projViews[eyeIdx].subImage.imageRect.offset = {0, 0};
          projViews[eyeIdx].subImage.imageRect.extent = {sc.width, sc.height};
        }

        renderedLayer = true;
      }
    }

    XrCompositionLayerProjection projLayer{XR_TYPE_COMPOSITION_LAYER_PROJECTION};
    projLayer.space = appSpace;
    projLayer.viewCount = viewCount;
    projLayer.views = projViews.data();
    const XrCompositionLayerBaseHeader* layers[] = {
        reinterpret_cast<const XrCompositionLayerBaseHeader*>(&projLayer)
    };

    XrFrameEndInfo endInfo{XR_TYPE_FRAME_END_INFO};
    endInfo.displayTime = frameState.predictedDisplayTime;
    endInfo.environmentBlendMode = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
    endInfo.layerCount = renderedLayer ? 1 : 0;
    endInfo.layers = renderedLayer ? layers : nullptr;
    xrEndFrame(session, &endInfo);
  }

  // Cleanup
  env->DeleteLocalRef(jTexMatrix);

  glDeleteBuffers(1, &quadVbo);
  glDeleteBuffers(1, &meshVbo);
  glDeleteBuffers(1, &meshIbo);
  glDeleteTextures(1, &oesTex);
  glDeleteTextures(1, &aiDepthTex);
  DestroyFbo(fboVideo2d);
  DestroyFbo(fboOpticalRaw);
  DestroyFbo(fboBlurH);
  DestroyFbo(fboBlurV);
  DestroyFbo(fboRefined);
  DestroyFbo(fboAiCapture);
  glDeleteProgram(progCopyOes);
  glDeleteProgram(progCopy2d);
  glDeleteProgram(progOpt);
  glDeleteProgram(progBlur);
  glDeleteProgram(progRefine);
  glDeleteProgram(progCinema);
  glDeleteProgram(progMarker);

  if (pfnDestroyHandTracker) {
    for (int h = 0; h < 2; ++h) {
      if (handTrackers[h] != XR_NULL_HANDLE) pfnDestroyHandTracker(handTrackers[h]);
    }
  }
  for (auto& sc : swapchains) {
    if (!sc.fbos.empty()) glDeleteFramebuffers(static_cast<GLsizei>(sc.fbos.size()), sc.fbos.data());
    if (!sc.depthRbs.empty()) glDeleteRenderbuffers(static_cast<GLsizei>(sc.depthRbs.size()), sc.depthRbs.data());
    if (sc.handle != XR_NULL_HANDLE) xrDestroySwapchain(sc.handle);
  }
  if (appSpace != XR_NULL_HANDLE) xrDestroySpace(appSpace);
  if (session != XR_NULL_HANDLE) xrDestroySession(session);
  if (instance != XR_NULL_HANDLE) xrDestroyInstance(instance);

  eglMakeCurrent(eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
  eglDestroyContext(eglDisplay, eglContext);
  eglDestroySurface(eglDisplay, eglSurface);
  eglTerminate(eglDisplay);

  if (gState.activityRef && gState.midOnSessionEnded) {
    env->CallVoidMethod(gState.activityRef, gState.midOnSessionEnded);
  }

  gState.running.store(false);
  gState.jvm->DetachCurrentThread();
}

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_quest3dbrowser_app_vr_OpenXrCinemaActivity_nativeStart(
    JNIEnv* env, jobject /*thiz*/, jobject activity) {
  if (gState.running.load()) return;

  env->GetJavaVM(&gState.jvm);
  if (gState.activityRef) {
    env->DeleteGlobalRef(gState.activityRef);
  }
  gState.activityRef = env->NewGlobalRef(activity);

  jclass cls = env->GetObjectClass(activity);
  gState.midOnGlReady = env->GetMethodID(cls, "onGlReady", "(I)V");
  gState.midOnOpenXrFailed = env->GetMethodID(cls, "onOpenXrFailed", "(Ljava/lang/String;)V");
  gState.midUpdateVideoTex = env->GetMethodID(cls, "updateVideoTexture", "([F)Z");
  gState.midOnAiCaptureFrame = env->GetMethodID(cls, "onAiCaptureFrame", "([BII)V");
  gState.midOnGestureAction = env->GetMethodID(cls, "onGestureAction", "(I)V");
  gState.midOnSessionEnded = env->GetMethodID(cls, "onSessionEnded", "()V");
  env->DeleteLocalRef(cls);

  gState.stopRequested.store(false);
  gState.running.store(true);
  gState.renderThread = std::thread(RunOpenXrLoop);
}

JNIEXPORT void JNICALL
Java_com_quest3dbrowser_app_vr_OpenXrCinemaActivity_nativeStop(JNIEnv* env, jobject /*thiz*/) {
  gState.stopRequested.store(true);
  if (gState.renderThread.joinable()) {
    gState.renderThread.join();
  }
  gState.running.store(false);
  if (gState.activityRef) {
    env->DeleteGlobalRef(gState.activityRef);
    gState.activityRef = nullptr;
  }
}

JNIEXPORT void JNICALL
Java_com_quest3dbrowser_app_vr_OpenXrCinemaActivity_nativeSetVideoSize(
    JNIEnv* /*env*/, jobject /*thiz*/, jint w, jint h) {
  if (w > 0 && h > 0) {
    gState.videoWidth.store(w);
    gState.videoHeight.store(h);
  }
}

JNIEXPORT void JNICALL
Java_com_quest3dbrowser_app_vr_OpenXrCinemaActivity_nativeSetStereoParams(
    JNIEnv* /*env*/, jobject /*thiz*/,
    jfloat depthScale, jfloat convergence, jfloat depthContrast,
    jboolean swapEyes, jboolean useAiDepth, jint aiMaxDim) {
  gState.depthScale.store(depthScale);
  gState.convergence.store(convergence);
  gState.depthContrast.store(depthContrast);
  gState.swapEyes.store(swapEyes == JNI_TRUE);
  gState.useAiDepth.store(useAiDepth == JNI_TRUE);
  gState.aiMaxDim.store(aiMaxDim > 0 ? aiMaxDim : 168);
}

JNIEXPORT void JNICALL
Java_com_quest3dbrowser_app_vr_OpenXrCinemaActivity_nativeUploadAiDepth(
    JNIEnv* env, jobject /*thiz*/, jbyteArray bytes, jint w, jint h) {
  if (!bytes || w <= 0 || h <= 0) return;
  jsize len = env->GetArrayLength(bytes);
  if (len < w * h) return;

  std::lock_guard<std::mutex> lock(gState.aiMutex);
  gState.pendingAiBytes.resize(static_cast<size_t>(w) * static_cast<size_t>(h));
  env->GetByteArrayRegion(bytes, 0, w * h, reinterpret_cast<jbyte*>(gState.pendingAiBytes.data()));
  gState.pendingAiW = w;
  gState.pendingAiH = h;
  gState.hasPendingAi = true;
}

JNIEXPORT void JNICALL
Java_com_quest3dbrowser_app_vr_OpenXrCinemaActivity_nativeRecenter(JNIEnv* /*env*/, jobject /*thiz*/) {
  gState.recenterRequested.store(true);
}

} // extern "C"
