# Object Remover (On-Device Android)

An on-device Android photo object remover built with **Kotlin**, **Jetpack Compose**, and **ONNX Runtime Mobile** using a **crop-and-blend** pipeline to preserve full-resolution image quality.

## Features
- **100% On-Device & Private**: Photos never leave your phone.
- **Dual Inpainting Engines**:
  - **ONNX AI (`onnxruntime-android`)**: Supports on-device **MI-GAN** (4-channel `[1, 4, H, W]`) and **LaMa** (`image` + `mask`) `.onnx` models with NNAPI / XNNPACK acceleration.
  - **Fast Local (Built-in)**: Multi-scale harmonic diffusion fallback that works immediately with zero external model files.
- **Crop-and-Blend High-Res Pipeline**: Crops a context-padded region around your mask, runs inference at `512×512`, and feather-blends the patch back onto the original full-resolution photo.
- **Photo Editor Controls**: Adjustable brush size, Pan/Zoom mode, Undo, Clear Mask, Hold-to-Compare original vs. edited, and Save to Gallery (`Pictures/ObjectRemover`).

## Adding an AI Model (`.onnx`)
You can either:
1. Tap the **Tune (Engine Settings)** icon in the app and import a `.onnx` file from your phone's storage (or paste a download URL), **or**
2. Place your model at `app/src/main/assets/inpaint.onnx` before building.

## Building
Open in Android Studio (JDK 17, Android SDK 35) or run via GitHub Actions (`.github/workflows/android-build.yml`), which builds the Debug APK and runs unit tests automatically on push.
