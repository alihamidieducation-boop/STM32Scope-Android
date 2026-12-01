# STM32Scope — Native Android Oscilloscope APK

High-FPS native Kotlin Android oscilloscope engineered for **STM32H562** over USB-C OTG (USB CDC-ACM, ST-LINK VCP, FTDI, CP210x, CH340).

## Features
- **Direct USB-C OTG Serial (`usb-serial-for-android 3.12.0`)**: Auto-detects STMicroelectronics `VID 0x0483`, asserts `DTR/RTS`, and uses queued USB read buffers (`setReadQueue(4)`) for burst transfers.
- **Dual Protocol Parser**:
  - **BIN**: Framed `0xAA 0x55` binary packets with XOR checksum for multi-MSPS STM32 ADC+DMA bursts (1-ch or 2-ch).
  - **ASCII**: Newline-delimited integers (`0..4095`) or volts (`1.65`) for instant `printf` bring-up.
- **Built-In Demo Generator**: Test touch zoom, edge triggers, measurements, and FFT before plugging in hardware.
- **Instrument Controls**: Auto-scale, Auto/Normal/Single trigger, Rising/Falling edge, draggable trigger handle, live **FFT Spectrum** & **Split View**, 1x/10x probe mode, and one-tap **CSV Export** to `Downloads/`.

## Build APK Automatically on GitHub (No PC Required)
1. Create a new GitHub repository (e.g., `STM32Scope-Android`).
2. Extract and push (or upload) all files from this folder to the `main` branch.
3. Open the **Actions** tab -> click **Build STM32Scope APK**.
4. Wait ~2 minutes for the green checkmark, then scroll to **Artifacts** and tap **STM32Scope-APK** to download and install on your Android phone.
