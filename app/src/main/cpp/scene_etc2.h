#pragma once

#include <cstdint>

namespace mirage_etc2 {

void encode_etc2_rgba8_argb_block_rows(
        const uint32_t* argb,
        int width,
        uint8_t* out,
        int block_row_begin,
        int block_row_end);

} // namespace mirage_etc2
