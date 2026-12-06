#pragma once

#include <cmath>
#include <openxr/openxr.h>

namespace xrm {

struct Vec3 {
  float x, y, z;
};

struct Mat4 {
  float m[16]; // Column-major
};

inline float Dist(const XrVector3f& a, const XrVector3f& b) {
  const float dx = a.x - b.x;
  const float dy = a.y - b.y;
  const float dz = a.z - b.z;
  return std::sqrt(dx * dx + dy * dy + dz * dz);
}

inline Mat4 Identity() {
  Mat4 r{};
  r.m[0] = r.m[5] = r.m[10] = r.m[15] = 1.0f;
  return r;
}

inline Mat4 Multiply(const Mat4& a, const Mat4& b) {
  Mat4 out{};
  for (int c = 0; c < 4; ++c) {
    for (int r = 0; r < 4; ++r) {
      out.m[c * 4 + r] =
          a.m[0 * 4 + r] * b.m[c * 4 + 0] +
          a.m[1 * 4 + r] * b.m[c * 4 + 1] +
          a.m[2 * 4 + r] * b.m[c * 4 + 2] +
          a.m[3 * 4 + r] * b.m[c * 4 + 3];
    }
  }
  return out;
}

inline Mat4 Translation(float x, float y, float z) {
  Mat4 r = Identity();
  r.m[12] = x;
  r.m[13] = y;
  r.m[14] = z;
  return r;
}

inline Mat4 RotateY(float radians) {
  Mat4 r = Identity();
  const float c = std::cos(radians);
  const float s = std::sin(radians);
  r.m[0] = c;
  r.m[8] = s;
  r.m[2] = -s;
  r.m[10] = c;
  return r;
}

inline Mat4 CreateFromPose(const XrPosef& pose) {
  const float x = pose.orientation.x;
  const float y = pose.orientation.y;
  const float z = pose.orientation.z;
  const float w = pose.orientation.w;

  const float x2 = x + x, y2 = y + y, z2 = z + z;
  const float xx = x * x2, xy = x * y2, xz = x * z2;
  const float yy = y * y2, yz = y * z2, zz = z * z2;
  const float wx = w * x2, wy = w * y2, wz = w * z2;

  Mat4 r{};
  r.m[0] = 1.0f - (yy + zz);
  r.m[1] = xy + wz;
  r.m[2] = xz - wy;
  r.m[3] = 0.0f;

  r.m[4] = xy - wz;
  r.m[5] = 1.0f - (xx + zz);
  r.m[6] = yz + wx;
  r.m[7] = 0.0f;

  r.m[8] = xz + wy;
  r.m[9] = yz - wx;
  r.m[10] = 1.0f - (xx + yy);
  r.m[11] = 0.0f;

  r.m[12] = pose.position.x;
  r.m[13] = pose.position.y;
  r.m[14] = pose.position.z;
  r.m[15] = 1.0f;
  return r;
}

inline Mat4 InvertRigidBody(const Mat4& in) {
  Mat4 r{};
  // Transpose upper-left 3x3
  r.m[0] = in.m[0]; r.m[1] = in.m[4]; r.m[2] = in.m[8];  r.m[3] = 0.0f;
  r.m[4] = in.m[1]; r.m[5] = in.m[5]; r.m[6] = in.m[9];  r.m[7] = 0.0f;
  r.m[8] = in.m[2]; r.m[9] = in.m[6]; r.m[10] = in.m[10]; r.m[11] = 0.0f;

  const float tx = in.m[12];
  const float ty = in.m[13];
  const float tz = in.m[14];
  r.m[12] = -(r.m[0] * tx + r.m[4] * ty + r.m[8] * tz);
  r.m[13] = -(r.m[1] * tx + r.m[5] * ty + r.m[9] * tz);
  r.m[14] = -(r.m[2] * tx + r.m[6] * ty + r.m[10] * tz);
  r.m[15] = 1.0f;
  return r;
}

// Asymmetric OpenGL ES [-1, 1] NDC projection from OpenXR FOV
inline Mat4 CreateProjectionFov(const XrFovf& fov, float nearZ, float farZ) {
  const float tanLeft = std::tan(fov.angleLeft);
  const float tanRight = std::tan(fov.angleRight);
  const float tanDown = std::tan(fov.angleDown);
  const float tanUp = std::tan(fov.angleUp);

  const float tanWidth = tanRight - tanLeft;
  const float tanHeight = tanUp - tanDown;

  Mat4 r{};
  r.m[0] = 2.0f / tanWidth;
  r.m[5] = 2.0f / tanHeight;
  r.m[8] = (tanRight + tanLeft) / tanWidth;
  r.m[9] = (tanUp + tanDown) / tanHeight;
  r.m[10] = -(farZ + nearZ) / (farZ - nearZ);
  r.m[11] = -1.0f;
  r.m[14] = -(2.0f * farZ * nearZ) / (farZ - nearZ);
  r.m[15] = 0.0f;
  return r;
}

} // namespace xrm
