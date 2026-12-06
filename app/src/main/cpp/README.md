`bcdec.h` is bcdec 0.985 by Sergii Kudlai, vendored from commit
`80859ed3b7afb1c527a2a99d70c61457bea72d0c` of the `iOrange/bcdec` repository.
The upstream header contains its MIT license and Unlicense alternative.
The Android wrapper exposes native BC1/BC2/BC3/BC7 strip decoding for TEX
formats 4/6/7/12 and explicitly tagged DDS payloads inside scene textures.

ETC2 RGBA8 + EAC encoding is implemented directly in `scene_etc2.cpp` using integer
5-mode ETC2 RGB8 search (Planar, Differential, Individual, T, H) and EAC alpha
encoding with a persistent native worker pool in `scene_decoder.cpp`.

TEX mip compression and decompression use `LZ4_compress_default` and
`LZ4_decompress_safe` from LZ4 1.9.4. The source and its BSD-2-Clause license
are under `lz4/`.

Embedded JPEG/PNG/WebP/GIF images inside TEX payloads are decoded using Android's
platform `BitmapFactory` and `BitmapRegionDecoder`.
