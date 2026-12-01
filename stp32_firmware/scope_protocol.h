#ifndef SCOPE_PROTOCOL_H
#define SCOPE_PROTOCOL_H

#include <stdint.h>
#include <stddef.h>

/*
 * STM32Scope Binary Frame Format (Little-Endian)
 * Compatible with STM32Scope Native Android APK
 *
 * Byte 0:     0xAA (SYNC_0)
 * Byte 1:     0x55 (SYNC_1)
 * Byte 2:     flags (bit 0: 0 = 1ch, 1 = 2ch interleaved; bit 7: 1 = skip checksum)
 * Byte 3..4:  uint16_t sample_count (samples per channel, e.g. 512 or 1024)
 * Byte 5..8:  uint32_t sample_rate_hz (e.g. 500000 for 500 kSPS)
 * Byte 9..N:  uint16_t adc_samples[] (12-bit 0..4095)
 * Byte N+1:   uint8_t xor_checksum (XOR of bytes [2 .. N])
 */

#define SCOPE_SYNC_0        0xAAU
#define SCOPE_SYNC_1        0x55U
#define SCOPE_FLAG_1CH      0x00U
#define SCOPE_FLAG_2CH      0x01U

/**
 * Packs a 1-channel ADC DMA uint16_t buffer into a ready-to-transmit USB CDC / UART frame.
 *
 * @param out_buf        Destination TX buffer (must be at least 10 + sample_count * 2 bytes)
 * @param adc_samples    Pointer to 12-bit ADC sample array
 * @param sample_count   Number of samples (16 .. 8192)
 * @param sample_rate_hz Actual ADC trigger timer frequency in Hz
 * @return Total frame length in bytes to pass to CDC_Transmit_FS() or HAL_UART_Transmit_DMA()
 */
static inline size_t scope_pack_frame_1ch(
    uint8_t *out_buf,
    const uint16_t *adc_samples,
    uint16_t sample_count,
    uint32_t sample_rate_hz
) {
    out_buf[0] = SCOPE_SYNC_0;
    out_buf[1] = SCOPE_SYNC_1;
    out_buf[2] = SCOPE_FLAG_1CH;
    out_buf[3] = (uint8_t)(sample_count & 0xFFU);
    out_buf[4] = (uint8_t)((sample_count >> 8) & 0xFFU);
    out_buf[5] = (uint8_t)(sample_rate_hz & 0xFFU);
    out_buf[6] = (uint8_t)((sample_rate_hz >> 8) & 0xFFU);
    out_buf[7] = (uint8_t)((sample_rate_hz >> 16) & 0xFFU);
    out_buf[8] = (uint8_t)((sample_rate_hz >> 24) & 0xFFU);

    size_t idx = 9U;
    for (uint16_t i = 0; i < sample_count; i++) {
        uint16_t s = adc_samples[i] & 0x0FFFU;
        out_buf[idx++] = (uint8_t)(s & 0xFFU);
        out_buf[idx++] = (uint8_t)((s >> 8) & 0xFFU);
    }

    uint8_t x = 0U;
    for (size_t i = 2U; i < idx; i++) {
        x ^= out_buf[i];
    }
    out_buf[idx++] = x;
    return idx;
}

#endif /* SCOPE_PROTOCOL_H */
