# third_party

| Path | In git? | How to obtain |
|------|---------|----------------|
| `opus/` | **No** | `.\scripts\vend-libopus.ps1` (pinned upstream tag; see [docs/native-opus-vendor.md](../docs/native-opus-vendor.md)) |

Offline Gradle builds that link `libtalkback_opus_jni.so` fail at CMake configure until `opus/` exists locally.